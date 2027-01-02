(ns bb-agent.workflow-test
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.session :as session]
            [bb-agent.tool :as tool]
            [bb-agent.tools :as tools]
            [bb-agent.workflow :as wf]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]])
  (:import (java.util.concurrent CountDownLatch TimeUnit)))

(deftest code-mode-tool-chaining-and-filtering
  (testing "script chains call-tool in a loop and returns only the compact aggregate"
    (let [calls (atom [])
          res (wf/run-workflow!
               {:script "(let [files (:files args)
                               counts (mapv (fn [f]
                                              (let [r (call-tool \"read_file\" {:path f})]
                                                [f (count (:output r))]))
                                            files)]
                           (phase \"aggregate\")
                           (log \"processed\" (count counts) \"files\")
                           {:total (reduce + (map second counts)) :files (mapv first counts)})"
                :args {:files ["a.clj" "b.clj"]}
                :description "Count chars across files"}
               {:workflow/call-tool (fn [tname targs]
                                      (swap! calls conj [tname targs])
                                      {:status :ok :output (if (= "a.clj" (:path targs)) "12345" "678")})})]
      (is (= :ok (:status res)))
      (is (= 2 (count @calls)))
      (is (= {:total 8 :files ["a.clj" "b.clj"]} (:result res)))
      (is (some #(str/includes? % "processed 2 files") (:logs res))))))

(deftest parallel-fanout-runs-concurrently-and-preserves-order
  (testing "parallel executes items concurrently and returns results in original order"
    (let [entered (CountDownLatch. 2)
          res (wf/run-workflow!
               {:script "(parallel [:first :second]
                           (fn [item]
                             (:output (call-tool \"probe\" {:item item}))))"}
               {:workflow/call-tool
                (fn [_ {:keys [item]}]
                  (.countDown entered)
                  (let [both? (.await entered 2 TimeUnit/SECONDS)]
                    (when (= item :first) (Thread/sleep 30))
                    {:status :ok :output [item both?]}))})]
      (is (= :ok (:status res)))
      (is (= [[:first true] [:second true]] (:result res))))))

(deftest pipeline-phase-log-and-agent-primitive
  (testing "pipeline, phase emit, and agent primitive with :format :json work together"
    (let [emitted (atom [])
          res (wf/run-workflow!
               {:script "(phase \"analyze\")
                         (let [items (pipeline [\"x\" \"y\"]
                                       (fn [k]
                                         (agent (str \"analyze \" k) {:role \"analyst\" :format :json})))]
                           (phase \"done\")
                           items)"
                :description "Staged agent pipeline"}
               {:status/emit #(swap! emitted conj %)
                :workflow/run-agent (fn [prompt opts]
                                      (str "{\"ok\":true,\"role\":\"" (:role opts) "\",\"p\":\"" prompt "\"}"))})]
      (is (= :ok (:status res)))
      (is (= 2 (count (:result res))))
      (is (every? true? (map :ok (:result res))))
      (is (= ["analyze" "done"] (keep #(when (= :workflow/phase (:status %)) (:phase %)) @emitted))))))

(deftest sandbox-security-caps-and-timeout
  (testing "blocks System/exit and raw slurp inside workflow sandbox"
    (let [r1 (wf/run-workflow! {:script "(System/exit 1)"} {})
          r2 (wf/run-workflow! {:script "(slurp \"/etc/passwd\")"} {})]
      (is (= :error (:status r1)))
      (is (= :error (:status r2)))))
  (testing "blocks nested run_workflow recursion"
    (let [r (wf/run-workflow! {:script "(call-tool \"run_workflow\" {:script \"1\"})"}
                              {:workflow/call-tool (fn [_ _] {:status :ok})})]
      (is (= :error (:status r)))
      (is (str/includes? (str (:error/message r)) "recursive"))))
  (testing "enforces max-tool-calls and max-agents caps"
    (let [r-tools (wf/run-workflow! {:script "(dotimes [i 5] (call-tool \"ping\" {:i i}))"}
                                    {:workflow/max-tool-calls 2
                                     :workflow/call-tool (fn [_ _] {:status :ok})})
          r-agents (wf/run-workflow! {:script "(dotimes [i 4] (agent (str \"q\" i)))"}
                                     {:workflow/max-agents 2
                                      :workflow/run-agent (fn [_ _] "ok")})]
      (is (= :error (:status r-tools)))
      (is (= :error (:status r-agents)))))
  (testing "enforces wall-clock timeout-ms"
    (let [r (wf/run-workflow! {:script "(loop [] (recur))" :timeout-ms 100} {})]
      (is (= :error (:status r)))
      (is (str/includes? (str/lower-case (str (:error/message r))) "timed out")))))

(deftest tool-router-dispatches-run-workflow
  (testing "tool/handle-tool-request runs run_workflow under :auto-safe"
    (let [res (tool/handle-tool-request
               {:tool/name "run_workflow"
                :approval/policy :auto-safe
                :tool/args {:script "(+ 20 22)" :description "smoke"}}
               {})]
      (is (= :ok (:status res)))
      (is (= 42 (:result res))))))

(deftest v2-bounded-result-no-unbounded-leak
  (testing "oversized return values omit raw :result and bound :output to 16KB"
    (let [res (wf/run-workflow! {:script "(apply str (repeat 25000 \"z\"))"} {})]
      (is (= :ok (:status res)))
      (is (nil? (:result res)) "unbounded :result must not leak into tool result")
      (is (<= (count (:output res)) 17000))
      (is (str/includes? (:output res) "truncated")))))

(deftest v2-parent-cancellation-aborts-workflow
  (testing "parent :turn/cancelled? stops call-tool immediately"
    (let [cancelled (atom true)
          res (wf/run-workflow! {:script "(call-tool \"read_file\" {:path \"a\"})"}
                                {:turn/cancelled? #(deref cancelled)
                                 :workflow/call-tool (fn [_ _] {:status :ok})})]
      (is (= :error (:status res)))
      (is (str/includes? (str/lower-case (str (:error/message res))) "cancel")))))

(deftest v2-stateful-make-agent-keeps-session-id
  (testing "make-agent reuses the same child session-id across multiple calls"
    (let [seen-sids (atom [])
          res (wf/run-workflow!
               {:script "(let [rev (make-agent \"You review code.\" {:role \"Reviewer\"})
                               r1 (rev \"first pass\")
                               r2 (rev \"second pass\")]
                           [r1 r2])"}
               {:workflow/run-agent (fn [prompt opts]
                                      (swap! seen-sids conj (:session-id opts))
                                      (str "ok:" prompt))})]
      (is (= :ok (:status res)))
      (is (= 2 (count @seen-sids)))
      (is (some? (first @seen-sids)))
      (is (= (first @seen-sids) (second @seen-sids))
          "stateful agent must reuse one child session across turns"))))

(deftest v2-trajectory-reads-and-filters-parent-session
  (testing "trajectory returns filtered prior turns/tool outputs from parent session"
    (let [tmp (str (fs/create-temp-dir {:prefix "theseus-wf-traj-"}))]
      (try
        (with-redefs [config/home (constantly tmp)]
          (session/append-turn! "parent-s1"
                                {:user/input "run tests"
                                 :assistant/final "tests failed"
                                 :tool/results [{:tool/name "shell" :status :error :output "FAIL 1"}
                                                {:tool/name "read_file" :status :ok :output "code"}]})
          (let [res (wf/run-workflow!
                     {:script "(let [steps (trajectory {:tool \"shell\" :last 5})]
                                 (mapv :output steps))"}
                     {:session/id "parent-s1"})]
            (is (= :ok (:status res)))
            (is (= ["FAIL 1"] (:result res)))))
        (finally
          (fs/delete-tree tmp))))))

(deftest v2-denied-call-tool-returns-denied-flag
  (testing "denied tool calls inside workflow return :denied? true without blocking"
    (let [res (wf/run-workflow!
               {:script "(let [r (call-tool \"shell\" {:cmd \"echo hi\"})]
                           [(:status r) (:denied? r)])"}
               {:workflow/call-tool (fn [_ _] {:status :denied :error/message "denied"})})]
      (is (= :ok (:status res)))
      (is (= [:denied true] (:result res))))))

(deftest t-ok-and-call-tool-bang-surface-stderr-and-exit-code
  (testing "a failing t/shell through t/ok! carries the stderr tail and exit code"
    (let [res (wf/run-workflow!
               {:script "(try (t/ok! (t/shell {:cmd \"false\"}))
                            (catch Exception e
                              {:message (ex-message e)
                               :stderr (:stderr (ex-data e))
                               :exit (:exit/code (ex-data e))}))"}
               {:workflow/call-tool
                (fn [_ _]
                  {:tool/name "shell"
                   :status :error
                   :error/message "Shell command failed"
                   :stderr "line one of noise\nUnknown JSON field: \"isLatest\"\nAvailable fields:\n  apiUrl\n"
                   :exit/code 1})})]
      (is (= :ok (:status res)))
      (let [d (:result res)]
        (is (str/includes? (:message d) "Unknown JSON field"))
        (is (str/includes? (:message d) "exit: 1"))
        (is (str/includes? (:stderr d) "Unknown JSON field"))
        (is (= 1 (:exit d))))))
  (testing "call-tool! uses the same diagnostic unwrap"
    (let [res (wf/run-workflow!
               {:script "(try (call-tool! \"shell\" {:cmd \"false\"})
                            (catch Exception e (ex-message e)))"}
               {:workflow/call-tool
                (fn [_ _]
                  {:status :error :error/message "Shell command failed"
                   :stderr "permission denied" :exit/code 126})})]
      (is (= :ok (:status res)))
      (is (str/includes? (str (:result res)) "permission denied"))
      (is (str/includes? (str (:result res)) "exit: 126")))))

(deftest non-user-ns-binding-preserves-sandbox-primitives
  (testing "calling run-workflow! with ambient *ns* outside user still resolves call-tool"
    (let [res (binding [*ns* (the-ns 'bb-agent.workflow-test)]
                (wf/run-workflow!
                 {:script "(:output (call-tool \"ping\" {}))"}
                 {:workflow/call-tool (fn [_ _] {:status :ok :output "pong"})}))]
      (is (= :ok (:status res)))
      (is (= "pong" (:result res))))))

(deftest parallel-one-arg-thunks-and-sandbox-sdk-hint
  (testing "1-arg (parallel thunks) runs 0-arg functions concurrently and preserves order"
    (let [entered (CountDownLatch. 2)
          res (wf/run-workflow!
               {:script "(parallel [(fn [] (:output (call-tool \"probe\" {:item :a})))
                                    (fn [] (:output (call-tool \"probe\" {:item :b})))])"}
               {:workflow/call-tool
                (fn [_ {:keys [item]}]
                  (.countDown entered)
                  (let [both? (.await entered 2 TimeUnit/SECONDS)]
                    (when (= item :a) (Thread/sleep 25))
                    {:status :ok :output [item both?]}))})]
      (is (= :ok (:status res)))
      (is (= [[:a true] [:b true]] (:result res)))))
  (testing "blocked slurp error includes t/* SDK hint"
    (let [r (wf/run-workflow! {:script "(slurp \"/etc/passwd\")"} {})]
      (is (= :error (:status r)))
      (is (str/includes? (str (:error/message r)) "t/read-file")))))

(deftest args-keys-are-keywords-and-the-hint-says-so
  (testing "a keyword-keyed :args reaches the script as (:k args)"
    (let [res (wf/run-workflow! {:script "(str (:k args))" :args {:k "v"}} {})]
      (is (= :ok (:status res)))
      (is (= "v" (:result res)))))
  (testing "a string-keyed :args is canonicalised onto the same keyword key"
    (let [res (wf/run-workflow! {:script "(str (:k args))" :args {"k" "v"}} {})]
      (is (= :ok (:status res)))
      (is (= "v" (:result res)))))
  (testing "the args hint names the keyword form and never the string form"
    (let [r (wf/run-workflow! {:script "(args/k)"} {})]
      (is (= :error (:status r)))
      (is (re-find #"\(:key args\)" (str (:error/message r))))
      (is (not (re-find #"get args" (str (:error/message r)))))))
  (testing "the run_workflow tool description names the keyword key spelling"
    (let [desc (get-in (first (filter #(= "run_workflow" (get-in % [:function :name]))
                                         tools/definitions))
                       [:function :parameters :properties "args" :description])]
      (is (re-find #":key args" (str desc))))))
