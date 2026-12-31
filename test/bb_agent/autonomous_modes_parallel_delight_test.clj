(ns bb-agent.autonomous-modes-parallel-delight-test
  "ADR 0147: Red/Green TDD for:
   - Parallel delight executor (runs off caller thread, never blocks session)
   - Telegram-native GIF/sticker delight (no image_gen in delight chips)
   - Flow Card keyboard has only Stop (CodeMode & Escalation are autonomous)
   - Autonomous Hybrid CodeMode promotion after N tool rounds in core/run-turn!
   - Autonomous Escalation on consecutive tool errors in core/run-turn!"
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.core :as core]
            [bb-agent.provider :as provider]
            [bb-agent.telegram-delight :as delight]
            [bb-agent.tool :as tool]
            [bb-agent.tool-efficiency :as eff]
            [bb-agent.tools :as tools]
            [bb-agent.workflow :as workflow]
            [clojure.test :refer [deftest is]]))

(defn- with-temp-home [f]
  (let [dir (str (fs/create-temp-dir {:prefix "theseus-auto-"}))]
    (try
      (with-redefs [config/home (fn [] dir)]
        (f dir))
      (finally
        (fs/delete-tree dir)))))

(deftest delight-runs-in-parallel-and-uses-telegram-gifs-without-buttons
  (let [caller-tid (.getId (Thread/currentThread))
        worker-tid (promise)
        _ (delight/run-parallel! #(deliver worker-tid (.getId (Thread/currentThread))))
        wt (deref worker-tid 2000 :timeout)
        chips (delight/next-move-chips {:tool/results [] :assistant/final "hi"})]
    (is (number? wt))
    (is (not= caller-tid wt) "delight must execute on dedicated parallel thread")
    (is (nil? (delight/steering-keyboard "s-1")) "no inline buttons on Flow Card")
    (is (nil? (delight/next-move-keyboard {:tool/results [] :assistant/final "hi"})) "no inline buttons on replies")
    (is (not (some #(= "gen_visual" (:action %)) chips))
        "delight chips must use native Telegram GIFs, not image_gen")
    (is (map? (get delight/default-mood-gifs :shipped)))))

(deftest core-autonomously-promotes-classic-to-hybrid-codemode
  (with-temp-home
   (fn [dir]
     (let [round (atom 0)
           tool-counts (atom [])
           events (atom [])]
       (spit (str (fs/path dir "a.txt")) "hello\n")
       (with-redefs [provider/complete
                     (fn [_prov req]
                       (swap! tool-counts conj (count (:provider/tools req)))
                       (let [r (swap! round inc)]
                         (if (<= r 3)
                           {:content ""
                            :tool/requests [{:tool/id (str "c" r)
                                             :tool/name "list_files"
                                             :tool/args {:path dir :depth r}}]
                            :usage {:input 10 :output 5}}
                           {:content "All done." :usage {:input 10 :output 5}})))]
         (let [turn (core/run-turn!
                     {:provider :fake
                      :model "m"
                      :cwd dir
                      :react-ack false
                      :tools/mode :classic
                      :tools/auto-hybrid-after-rounds 2
                      :approval/mode :auto-all
                      :status/emit #(swap! events conj %)}
                     "inspect files")]
           (is (true? (:turn/auto-hybrid? turn)))
           (is (some #(and (= :codemode/auto-promoted (:status %))
                           (= :codemode (:to %))) @events))
           (is (= (first @tool-counts) (last @tool-counts))
               "tool schema list stays prefix-stable across auto-promotion to preserve provider KV cache")
           (is (= 0 (:cache/prefix-changes turn))
               "auto-promotion must not trigger a mid-turn KV-cache prefix shift")))))))

(deftest shell-streak-nudger-fires-at-2-for-single-cmd-and-spares-batch
  (eff/reset-session! "s-sh2")
  (is (nil? (eff/record-and-advise! "s-sh2" "shell" {:cmd "echo 1"} {:status :ok})))
  (is (string? (eff/record-and-advise! "s-sh2" "shell" {:cmd "echo 2"} {:status :ok})))
  (is (nil? (eff/record-and-advise! "s-sh2" "shell" {:commands ["echo 3" "echo 4"]} {:status :ok}))))

(deftest core-autonomously-escalates-on-consecutive-tool-errors
  (with-temp-home
   (fn [dir]
     (let [round (atom 0)
           events (atom [])
           seen-models (atom [])]
       (with-redefs [provider/complete
                     (fn [_prov req]
                       (swap! seen-models conj (:model req))
                       (let [r (swap! round inc)]
                         (if (<= r 2)
                           {:content ""
                            :tool/requests [{:tool/id (str "e" r)
                                             :tool/name "read_file"
                                             :tool/args {:path (str (fs/path dir (str "missing-" r ".txt")))}}]
                            :usage {:input 10 :output 5}}
                           {:content "Recovered cleanly." :usage {:input 10 :output 5}})))]
         (let [turn (core/run-turn!
                     {:provider :fake
                      :model "fast-m"
                      :escalation/model "strong-m"
                      :cwd dir
                      :react-ack false
                      :approval/mode :auto-all
                      :status/emit #(swap! events conj %)}
                     "read missing files")]
           (is (true? (:turn/auto-escalated? turn)))
           (is (some #(= :infered/escalate (:status %)) @events))
           (is (some #(= "strong-m" %) @seen-models)
               "autonomous escalation must switch to :escalation/model")))))))

(deftest codemode-locks-shell-and-bb-eval-against-discover-tools-jailbreak
  (with-temp-home
   (fn [dir]
     (let [found (set (map #(get-in % [:function :name])
                           (tools/search-deferred-tools {:tools/mode :codemode}
                                                        "shell bb_eval read_file")))
           active (set (map #(get-in % [:function :name])
                            (tools/active-definitions {:tools/mode :codemode
                                                       :tools/discovered #{"shell" "bb_eval" "read_file"}})))
           disc (tool/handle-tool-request
                 {:tool/name "discover_tools"
                  :tool/args {:query "shell execute bb_eval read_file"}}
                 {:tools/mode :codemode :approval/mode :auto-all})
           blocked (tool/handle-tool-request
                    {:tool/name "shell"
                     :tool/args {:cmd "echo hi" :cwd dir}}
                    {:tools/mode :codemode :approval/mode :auto-all :cwd dir})
           inside-wf (tool/handle-tool-request
                      {:tool/name "shell"
                       :tool/args {:cmd "echo inside-wf" :cwd dir}}
                      {:tools/mode :codemode :workflow/depth 1 :approval/mode :auto-all :cwd dir})
           opted-out (tool/handle-tool-request
                      {:tool/name "shell"
                       :tool/args {:cmd "echo opt-out" :cwd dir}}
                      {:tools/mode :codemode :tools/codemode-allow-raw-shell? true
                       :approval/mode :auto-all :cwd dir})]
       (is (contains? found "read_file"))
       (is (not (contains? found "shell")) "discover_tools must not unlock shell in :codemode")
       (is (not (contains? found "bb_eval")) "discover_tools must not unlock bb_eval in :codemode")
       (is (contains? active "read_file"))
       (is (not (contains? active "shell")))
       (is (not (contains? active "bb_eval")))
       (is (not (some #{"shell" "bb_eval"} (:discovered disc))))
       (is (= :denied (:status blocked)))
       (is (false? (:executed? blocked)))
       (is (= :codemode-lock (:denial/source blocked)))
       (is (= :ok (:status inside-wf)) "t/shell inside run_workflow must still execute")
       (is (= :ok (:status opted-out)) "explicit opt-out must restore raw shell")))))

(deftest shell-batch-gate-enforces-batching-across-interleaved-calls-and-resets
  (with-temp-home
   (fn [dir]
     (let [sid "s-batch-gate"
           cfg {:session/id sid :approval/mode :auto-all :cwd dir}]
       (eff/reset-session! sid)
       (spit (str (fs/path dir "note.txt")) "hi\n")
       ;; 4 single-command shell calls (interleaved with read_file) succeed
       (dotimes [i 4]
         (let [r (tool/handle-tool-request {:tool/name "shell" :tool/args {:cmd (str "echo " i) :cwd dir}} cfg)]
           (is (= :ok (:status r)) (str "call " i " should succeed")))
         (tool/handle-tool-request {:tool/name "read_file" :tool/args {:path (str (fs/path dir "note.txt"))}} cfg))
       ;; 5th single-command shell call is mechanically blocked
       (let [blocked (tool/handle-tool-request {:tool/name "shell" :tool/args {:cmd "echo 5" :cwd dir}} cfg)]
         (is (= :denied (:status blocked)))
         (is (false? (:executed? blocked)))
         (is (= :shell-batch-gate (:denial/source blocked))))
       ;; Inside run_workflow (:workflow/depth 1) is never blocked
       (let [wf-ok (tool/handle-tool-request {:tool/name "shell" :tool/args {:cmd "echo wf" :cwd dir}}
                                             (assoc cfg :workflow/depth 1))]
         (is (= :ok (:status wf-ok))))
       ;; Using shell {:commands [...]} succeeds AND resets the gate
       (let [batched (tool/handle-tool-request {:tool/name "shell" :tool/args {:commands ["echo a" "echo b"] :cwd dir}} cfg)
             after-reset (tool/handle-tool-request {:tool/name "shell" :tool/args {:cmd "echo fresh" :cwd dir}} cfg)]
         (is (= :ok (:status batched)))
         (is (= :ok (:status after-reset)) "batching must reset single-shell gate"))))))

(deftest workflow-heals-invalid-string-escapes-and-nudges-micro-workflows
  (let [raw "(let [cmd \"grep -E '\\(foo\\)|\\{bar\\}' a\\.txt \\$HOME\\/x\\n\" rx #\"\\d+\\.\\d+\"] [(re-find rx \"12.3\") cmd])"
        res (workflow/run-workflow! {:script raw} {})]
    (is (= :ok (:status res)) "invalid bash/regex escapes in string literals must auto-heal before SCI eval")
    (is (= "12.3" (first (:result res))) "regex literals must stay untouched")
    (is (.contains ^String (second (:result res)) "\\(foo\\)")))
  (eff/reset-session! "s-mwf")
  (is (nil? (eff/record-and-advise! "s-mwf" "run_workflow" {} {:status :ok :tool-calls 1 :agent-calls 0})))
  (is (nil? (eff/record-and-advise! "s-mwf" "run_workflow" {} {:status :ok :tool-calls 1 :agent-calls 0})))
  (let [hint (eff/record-and-advise! "s-mwf" "run_workflow" {} {:status :ok :tool-calls 1 :agent-calls 0})]
    (is (string? hint) "3rd consecutive 1-call run_workflow must emit batching hint")
    (is (.contains ^String hint "Batch")))
  (is (nil? (eff/record-and-advise! "s-mwf" "run_workflow" {} {:status :ok :tool-calls 4 :agent-calls 0}))
      "batched run_workflow must reset micro-workflow streak")
  (is (nil? (eff/record-and-advise! "s-mwf" "run_workflow" {} {:status :ok :tool-calls 1 :agent-calls 0}))))
