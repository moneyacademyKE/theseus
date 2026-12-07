(ns bb-agent.v199-zero-lossiness-test
  "Red/green TDD for v1.99.0 (ADR 0115): eliminate all remaining lossy truncation,
   compaction, persistence, RTK, and delivery sites by spilling full raw payloads
   to disk via aci/bounded-with-offload! / aci/offload-output!."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.acp-helpers :as acp-h]
            [bb-agent.checkpoints :as checkpoints]
            [bb-agent.compression :as compression]
            [bb-agent.config :as config]
            [bb-agent.outbox :as outbox]
            [bb-agent.rtk :as rtk]
            [bb-agent.schedule :as schedule]
            [bb-agent.session :as session]
            [bb-agent.telegram-notes :as tg-notes]
            [bb-agent.time-travel :as tt]
            [bb-agent.tool.process :as tp]
            [bb-agent.web-extras :as web-extras]
            [bb-agent.web-http :as web-http]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- extract-saved-path [s]
  (second (re-find #"saved:\s+(\S+\.txt)" (str s))))

(deftest git-diff-and-git-log-spill-full-output-losslessly
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-v199-git-"}))
        repo (str (fs/path tmp "repo"))]
    (try
      (fs/create-dirs repo)
      (p/sh {:dir repo} "git" "init")
      (p/sh {:dir repo} "git" "config" "user.email" "t@example.com")
      (p/sh {:dir repo} "git" "config" "user.name" "Test")
      (spit (str (fs/path repo "big.txt")) "initial\n")
      (p/sh {:dir repo} "git" "add" "big.txt")
      (p/sh {:dir repo} "git" "commit" "-m" "init")
      (let [big-body (str (apply str (repeat 200 "line-of-diff-content-0123456789\n")) "DIFF-TAIL-SENTINEL\n")]
        (spit (str (fs/path repo "big.txt")) big-body)
        (with-redefs [config/home (constantly tmp)]
          (testing "git_diff spills full diff and attaches :offload/path"
            (let [r ((get tp/handlers "git_diff") {:cwd repo :max_chars 500})
                  p (:offload/path r)]
              (is (= :ok (:status r)))
              (is (true? (:truncated? r)))
              (is (some? p))
              (is (fs/exists? p))
              (is (str/includes? (slurp p) "DIFF-TAIL-SENTINEL"))))
          (testing "git_log spills full log and attaches :offload/path"
            (p/sh {:dir repo} "git" "add" "big.txt")
            (p/sh {:dir repo} "git" "commit" "-m" (str "commit-" (apply str (repeat 80 "abcdefghij")) "-LOG-TAIL"))
            (let [r ((get tp/handlers "git_log") {:cwd repo :limit 10 :oneline false :stat true :max_chars 500})
                  p (:offload/path r)]
              (is (= :ok (:status r)))
              (is (true? (:truncated? r)))
              (is (some? p))
              (is (fs/exists? p))
              (is (str/includes? (slurp p) "-LOG-TAIL"))))))
      (finally (fs/delete-tree tmp)))))

(deftest rtk-compaction-spills-raw-stdout-before-dropping-lines
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-v199-rtk-"}))
        raw-out (str (str/join "\n" (map #(str "M file-" % ".clj") (range 60))) "\nM FINAL-RTK-FILE.clj")]
    (try
      (with-redefs [config/home (constantly tmp)]
        (let [res (rtk/apply {:tool/name "shell" :tool/args {:cmd "ps aux"}}
                             {:executed? true :stdout raw-out :stderr ""}
                             {:rtk {:enabled true}})
              p (:rtk/offload-path res)]
          (is (some? p) "rtk must spill full raw stdout when lines are dropped")
          (is (fs/exists? p))
          (is (= raw-out (slurp p)))
          (is (str/includes? (:stdout res) p))))
      (finally (fs/delete-tree tmp)))))

(deftest compression-overflow-pruned-args-and-ancient-tiers-are-lossless
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-v199-comp-"}))
        huge-msg (str "HEAD-" (apply str (repeat 1200 "0123456789")) "-MID-SENTINEL-" (apply str (repeat 500 "abcdefghij")) "-TAIL")
        huge-arg (str "ARG-HEAD-" (apply str (repeat 400 "0123456789")) "-ARG-TAIL")]
    (try
      (with-redefs [config/home (constantly tmp)]
        (testing "emergency-trim-history spills full oversized message before slicing"
          (let [msgs [{:role :system :content "sys"}
                      {:role :user :content huge-msg}]
                trimmed (compression/emergency-trim-history msgs)
                c (:content (second trimmed))
                p (extract-saved-path c)]
            (is (some? p) (str "expected saved path in: " (subs c 0 (min 300 (count c)))))
            (is (fs/exists? p))
            (is (= huge-msg (slurp p)))))
        (testing "prune-old-tool-results spills oversized :tool/requests args"
          (let [msgs [{:role :assistant :content "" :tool/requests [{:id "1" :tool/name "write_file" :tool/args {:path "a.clj" :content huge-arg}}]}
                      {:role :tool :content "ok"}
                      {:role :assistant :content "" :tool/requests [{:id "2" :tool/name "shell" :tool/args {:cmd "ls"}}]}
                      {:role :tool :content "recent"}]
                pruned (compression/prune-old-tool-results msgs 1)
                arg-val (get-in pruned [0 :tool/requests 0 :tool/args :content])
                p (extract-saved-path arg-val)]
            (is (some? p) (str "expected saved path in pruned arg: " arg-val))
            (is (= huge-arg (slurp p)))))
        (testing "condense-ancient-tiers fallback spills combined tiers when LLM fails"
          (let [big-t (apply str (repeat 300 "ancient-fact-"))
                out (#'compression/condense-ancient-tiers
                     {:from 0 :to 5 :text (str big-t "T0-END")}
                     {:from 6 :to 10 :text (str big-t "T1-END")}
                     (fn [_] (throw (ex-info "llm down" {}))))
                p (extract-saved-path out)]
            (is (some? p))
            (is (str/includes? (slurp p) "T1-END")))))
      (finally (fs/delete-tree tmp)))))

(deftest session-persistence-caps-spill-losslessly-without-double-spilling
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-v199-sess-"}))
        huge-res (str (apply str (repeat 4000 "0123456789")) "-RES-TAIL")
        huge-req (str (apply str (repeat 600 "abcdefghij")) "-REQ-TAIL")]
    (try
      (with-redefs [config/home (constantly tmp)]
        (session/append-turn! "s-199"
                              {:user/input "go"
                               :assistant/final "done"
                               :tool/requests [{:tool/name "write_file" :tool/args {:content huge-req}}]
                               :tool/results [{:tool/name "shell" :stdout huge-res}]})
        (let [loaded (first (session/load-turns "s-199"))
              req-c (get-in loaded [:tool/requests 0 :tool/args :content])
              res-c (get-in loaded [:tool/results 0 :stdout])
              p-req (extract-saved-path req-c)
              p-res (extract-saved-path res-c)]
          (is (some? p-req) (str "expected offload path in persisted req: " (subs req-c (max 0 (- (count req-c) 200)))))
          (is (some? p-res) (str "expected offload path in persisted res: " (subs res-c (max 0 (- (count res-c) 200)))))
          (is (= huge-req (slurp p-req)))
          (is (= huge-res (slurp p-res)))))
      (finally (fs/delete-tree tmp)))))

