(ns bb-agent.v134-hashline-dlq-test
  "Red/Green TDD tests for v1.34.0 (ADR 0050):
   1. Hashline content-addressable line-anchor reading & editing (staleness guard + zero ambiguity)
   2. Outbox dead-letter TTL pruning + self-heal integration + /outbox prune command"
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.hashline :as hl]
            [bb-agent.outbox :as outbox]
            [bb-agent.self-heal :as heal]
            [bb-agent.telegram-intake :as intake]
            [bb-agent.tool :as tool]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- tmp-dir [tag]
  (let [d (str (fs/temp-dir) "/theseus-v134-" tag "-" (random-uuid))]
    (fs/create-dirs d)
    d))

(deftest hashline-content-addressable-read-edit-and-drift-guard
  (let [home (tmp-dir "hl")
        fp (str (fs/path home "dup.txt"))
        initial "alpha\nrepeat\nmiddle\nrepeat\nomega\n"]
    (spit fp initial)
    (with-redefs [config/home (constantly home)]
      (testing "read_file with :hashlines true annotates every line with <line>:<4-hex>|"
        (let [rd (tool/handle-tool-request
                  {:tool/name "read_file" :approval/policy :auto-all
                   :tool/args {:path fp :hashlines true}}
                  {:session/id "s-hl" :cwd home})
              lines (str/split-lines (or (:content rd) ""))
              h4 (hl/line-hash "repeat")]
          (is (= :ok (:status rd)))
          (is (= 5 (count lines)))
          (is (str/starts-with? (nth lines 3) (str "4:" h4 "| ")))))
      (testing "edit_file with start_anchor disambiguates identical lines cleanly"
        (let [a4 (str "4:" (hl/line-hash "repeat"))
              ed (tool/handle-tool-request
                  {:tool/name "edit_file" :approval/policy :auto-all
                   :tool/args {:path fp :start_anchor a4 :new_text "repeat-updated"}}
                  {:session/id "s-hl" :cwd home :repl/enforce false})]
          (is (= :ok (:status ed)))
          (is (= :hashline (:mode ed)))
          (is (= "alpha\nrepeat\nmiddle\nrepeat-updated\nomega\n" (slurp fp)))))
      (testing "stale anchor after file drift is rejected with fresh hashlined context"
        (let [stale-a4 (str "4:" (hl/line-hash "repeat"))
              ed (tool/handle-tool-request
                  {:tool/name "edit_file" :approval/policy :auto-all
                   :tool/args {:path fp :start_anchor stale-a4 :new_text "corrupt"}}
                  {:session/id "s-hl" :cwd home :repl/enforce false})]
          (is (= :error (:status ed)))
          (is (str/includes? (str/lower-case (str (:error/message ed))) "hash"))
          (is (str/includes? (str (:error/message ed)) "repeat-updated"))
          (is (= "alpha\nrepeat\nmiddle\nrepeat-updated\nomega\n" (slurp fp))))))))

(deftest outbox-dead-letter-ttl-prune-and-self-heal-and-command
  (let [home (tmp-dir "dlq")
        day-ms (* 24 3600 1000)
        now (* 40 day-ms)
        dead-dir (fs/path home "state" "outbox" "dead")]
    (fs/create-dirs dead-dir)
    (let [old-f (str (fs/path dead-dir "old.edn"))
          fresh-f (str (fs/path dead-dir "fresh.edn"))]
      (spit old-f (pr-str {:id "old" :method "sendMessage"}))
      (spit fresh-f (pr-str {:id "fresh" :method "sendMessage"}))
      (fs/set-last-modified-time old-f (- now (* 20 day-ms)))
      (fs/set-last-modified-time fresh-f (- now (* 2 day-ms)))
      (with-redefs [config/home (constantly home)]
        (testing "outbox/prune-dead! dry-run reports expired without deleting, apply deletes only old"
          (let [dry (outbox/prune-dead! {} {:apply? false :now-ms now})
                diag (heal/diagnose {:now-ms now})
                rep (heal/heal! {:apply? true :now-ms now})]
            (is (= 1 (:expired dry)))
            (is (= 0 (:pruned dry)))
            (is (= 1 (:stale-dead-letters diag)))
            (is (= 1 (:pruned-dead-letters rep)))
            (is (not (fs/exists? old-f)))
            (is (fs/exists? fresh-f))))
        (testing "/outbox prune command runs live prune cleanly"
          (let [reply (intake/handle-chat-command :outbox "s1" "/outbox prune" nil nil)]
            (is (string? reply))
            (is (str/includes? (str/lower-case reply) "prune"))))))))
