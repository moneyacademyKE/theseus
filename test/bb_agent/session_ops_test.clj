(ns bb-agent.session-ops-test
  (:require [babashka.fs :as fs]
            [bb-agent.aci :as aci]
            [bb-agent.compression :as compression]
            [bb-agent.config :as config]
            [bb-agent.self-heal :as self-heal]
            [bb-agent.session :as session]
            [bb-agent.session-ops :as sops]
            [bb-agent.session-search :as ssearch]
            [bb-agent.telegram-intake :as intake]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(defmacro with-temp-home [& body]
  `(let [tmp# (str (fs/create-temp-dir {:prefix "theseus-sops-"}))]
     (try
       (with-redefs [config/home (fn [] tmp#)]
         ~@body)
       (finally
         (fs/delete-tree tmp#)))))

(deftest per-turn-results-budget-and-provenance-test
  (with-temp-home
    (let [big-body (apply str (repeat 20000 "x"))
          results (mapv (fn [i] {:tool/name "read_file" :status :ok :idx i :output big-body}) (range 15))
          reqs [{:tool/name "read_file" :tool/args {:path "src/a.clj"}}
                {:tool/name "edit_file" :tool/args {:path "src/b.clj"}}]
          turn {:user/input "inspect and fix" :assistant/final "done"
                :tool/requests reqs :tool/results results :turn/ok true}]
      (session/append-turn! "budget-s" turn)
      (let [loaded (first (session/load-turns "budget-s"))
            sz (count (pr-str (:tool/results loaded)))]
        (is (<= sz (+ sops/default-turn-results-budget-bytes 4096))
            "per-turn :tool/results must stay bounded near 128 KB")
        (is (some :turn-budget/spilled? (:tool/results loaded))
            "excess bulky results should be spilled with offload pointers")
        (is (= :verified (get-in loaded [:turn/provenance :turn/outcome])))
        (is (= ["src/a.clj"] (get-in loaded [:turn/provenance :turn/files-read])))
        (is (= ["src/b.clj"] (get-in loaded [:turn/provenance :turn/files-edited])))))))

(deftest incremental-auto-slim-and-text-cap-test
  (with-temp-home
    (let [huge-input (str (apply str (repeat 17000 "A")) " BURIED_ARCHIVE_NEEDLE " (apply str (repeat 8000 "B")))]
      (dotimes [i 10]
        (session/append-turn! "autoslim-s"
                              {:user/input (if (zero? i) huge-input (str "msg-" i))
                               :assistant/final (str "reply-" i)
                               :tool/requests [{:tool/name "shell" :tool/args {:cmd "echo hi"}}]
                               :tool/results [{:tool/name "shell" :status :ok :output "hi"}]}))
      (let [turns (session/load-turns "autoslim-s")
            compacted (filter :session/compacted? turns)
            first-t (first turns)
            arch-file (fs/path (config/home) "state" "sessions" "archive" "autoslim-s.edn.jsonl")]
        (is (= 10 (count turns)))
        (is (= 5 (count compacted)) "auto-slim should compact older 5 turns leaving 5 hot")
        (is (< (count (:user/input first-t)) 17000) "slim-old-turn must cap giant :user/input at ~16 KB")
        (is (not (str/includes? (:user/input first-t) "BURIED_ARCHIVE_NEEDLE"))
            "needle past 16 KB should be slimmed from hot file")
        (is (fs/regular-file? arch-file) "full verbatim turns must be archived to .edn.jsonl")
        ;; Archive-aware search must find text that was slimmed out of the hot file
        (let [hits (ssearch/search-sessions "BURIED_ARCHIVE_NEEDLE" {:sessions-dir (fs/path (config/home) "state" "sessions")})]
          (is (pos? (:count hits)))
          (is (str/includes? (:session/id (first (:hits hits))) "[archive]")))))))

(deftest fork-rewind-and-overrides-test
  (with-temp-home
    (dotimes [i 4]
      (session/append-turn! "src-s" {:user/input (str "u" i) :assistant/final (str "a" i)}))
    (compression/save-checkpoint! "src-s" {:last-summarized-turn 2 :tiers [{:from 0 :to 2 :text "sum"}] :memory {}})
    (sops/set-session-override! "src-s" :model "custom/fast")
    (sops/set-session-override! "src-s" :tools/mode :hybrid)
    (let [eff (sops/apply-session-overrides {:model "default/m" :tools/mode :classic}
                                            (session/load-metadata "src-s"))]
      (is (= "custom/fast" (:model eff)))
      (is (= :hybrid (:tools/mode eff))))
    (let [fk (sops/fork-session! "src-s" "fork-s" {:up-to-turn 3})]
      (is (:ok? fk))
      (is (= 3 (:turns fk)))
      (is (= "src-s" (:parent/session-id (session/load-metadata "fork-s")))))
    (let [rw (sops/rewind-session! "src-s" 2)]
      (is (:ok? rw))
      (is (= 2 (:remaining rw)))
      (is (:checkpoint-cleared? rw) "checkpoint watermark >= remaining turns must be cleared")
      (is (nil? (compression/load-checkpoint "src-s"))))
    (let [sum (sops/session-summary "src-s")]
      (is (= 2 (:turns sum)))
      (is (false? (:watermark-drift? sum)))
      (is (str/includes? (sops/format-session-summary sum) "Session: src-s")))))

(deftest hygiene-lru-and-offload-cap-test
  (with-temp-home
    (let [home (config/home)
          sdir (fs/path home "state" "sessions")
          cpdir (fs/path home "state" "session-compaction")
          mdir (fs/path home "state" "session-metadata")
          tdir (fs/path home "state" "tool-outputs")]
      (doseq [d [sdir cpdir mdir tdir]] (fs/create-dirs d))
      ;; 1. Litter in top-level sessions dir
      (spit (str (fs/path sdir "old.edn.archived-123")) "[]")
      ;; 2. Watermark drift checkpoint (watermark 50 for 2-turn session)
      (spit (str (fs/path sdir "live.edn")) (pr-str [{:user/input "a"} {:user/input "b"}]))
      (spit (str (fs/path cpdir "live.edn")) (pr-str {:last-summarized-turn 50 :tiers []}))
      ;; 3. Orphan metadata
      (spit (str (fs/path mdir "ghost.edn")) (pr-str {:session/id "ghost"}))
      ;; 4. LRU tool-outputs cap
      (spit (str (fs/path tdir "a.txt")) (apply str (repeat 6000 "a")))
      (Thread/sleep 15)
      (spit (str (fs/path tdir "b.txt")) (apply str (repeat 6000 "b")))
      (let [hyg (self-heal/heal-session-hygiene!)
            lru (self-heal/prune-tool-outputs-lru! {:max-total-bytes 8000})]
        (is (= 1 (:moved-litter hyg)))
        (is (= 1 (:healed-checkpoints hyg)))
        (is (= 1 (:pruned-orphan-metadata hyg)))
        (is (= 1 (:deleted lru)))
        (is (not (fs/exists? (fs/path tdir "a.txt"))))
        (is (fs/exists? (fs/path tdir "b.txt")))))
    ;; 5. Offload cap at 5 MB preserves head + tail
    (let [over (apply str (concat (repeat 2621440 "H") (repeat 100000 "M") (repeat 2621440 "T")))
          p (aci/offload-output! "cap-s" "shell" over)
          saved (slurp p)]
      (is (< (count saved) (+ aci/max-offload-bytes 200)))
      (is (str/starts-with? saved "HHHH"))
      (is (str/ends-with? saved "TTTT"))
      (is (str/includes? saved "offload capped at 5 MB")))))

(deftest telegram-session-commands-dispatch-test
  (is (= :session (intake/chat-command "/session")))
  (is (= :compact (intake/chat-command "/compact")))
  (is (= :rewind (intake/chat-command "/rewind 2")))
  (is (= :fork (intake/chat-command "/fork exp-1"))))