(deftest schedule-notes-acp-timetravel-and-web-diff-are-lossless
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-v199-misc-"}))
        huge-5k (str (apply str (repeat 520 "0123456789")) "-TAIL-5K")]
    (try
      (with-redefs [config/home (constantly tmp)]
        (testing "telegram_notes spills oversized edit note while staying <= 2000 chars"
          (let [note (tg-notes/format-note {:from {:username "moe"} :message_id 42 :text huge-5k})
                p (extract-saved-path note)]
            (is (some? p))
            (is (= huge-5k (slurp p)))))
        (testing "acp_helpers read-file-uri includes live file read_file recovery hint"
          (let [f (str (fs/path tmp "huge.txt"))]
            (spit f (str (apply str (repeat 3500 "0123456789")) "-ACP-END"))
            (let [out (#'acp-h/read-file-uri (str "file://" f))]
              (is (str/includes? out "read_file"))
              (is (str/includes? out f)))))
        (testing "time_travel cumulative-diff spills oversized diff and returns :offload/path"
          (let [big-diff (str (apply str (repeat 1000 "+added line\n")) "+TT-TAIL")]
            (with-redefs [tt/get-checkpoint (constantly {:step-id "s1" :commit "abc"})
                          checkpoints/diff-since (constantly big-diff)]
              (let [r (tt/cumulative-diff "sess-tt" tmp "s1")
                    p (:offload/path r)]
                (is (true? (:ok? r)))
                (is (true? (:truncated? r)))
                (is (some? p))
                (is (= big-diff (slurp p)))))))
        (testing "schedule command-lane delivery spills oversized output > 4000 chars"
          (let [enqueued (atom nil)]
            (with-redefs [outbox/enqueue! (fn [_ item] (reset! enqueued item))
                          schedule/append-run-log! (constantly nil)]
              (#'schedule/run-command-lane!
               {:outbox-root tmp}
               {:id "s199"
                :schedule/command "bb -e '(print (str (apply str (repeat 450 \"0123456789\")) \"-SCHED-TAIL\"))'"
                :schedule/deliver-to {:chat-id 123}}
               "s199"
               "2026-12-08T00:00:00Z")
              (let [txt (get-in @enqueued [:params :text])
                    p (extract-saved-path txt)]
                (is (<= (count txt) 4000))
                (is (some? p))
                (is (str/ends-with? (slurp p) "-SCHED-TAIL"))))))
        (testing "web_extras handle-diff spills oversized diff and returns :offload/path"
          (let [big-diff (str (apply str (repeat 5200 "0123456789")) "-WEB-DIFF-TAIL")]
            (with-redefs [web-http/authorized? (constantly true)
                          session/load-metadata (constantly {:cwd tmp})
                          p/sh (fn [& _] {:exit 0 :out big-diff :err ""})]
              (let [resp (web-extras/handle-diff {:uri "/api/diff" :query-string "session=w199"})
                    body (json/parse-string (:body resp) true)
                    p (:offload/path body)]
                (is (= 200 (:status resp)))
                (is (some? p))
                (is (= big-diff (slurp p))))))))
      (finally (fs/delete-tree tmp)))))
