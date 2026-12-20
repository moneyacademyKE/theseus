(ns bb-agent.elixir-steals-test
  "Verification suite for v2.34.0 (ADR 0235):
   1. Current: SHA-256 hash-chained `action-receipts` + `verify-chain` tamper detection.
   2. Tidewave: `repl_eval {:action \"inspect\" :kind \"deps\"}` + secret-redacted `bb logs`.
   3. Brood Agent: cache-safe selective mid-turn `prune-selected-tool-outputs`."
  (:require [babashka.fs :as fs]
            [bb-agent.action-receipts :as ar]
            [bb-agent.compression :as comp]
            [bb-agent.config :as config]
            [bb-agent.logs :as logs]
            [bb-agent.repl :as repl]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(deftest action-receipts-sha256-chain-verifies-clean-and-catches-tampering
  (let [home (str (fs/create-temp-dir {:prefix "theseus-v2340-ar-"}))]
    (try
      (with-redefs [config/home (constantly home)]
        (let [p1 (ar/append-receipt! {:session/id "s1" :tool "shell" :ok? true :ms 12})
              _ (ar/append-receipt! {:session/id "s1" :tool "read_file" :ok? false :ms 5 :error "No such file"})
              _ (ar/append-receipt! {:session/id "s1" :tool "edit_file" :ok? true :ms 9})
              ok-v (ar/verify-chain (str p1))]
          (is (true? (:ok? ok-v)) (pr-str ok-v))
          (is (= 3 (:checked ok-v)))
          (is (empty? (:breaks ok-v)))
          ;; Tamper with middle row's :ok? field
          (let [orig (slurp (str p1))
                tampered (str/replace-first orig "\"ok?\":false" "\"ok?\":true")]
            (spit (str p1) tampered)
            (let [bad-v (ar/verify-chain (str p1))]
              (is (false? (:ok? bad-v)))
              (is (some #(= :hash-mismatch (:reason %)) (:breaks bad-v)))))))
      (finally (fs/delete-tree home)))))

(deftest repl-inspect-deps-and-logs-tail-return-pinned-deps-and-redacted-logs
  (let [home (str (fs/create-temp-dir {:prefix "theseus-v2340-dl-"}))]
    (try
      (fs/create-dirs (fs/path home "state" "outbox" "dead"))
      (spit (str (fs/path home "state" "telegram-poll.log"))
            (str "info boot ok\n"
                 "error provider 429 key=sk-1234567890abcdefghij123456\n"))
      (let [deps (repl/run-repl-tool! {:action "inspect" :kind "deps" :cwd "."})
            all-l (with-redefs [config/home (constantly home)]
                    (logs/tail-logs {:source :telegram :lines 10}))
            err-l (with-redefs [config/home (constantly home)]
                    (logs/tail-logs {:source :telegram :lines 10 :only-errors? true}))]
        (is (= :ok (:status deps)) (pr-str deps))
        (is (true? (:deps/bb-edn-exists? deps)))
        (is (contains? (:deps/deps deps) "com.github.kbosompem/bb-excel"))
        (is (contains? (:deps/pods deps) "org.babashka/go-sqlite3"))
        (is (string? (get-in deps [:deps/runtime :babashka])))
        (is (true? (:ok? all-l)))
        (is (= 2 (count (get-in all-l [:logs :telegram :lines]))))
        (is (= 1 (count (get-in err-l [:logs :telegram :lines]))))
        (is (not (str/includes? (first (get-in err-l [:logs :telegram :lines])) "sk-1234567890"))))
      (finally (fs/delete-tree home)))))

(deftest selective-context-pruning-collapses-bulky-tools-while-protecting-cache-prefix
  (let [big (apply str (repeat 1200 "x"))
        msgs [{:role :system :content "sys"}
              {:role :user :content "fix bug"}
              {:role :tool :tool/results [{:tool/name "shell" :status :ok :output big}]}
              {:role :assistant :content "checking"}
              {:role :tool :tool/results [{:tool/name "read_file" :status :ok :output big}]}
              {:role :assistant :content "done"}
              {:role :user :content "next"}]
        safe (comp/prune-selected-tool-outputs msgs {:min-chars 500 :protect-recent 2 :cache-prefix-end 3})
        forced (comp/prune-selected-tool-outputs msgs {:min-chars 500 :protect-recent 2 :cache-prefix-end 3 :allow-cache-bust? true})]
    (is (= [4] (:pruned-indices safe)))
    (is (true? (:cache-prefix-untouched? safe)))
    (is (> (:saved-chars safe) 900))
    (is (str/starts-with? (:content (nth (:messages safe) 4)) "[tool pruned:"))
    (is (some? (:tool/results (nth (:messages safe) 2))) "index 2 inside cache prefix stays untouched")
    (is (= [2 4] (:pruned-indices forced)))
    (is (false? (:cache-prefix-untouched? forced)))))
