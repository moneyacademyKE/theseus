(ns bb-agent.restart-checkpoint-test
  (:require [babashka.fs :as fs]
            [bb-agent.autonomy-wiring :as autonomy]
            [bb-agent.bot-commands :as commands]
            [bb-agent.config :as config]
            [bb-agent.core :as core]
            [bb-agent.doctor :as doctor]
            [bb-agent.log-cap :as log-cap]
            [bb-agent.pending-turns :as pending]
            [bb-agent.session :as session]
            [bb-agent.session-lane :as lanes]
            [bb-agent.telegram-delivery :as delivery]
            [bb-agent.telegram-flow :as flow]
            [bb-agent.telegram-intake :as intake]
            [bb-agent.telegram-lifecycle :as lifecycle]
            [bb-agent.telegram-presence :as presence]
            [bb-agent.web-lane :as web-lane]
            [bb-agent.web-turn :as web]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private tg-route
  {:session/id "telegram--100200-topic-42" :channel :telegram
   :chat-id -100200 :thread-id 42 :group? true})

(def ^:private legacy-empty-envelope
  (str "[Auto-resume after daemon restart, attempt 1/2]\n"
       "A process restart occurred while you were processing the request below.\n"
       "Inspect current workspace/session state, do NOT blindly repeat already-completed side effects, and continue naturally to completion.\n\n"
       "Original request:\n"))

(defn- seed-journal! [home rows]
  (let [f (fs/path home "state" "pending-turns.edn")]
    (fs/create-dirs (fs/parent f))
    (spit (str f) (pr-str (into {} (map (juxt :session/id identity)) rows)))))

(defn- telegram-stubs [run!]
  {#'config/load-config (constantly {:telegram {}})
   #'core/run-turn! run!
   #'presence/with-typing-heartbeat (fn [_ _ _ f] (f))
   #'flow/make-flow (constantly nil)
   #'flow/flow-emit (constantly (constantly nil))
   #'flow/settle! (constantly nil)
   #'delivery/send-html! (constantly [])
   #'delivery/send-or-enqueue! (constantly nil)})

(deftest only-real-checkpoints-are-recoverable
  (fs/with-temp-dir [home {}]
    (let [image (str (fs/path home "chart.jpg"))]
      (spit image "fixture")
      (with-redefs [config/home (constantly (str home))]
        (doseq [[id entry] [["blank" {:prompt "  "}]
                            ["legacy" {:prompt legacy-empty-envelope}]
                            ["photo" {:images [{:path image :mime-type "image/jpeg"}]}]
                            ["missing-photo" {:images [{:path (str image ".gone")}]}]]]
          (pending/record-start! (assoc entry :session/id id :channel :telegram)))
        (is (= ["photo"] (mapv :session/id (pending/recoverable :telegram))))
        (is (nil? (pending/continuation-prompt (pending/get-entry "blank"))))
        (is (nil? (pending/bump-resume! "legacy")))
        (is (not (str/blank? (pending/continuation-prompt (pending/get-entry "photo")))))))))

(deftest boot-resumes-plan-in-its-topic-when-legacy-row-is-blank
  (fs/with-temp-dir [home {}]
    (let [calls (atom [])
          sid (:session/id tg-route)
          prompt "Resume the saved plan, then verify the next unfinished step."
          record! (fn [cfg text]
                    (swap! calls conj [(:session/id cfg) (:telegram/send-context cfg) text])
                    {:assistant/final "done"})]
      (with-redefs-fn
        (merge (telegram-stubs record!)
               {#'config/home (constantly (str home))
                #'lifecycle/acquire-instance-lock! (constantly true)
                #'lifecycle/install-shutdown-hook! (constantly nil)
                #'lifecycle/run-poll-cycles! (constantly nil)
                #'lifecycle/get-bot (constantly nil)
                #'log-cap/cap-log! (constantly nil)
                #'doctor/run-checks (constantly [])
                #'commands/register-safely! (constantly nil)
                #'autonomy/recover-orchestrators-async! (constantly nil)
                #'lanes/submit! (fn [_ _ f] (f))
                #'lifecycle/collect-resumable-plan-turns
                (fn [excluded] (when-not (contains? excluded sid) [(assoc tg-route :prompt prompt)]))})
        (fn []
          (doseq [old-row [{:prompt ""} {:prompt "A mismatched route" :thread-id 43}]]
            (reset! calls [])
            (pending/record-start! (merge tg-route old-row))
            (lifecycle/poll-loop!)
            (is (= [[sid {:chat-id -100200 :thread-id 42}]]
                   (mapv #(subvec % 0 2) @calls)))
            (is (str/includes? (or (get-in @calls [0 2]) "") prompt))))))))

(deftest telegram-restarts-retain-original-checkpoint-and-attachment
  (fs/with-temp-dir [home {}]
    (let [sid (:session/id tg-route)
          path (str (fs/path home "chart.jpg"))
          user-request "Compare these figures."
          snapshots (atom [])
          read-attempt (fn [cfg text]
                         (swap! snapshots conj {:prompt text :images (:user/images cfg)
                                                :checkpoint (pending/get-entry sid)})
                         {:assistant/final "done"})]
      (spit path "fixture")
      (with-redefs-fn
        (assoc (telegram-stubs read-attempt) #'config/home (constantly (str home)))
        (fn []
          (#'intake/run-telegram-turn! {} nil {} nil
           {:chat {:id -100200 :type "supergroup"} :is_topic_message true
            :message_thread_id 42 :text user-request
            :user/images [{:path path :mime-type "image/jpeg"}]}
           nil)
          (let [initial (:checkpoint (first @snapshots))]
            (is (str/includes? (:prompt initial) user-request))
            (is (= path (get-in initial [:user/images 0 :path])))
            (seed-journal! home [initial])
            (pending/record-tool! sid {:tool "read_file" :context "figures.md" :ok? true})
            (intake/resume-pending-turn! {} nil (pending/get-entry sid))
            (let [first-retry (:checkpoint (second @snapshots))]
              (is (= (:prompt initial) (:prompt first-retry)))
              (is (= 1 (:resume-count first-retry)))
              (seed-journal! home [first-retry])
              (intake/resume-pending-turn! {} nil (pending/get-entry sid)))
            (let [{:keys [prompt images checkpoint]} (nth @snapshots 2 nil)]
              (is (= 1 (count (re-seq #"\[Auto-resume after daemon restart" (or prompt "")))))
              (is (str/includes? (or prompt "") "figures.md"))
              (is (= path (:path (first images))))
              (is (= 2 (:resume-count checkpoint))))))))))

(deftest reboot-does-not-delete-checkpoints-owned-by-the-dead-process
  (fs/with-temp-dir [home {}]
    (with-redefs [config/home (constantly (str home))]
      (pending/record-start! (assoc tg-route :prompt "Continue the report"))
      (let [row (assoc (pending/get-entry (:session/id tg-route)) :owner/pid 2147483647)]
        (seed-journal! home [row])
        (is (= [(:session/id row)] (pending/stale-entries)) "ordinary zombie check recognizes the dead PID")
        (autonomy/boot-self-heal!)
        (is (= row (pending/get-entry (:session/id row))))))))

(defn- web-job [id sid status]
  {:job/id id :session/id sid :status status :text "original web request"
   :edit true :attachment-ids [] :submitted-at 1000})

(deftest web-restart-matches-job-and-does-not-rerun-edit
  (fs/with-temp-dir [home {}]
    (let [sid "web:restart"
          id "job-1"
          calls (atom [])
          lane-keys (atom [])
          edits (atom [])
          checkpoint (atom nil)]
      (with-redefs [config/home (constantly (str home))
                    config/load-config (constantly {})
                    lanes/submit! (fn [_ lane-key f] (swap! lane-keys conj lane-key) (f))
                    session/drop-last-turn! #(swap! edits conj %)
                    core/run-turn! (fn [_ text]
                                     (reset! checkpoint (pending/get-entry sid))
                                     (swap! calls conj text)
                                     {:assistant/final "continued"})]
        (try
          (let [row (assoc (pending/record-start! {:session/id sid :channel :web :job-id id
                                                  :prompt "original web request"})
                           :owner/pid 2147483647)]
            (web-lane/persist! {id (web-job id sid :running)} {})
            (seed-journal! home [row])
            (is (= [id] (:resumed (web/recover-lane! {:auto-resume? true}))))
            (is (= [(session/safe-session-id sid)] @lane-keys))
            (is (str/includes? (or (first @calls) "") "Original request:\noriginal web request"))
            (is (= "original web request" (:prompt @checkpoint)))
            (is (= 1 (:resume-count @checkpoint)))
            (is (= (:started/at-ms row) (:started/at-ms @checkpoint)))
            (is (empty? @edits))
            (testing "crash before a resumed queue item starts still requires the matching checkpoint"
              (web-lane/persist! {id (assoc (web-job id sid :queued) :resumed-from-restart true)} {})
              (seed-journal! home [(assoc row :job-id "job-99")])
              (is (empty? (:resumed (web/recover-lane! {:auto-resume? true}))))
              (is (= :interrupted (:status (web/job-view id))))
              (is (= 1 (count @calls))))
            (testing "a running row with only a legacy envelope cannot fall back to fresh input"
              (web-lane/persist! {id (web-job id sid :running)} {})
              (seed-journal! home [(assoc row :prompt legacy-empty-envelope :owner/pid nil)])
              (is (empty? (:resumed (web/recover-lane! {:auto-resume? true}))))
              (is (= 1 (count @calls)))))
          (finally (web/reset-lane!)))))))
