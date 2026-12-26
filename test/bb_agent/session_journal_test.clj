(ns bb-agent.session-journal-test
  (:require [babashka.fs :as fs]
            [bb-agent.compression :as compression]
            [bb-agent.config :as config]
            [bb-agent.session :as session]
            [bb-agent.session-journal :as journal]
            [bb-agent.session-ops :as sops]
            [bb-agent.telegram-intake :as intake]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(defmacro with-temp-home [& body]
  `(let [tmp# (str (fs/create-temp-dir {:prefix "theseus-sj-"}))]
     (try
       (with-redefs [config/home (fn [] tmp#)]
         ~@body)
       (finally
         (fs/delete-tree tmp#)))))

(deftest round-wal-append-recover-and-clear-test
  (with-temp-home
    (journal/append-round-wal! "wal-s" {:round 1 :tools ["read_file"] :statuses [:ok] :cache-read-tokens 14200 :ms 80})
    (journal/append-round-wal! "wal-s" {:round 2 :tools ["edit_file" "shell"] :statuses [:ok :error] :cache-read-tokens 15100 :ms 240})
    (let [entries (journal/read-round-wal "wal-s")
          note (journal/format-wal-recovery entries)]
      (is (= 2 (count entries)))
      (is (= 14200 (:cache-read-tokens (first entries))))
      (is (str/includes? note "prior turn crashed after 2 tool round(s)"))
      (is (str/includes? note "cache-read=15100")))
    (journal/clear-round-wal! "wal-s")
    (is (empty? (journal/read-round-wal "wal-s")))))

(deftest artifact-manifest-and-compaction-injection-test
  (with-temp-home
    (dotimes [i 4]
      (session/append-turn! "art-s" {:user/input (str "u" i " " (apply str (repeat 200 "x")))
                                     :assistant/final (str "a" i " " (apply str (repeat 200 "y")))}))
    (journal/record-artifact! "art-s" {:path "docs/report.md" :summary "Gap analysis" :kind :doc})
    (sops/fork-session! "art-s" "art-child-1")
    (let [manifest (journal/format-compaction-manifest "art-s")]
      (is (str/includes? manifest "docs/report.md"))
      (is (str/includes? manifest "art-child-1")))
    (let [indexed (mapv (fn [idx t] (assoc t :turn/index idx)) (range) (session/load-turns "art-s"))
          out (compression/compress-session-turns!
               "art-s" indexed
               {:tail-char-budget 300
                :min-delta-turns 1
                :async? false
                :call-llm-fn (fn [_] "{:summary \"condensed\" :facts [] :decisions [] :files [] :failed [] :pending []}")})
          comp-msg (first out)]
      (is (str/includes? (:content comp-msg) "[Session Manifest]"))
      (is (str/includes? (:content comp-msg) "docs/report.md"))
      (is (str/includes? (:content comp-msg) "art-child-1")))))

(deftest de-complected-annotations-run-state-and-telegram-subcommands-test
  (with-temp-home
    (session/append-turn! "ann-s" {:user/input "hi" :assistant/final "yo"})
    (journal/set-run-state! "ann-s" :running)
    (let [r1 (intake/handle-chat-command :session "ann-s" "/session title Release Prep" 1 nil)
          r2 (intake/handle-chat-command :session "ann-s" "/session tag perf" 1 nil)
          r3 (intake/handle-chat-command :session "ann-s" "/session pin" 1 nil)
          r4 (intake/handle-chat-command :session "ann-s" "/session" 1 nil)
          s (sops/session-summary "ann-s")]
      (is (str/includes? r1 "Release Prep"))
      (is (str/includes? r2 "perf"))
      (is (str/includes? r3 "pinned"))
      (is (= :running (:run-state s)))
      (is (= "Release Prep" (get-in s [:annotations :title])))
      (is (= ["perf"] (get-in s [:annotations :tags])))
      (is (true? (get-in s [:annotations :pinned?])))
      (is (str/includes? r4 "Release Prep 📌 [running]")))
    (sops/fork-session! "ann-s" "ann-fork-1")
    (sops/fork-session! "ann-fork-1" "ann-fork-2")
    (is (= "ann-s" (:root/session-id (sops/session-summary "ann-fork-2"))))))
