(ns bb-agent.blood-session-scan-wiring-test
  "Pins the wiring of `bb-agent.blood-session-scan/scan!` into `bb-agent.stats`."
  (:require [babashka.fs :as fs]
            [bb-agent.blood-session-scan :as bss]
            [bb-agent.config :as config]
            [bb-agent.stats :as stats]
            [bb-agent.test-support :refer [live]]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]))

(def ^:dynamic *home* nil)

(defn- with-temp-home [f]
  (let [tmp (str (fs/create-temp-dir {:prefix "stats-forensic-test"}))]
    (try
      (binding [*home* tmp]
        (with-redefs [config/home (constantly tmp)]
          (f)))
      (finally
        (fs/delete-tree tmp)))))

(use-fixtures :each with-temp-home)

(defn- seed-sessions! []
  (let [sess-dir (fs/path *home* "state" "sessions")]
    (fs/create-dirs sess-dir)
    (spit (str (fs/path sess-dir "telegram-100.edn"))
          (pr-str [{:turn/started-at-ms 1000
                    :turn/ok true
                    :tool/results [{:tool/name "read_file" :status :ok}]}
                   {:turn/started-at-ms 2000
                    :turn/ok false
                    :turn/progress-halted? true
                    :tool/results [{:tool/name "edit_file" :status :error}]}]))
    (spit (str (fs/path sess-dir "cli-200.edn"))
          (pr-str [{:turn/started-at-ms 3000
                    :turn/ok true
                    :tool/results [{:tool/name "shell" :status :error}]}]))))

(deftest forensic-summary-live-blood-test
  (seed-sessions!)
  (live (bss/available?)
    (let [r (stats/forensic-summary)
          d (:data r)]
      (is (true? (:ok? r)))
      (is (= :blood (:engine r)))
      (is (= 2 (:files d)))
      (is (= 3 (:turns d)))
      (is (= 2 (:errors d)))
      (is (= 1 (:halted_turns d))))))

(deftest forensic-summary-babashka-fallback-test
  (seed-sessions!)
  (let [r (stats/forensic-summary {:bin "/nonexistent/blood-session-scan"})
        d (:data r)]
    (is (true? (:ok? r)))
    (is (= :babashka (:engine r)))
    (is (= 2 (:files d)))
    (is (= 3 (:turns d)))
    (is (= 2 (:errors d)))
    (is (= 1 (:halted_turns d)))))

(deftest forensic-summary-empty-home-test
  (let [r (stats/forensic-summary {:bin "/nonexistent/blood-session-scan"})
        d (:data r)]
    (is (true? (:ok? r)))
    (is (= :babashka (:engine r)))
    (is (= 0 (:files d)))
    (is (= 0 (:turns d)))
    (is (= 0 (:errors d)))
    (is (= 0 (:halted_turns d)))))

(deftest print-all-surfaces-forensic-line-test
  (seed-sessions!)
  (testing "print-forensic-summary! prints fallback line cleanly"
    (let [out (with-out-str
                (stats/print-forensic-summary! {:bin "/nonexistent/blood-session-scan"}))]
      (is (str/includes? out "sessions:"))
      (is (str/includes? out "2 files, 3 turns, 2 errors, 1 halted [babashka]"))))
  (testing "print-all! prints the forensic summary line without throwing"
    (let [out (with-out-str (stats/print-all!))]
      (is (str/includes? out "== Theseus stats =="))
      (is (str/includes? out "== Theseus Turn Speed Scorecard =="))
      (is (str/includes? out "sessions:"))
      (is (str/includes? out "2 files, 3 turns, 2 errors, 1 halted"))
      (is (or (str/includes? out "[blood]")
              (str/includes? out "[babashka]"))))))
