(ns bb-agent.repl-trace-test
  "Verification suite for v2.29.0 (ADR 0230):
   Programmable time-travel value inspector & structural timeline diffs
   via `repl_eval {:action \"trace\"}`."
  (:require [babashka.fs :as fs]
            [bb-agent.repl :as repl]
            [bb-agent.repl-session :as rs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(deftest repl-trace-run-records-call-tree-inspects-paths-pins-and-diffs-across-time
  (let [ws (str (fs/create-temp-dir {:prefix "theseus-v2290-trace-"}))
        sid "v2290-trace-sess"]
    (try
      (fs/create-dirs (fs/path ws "src" "demo"))
      (spit (str (fs/path ws "bb.edn")) "{:paths [\"src\"]}\n")
      (spit (str (fs/path ws "src" "demo" "pipe.clj"))
            (str "(ns demo.pipe)\n"
                 "(defn step-a [m] (assoc m :stage :a :nested {:score 10 :tags [:init :a]}))\n"
                 "(defn step-b [m] (assoc m :stage :b :nested {:score 42 :tags [:init :a :b]}))\n"
                 "(defn boom [m] (throw (ex-info \"bad-step\" {:bad (:stage m)})))\n"
                 "(defn pipeline [m] (step-b (step-a m)))\n"))
      (let [run-r (repl/run-repl-tool! {:action "trace" :op "run" :target "demo.pipe"
                                        :code "(demo.pipe/pipeline {:id 1 :stage :raw})"
                                        :cwd ws :session/id sid})
            status-after (repl/run-repl-tool! {:action "trace" :op "status" :cwd ws :session/id sid})
            tl (repl/run-repl-tool! {:action "trace" :op "timeline" :cwd ws :session/id sid})
            frames (:trace/frames tl)
            f-pipe (first (filter #(= "demo.pipe/pipeline" (:fn %)) frames))
            f-a (first (filter #(= "demo.pipe/step-a" (:fn %)) frames))
            f-b (first (filter #(= "demo.pipe/step-b" (:fn %)) frames))
            insp (repl/run-repl-tool! {:action "trace" :op "inspect" :idx (:idx f-b)
                                       :field "ret" :path [:nested :tags 2] :def "pinned_tag"
                                       :cwd ws :session/id sid})
            pinned-eval (repl/run-repl-tool! {:action "eval" :code "pinned_tag"
                                              :cwd ws :session/id sid})
            cross-diff (repl/run-repl-tool! {:action "trace" :op "diff"
                                             :from_idx (:idx f-a) :to_idx (:idx f-b)
                                             :cwd ws :session/id sid})
            single-diff (repl/run-repl-tool! {:action "trace" :op "diff"
                                              :idx (:idx f-b) :cwd ws :session/id sid})]
        (is (= :ok (:status run-r)) (pr-str run-r))
        (is (= 3 (:trace/frame-count run-r)))
        (is (empty? (:trace/traced status-after)) "one-shot run auto-untraces in finally")
        (is (= 3 (:trace/total tl)))
        (is (= 0 (:depth f-pipe)))
        (is (= (:idx f-pipe) (:parent-idx f-a)))
        (is (= (:idx f-pipe) (:parent-idx f-b)))
        (is (= :ok (:status insp)) (pr-str insp))
        (is (= ":b" (:value insp)))
        (is (str/ends-with? (str (:pinned insp)) "/pinned_tag"))
        (is (= ":b" (:value pinned-eval)))
        (is (= :ok (:status cross-diff)) (pr-str cross-diff))
        (is (false? (:equal? cross-diff)))
        (is (= :cross-frame (:mode cross-diff)))
        (is (str/includes? (str (:only-in-before cross-diff)) ":a"))
        (is (str/includes? (str (:only-in-after cross-diff)) "42"))
        (is (= :ok (:status single-diff)) (pr-str single-diff))
        (is (= :frame-in-out (:mode single-diff)))
        (is (str/includes? (str (:only-in-after single-diff)) ":b")))
      (let [err-run (repl/run-repl-tool! {:action "trace" :op "run" :target "demo.pipe/boom"
                                          :code "(demo.pipe/boom {:stage :x})"
                                          :cwd ws :session/id sid})
            err-tl (repl/run-repl-tool! {:action "trace" :op "timeline" :only_errors true
                                         :cwd ws :session/id sid})
            cleared (repl/run-repl-tool! {:action "trace" :op "clear" :cwd ws :session/id sid})
            empty-tl (repl/run-repl-tool! {:action "trace" :op "timeline" :cwd ws :session/id sid})]
        (is (= :error (:status err-run)))
        (is (= 1 (:trace/matched err-tl)))
        (is (= "bad-step" (get-in (first (:trace/frames err-tl)) [:error :message])))
        (is (true? (:trace/cleared? cleared)))
        (is (= 0 (:trace/total empty-tl))))
      (finally
        (rs/stop-server! ws)
        (fs/delete-tree ws)))))

(deftest repl-trace-stack-stats-find-threads-and-flowbook-roundtrip
  (let [ws (str (fs/create-temp-dir {:prefix "theseus-v2300-flowbook-"}))
        fb (str (fs/path ws "trace.edn.gz"))
        sid "v2300-fb-sess"]
    (try
      (fs/create-dirs (fs/path ws "src" "demo"))
      (spit (str (fs/path ws "bb.edn")) "{:paths [\"src\"]}\n")
      (spit (str (fs/path ws "src" "demo" "deep.clj"))
            (str "(ns demo.deep)\n"
                 "(defn leaf [m] (assoc m :done true :secret \"sk-1234567890abcdefghij123456\"))\n"
                 "(defn mid [m] (leaf (assoc m :mid 2 :n {:k 99})))\n"
                 "(defn top [m] (mid (assoc m :top 1)))\n"))
      (let [r1 (repl/run-repl-tool! {:action "trace" :op "run" :target "demo.deep"
                                     :code "(do (demo.deep/top {:init 0}) @(future (demo.deep/leaf {:bg true})))"
                                     :cwd ws :session/id sid})
            tl (repl/run-repl-tool! {:action "trace" :op "timeline" :cwd ws :session/id sid})
            frames (:trace/frames tl)
            f-leaf (first (filter #(and (= "demo.deep/leaf" (:fn %)) (some? (:parent-idx %))) frames))
            stk (repl/run-repl-tool! {:action "trace" :op "stack" :idx (:idx f-leaf) :cwd ws :session/id sid})
            sts (repl/run-repl-tool! {:action "trace" :op "stats" :cwd ws :session/id sid})
            fnd (repl/run-repl-tool! {:action "trace" :op "find"
                                      :code "(fn [{:keys [ret]}] (= 99 (get-in ret [:n :k])))"
                                      :cwd ws :session/id sid})
            threads (set (map :thread frames))
            saved (repl/run-repl-tool! {:action "trace" :op "save" :file fb :cwd ws :session/id sid})
            _ (repl/run-repl-tool! {:action "trace" :op "clear" :cwd ws :session/id sid})
            loaded (repl/run-repl-tool! {:action "trace" :op "load" :file fb :cwd ws :session/id sid})
            stk-after (repl/run-repl-tool! {:action "trace" :op "stack" :idx (:idx f-leaf) :cwd ws :session/id sid})
            insp-sec (repl/run-repl-tool! {:action "trace" :op "inspect" :idx (:idx f-leaf) :path [:secret]
                                           :cwd ws :session/id sid})]
        (is (= :ok (:status r1)) (pr-str r1))
        (is (= 4 (:trace/total tl)))
        (is (>= (count threads) 2) (str "expected main + future thread, got " threads))
        (is (= :ok (:status stk)) (pr-str stk))
        (is (= ["demo.deep/top" "demo.deep/mid" "demo.deep/leaf"] (mapv :fn (:trace/stack stk))))
        (is (= :ok (:status sts)) (pr-str sts))
        (is (= 3 (:trace/fn-count sts)))
        (is (= 2 (:calls (first (filter #(= "demo.deep/leaf" (:fn %)) (:trace/stats sts))))))
        (is (= :ok (:status fnd)) (pr-str fnd))
        (is (>= (:trace/matched fnd) 2))
        (is (= :ok (:status saved)) (pr-str saved))
        (is (= 4 (:trace/frame-count saved)))
        (is (= :ok (:status loaded)) (pr-str loaded))
        (is (= 4 (:trace/loaded loaded)))
        (is (= ["demo.deep/top" "demo.deep/mid" "demo.deep/leaf"] (mapv :fn (:trace/stack stk-after))))
        (is (not (str/includes? (str (:value insp-sec)) "sk-1234567890"))))
      (finally
        (rs/stop-server! ws)
        (fs/delete-tree ws)))))
