(ns bb-agent.goal.progress-test
  "Regression tests for the workspace progress renderer.

   The bug these pin down (2026-12-13): `logs/` holds two kinds of file —
   `iter-NNN.edn` events, which name themselves with `:event`, and
   `halt-bundle.edn`, which is the halt bundle (a map with `:ts`, `:reason`,
   `:halt`, `:iterations`) and names no event. `ledger-events` read every .edn
   in the directory, so the bundle arrived at `progress-line` as an event, and
   the default branch called `(name (:event m))` on nil and threw. Because
   \"halt-bundle\" sorts before \"iter-000\", the bundle was the FIRST line of
   the topic message — so the whole message died, not just one row."
  (:require [babashka.fs :as fs]
            [bb-agent.goal.progress :as prog]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- write-edn! [f m] (spit (str f) (pr-str m)))

(defn- with-workspace [f]
  (let [ws (str (fs/create-temp-dir {:prefix "goal-progress-"}))]
    (try (f ws) (finally (fs/delete-tree ws)))))

(deftest ledger-events-ignores-the-halt-bundle
  (testing "halt-bundle.edn is a bundle, not an event, and must not enter the stream"
    (with-workspace
      (fn [ws]
        (fs/create-dirs (str ws "/logs"))
        (write-edn! (str ws "/logs/iter-000.edn")
                    {:event :act :iteration 0 :progress-before "fail" :progress-after "fail"
                     :ts "2026-11-15T19:31:42.401626Z"})
        (write-edn! (str ws "/logs/iter-001.edn")
                    {:event :halt :iteration 1 :reason :stall
                     :world {:tests-ok "pass"} :ts "2026-11-15T19:41:44.502955Z"})
        (write-edn! (str ws "/logs/halt-bundle.edn")
                    {:ts "2026-11-15T19:41:44.523567Z" :reason :stall
                     :halt {:reason :stall :iterations 3}
                     :iterations [{:event :act :iteration 0}]})
        (let [events (prog/ledger-events ws)]
          (is (= 2 (count events)) "only the two real events survive")
          (is (= [:act :halt] (mapv :event events)))
          (is (every? :event events) "every returned item names itself"))))))

(deftest progress-text-survives-a-workspace-with-a-bundle
  (testing "a workspace whose logs/ also holds a bundle still renders"
    (with-workspace
      (fn [ws]
        (fs/create-dirs (str ws "/logs"))
        (write-edn! (str ws "/logs/iter-000.edn")
                    {:event :act :iteration 0 :progress-before 0 :progress-after 0
                     :progressed? false :ts "2026-11-15T19:31:42.401626Z"})
        (write-edn! (str ws "/logs/halt-bundle.edn")
                    {:ts "2026-11-15T19:41:44.523567Z" :reason :stall :iterations []})
        (let [txt (prog/progress-text "demo" (prog/ledger-events ws))]
          (is (string? txt))
          (is (str/includes? txt "demo"))
          (is (str/includes? txt "no progress")))))))

(deftest progress-text-is-total
  (testing "an unnamed event degrades to a legible line instead of an NPE"
    (let [txt (prog/progress-text "demo" [{:iteration 3 :ts "2026-11-15T19:34:20.980014Z"}])]
      (is (string? txt))
      (is (str/includes? txt "it 3"))
      (is (not (str/includes? txt "nil")))))

  (testing "a nil :event is still just a line"
    (let [txt (prog/progress-text "demo" [{:event nil :iteration 0}])]
      (is (string? txt))
      (is (not (str/includes? txt "nil"))))))

(deftest progress-text-survives-a-halt-with-no-readable-reason
  (testing "the :halt branch names its reason with (name ...) -- it must not NPE"
    (doseq [[label m] [["reason absent"  {:event :halt :iteration 1}]
                       ["reason nil"     {:event :halt :iteration 1 :reason nil}]
                       ["reason string"  {:event :halt :iteration 1 :reason "stall"}]
                       ["reason keyword" {:event :halt :iteration 1 :reason :stall}]]]
      (testing label
        (let [txt (prog/progress-text "demo" [m])]
          (is (string? txt))
          (is (str/includes? txt "halt:") "the line still reads as a halt")
          (is (not (str/includes? txt "nil"))))))))

(deftest progress-text-survives-a-torn-ledger
  (testing "a half-written iter file drops out of the stream instead of killing it"
    (with-workspace
      (fn [ws]
        (fs/create-dirs (str ws "/logs"))
        (write-edn! (str ws "/logs/iter-000.edn")
                    {:event :act :iteration 0 :progress-before 0 :progress-after 1
                     :ts "2026-11-15T19:31:42.401626Z"})
        (spit (str ws "/logs/iter-001.edn") "{:event :act :itera")
        (let [events (prog/ledger-events ws)
              txt    (prog/progress-text "demo" events)]
          (is (= 1 (count events)) "only the readable ledger survives")
          (is (string? txt))
          (is (str/includes? txt "it 0")))))))

(deftest the-workspaces-that-crashed-now-render
  (testing "live regression: real workspaces whose ledgers killed the renderer"
    (let [root "/Users/moe/theseus/goals"]
      (doseq [n ["add-pure-fn-in-src-bb-ag-496779"
                 "add-report-only-bb-knowl-399798"
                 "improve-hot-reload-valid-187135"
                 "make-rsi-do-this-983334"]
              :when (fs/exists? (str root "/" n "/logs"))]
        (let [txt (prog/progress-text n (prog/ledger-events (str root "/" n)))]
          (is (string? txt) (str n " renders"))
          (is (str/includes? txt (str "`" n "`"))))))))
