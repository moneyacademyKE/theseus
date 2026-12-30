(ns bb-agent.telegram-flow-test
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.telegram-delight]
            [bb-agent.telegram-delivery :as delivery]
            [bb-agent.telegram-flow :as flow]
            [bb-agent.telegram-flow-render]
            [bb-agent.telegram-presence :as presence]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(def sent (atom []))

(defn fake-transport!
  "Runs f with the Telegram transport faked: sends return message-id 4242,
   edits are recorded, typing is a no-op. The redefs must wrap f itself —
   a helper that redefs and returns would expire the bindings before the
   code under test runs."
  [f]
  (reset! sent [])
  (with-redefs [delivery/send-message!
                (fn [_cfg _chat text _opts]
                  (swap! sent conj [:send text])
                  {:message-id 4242})
                delivery/edit-message-text!
                (fn [_cfg _chat mid text _opts]
                  (swap! sent conj [:edit mid text])
                  {:ok true})
                presence/typing! (fn [& _] nil)]
    (f)))

(deftest with-flow-streams-and-settles
  (fake-transport!
   (fn []
     (let [reply (flow/with-flow! {:token "t"} 1 22
                   (fn [emit]
                     (emit {:status :tool/call :tool "file-write" :args {:path "src/x.clj"}})
                     (emit {:status :tool/call :tool "shell" :args {:cmd "bb test"}})
                     (emit {:status :tool/done :tool "file-write" :args {:ok? true}})
                     (emit {:status :tool/done :tool "shell" :args {:ok? true}})
                     "launched"))]
       (is (= "launched" reply) "the thunk's reply passes through")
       (is (= :send (ffirst @sent)) "first entry SENDS the flow message")
       (is (= 4242 (-> @sent (nth 1) second)) "later entries EDIT the same message")
       (is (str/includes? (-> @sent last last) "✅ Finished") "settle stamps the verdict")))))

(deftest with-flow-settles-failed
  (fake-transport!
   (fn []
     (let [reply (try
                   (flow/with-flow! {:token "t"} 1 22
                     (fn [emit]
                       (emit {:status :tool/call :tool "shell" :args {:cmd "boom"}})
                       (emit {:status :tool/call :tool "shell" :args {:cmd "boom 2"}})
                       (throw (ex-info "kaboom" {}))))
                   (catch Exception _ :threw))]
       (is (= :threw reply) "the error still propagates to the caller")
       (is (str/includes? (-> @sent last last) "❌ Failed") "failure settles the footer")))))

(deftest flow-card-leaves-an-orb-witness-in-the-log
  "The orb's render path is pure data by contract, so before this seam a quiet
   turn and a card that never rendered were the same silence: `grep orb` on the
   poll log returned nothing either way. Run a real turn through the faked
   transport and require the line to exist -- then require it ONCE, because the
   card is edited on every tool call and a line per edit is a flood, not a trace."
  (fake-transport!
   (fn []
     (let [out (with-out-str
                 (flow/with-flow! {:token "t"} 1 22
                   (fn [emit]
                     (emit {:status :tool/call :tool "read_file" :args {:path "src/x.clj"}})
                     (emit {:status :tool/done :tool "read_file" :args {:ok? true}})
                     (emit {:status :tool/call :tool "read_file" :args {:path "src/y.clj"}})
                     (emit {:status :tool/done :tool "read_file" :args {:ok? true}})
                     "read")))
           lines (filter #(str/starts-with? % "flow-orb:") (str/split-lines out))]
       (is (seq lines) (str "a rendered card logged its orb: " (pr-str out)))
       (is (= 1 (count lines)) (str "four edits, one state, one line: " (pr-str lines)))
       (is (re-find #"from=none to=searching frame=1" (first lines)) (pr-str lines))))))

(deftest orb-log-trips-when-a-tool-fails
  "`:tripped` is structural, not tool-derived: the newest entry failed. The card
   wears it and the log must say so, which is the difference between 'the turn
   went badly' and 'the turn went quiet' in a log nobody was watching."
  (fake-transport!
   (fn []
     (let [out (with-out-str
                 (flow/with-flow! {:token "t"} 1 22
                   (fn [emit]
                     (emit {:status :tool/call :tool "shell" :args {:cmd "false"}})
                     (emit {:status :tool/done :tool "shell" :args {:ok? false}})
                     "boom")))
           lines (filter #(str/starts-with? % "flow-orb:") (str/split-lines out))]
       (is (some #(str/includes? % "to=tripped") lines) (pr-str lines))))))

(deftest render-flow-stays-under-telegram-limit
  (let [entries (vec (for [i (range 300)]
                       {:name (str "tool-" i) :context (str "/some/path/" i ".clj") :status :ok}))
        running (flow/render-flow {:entries entries :started-ms (System/currentTimeMillis)})
        settled (flow/render-flow {:entries entries :started-ms (System/currentTimeMillis)
                                   :settled {:ok? true}})]
    (is (<= (count running) 4096) "a 300-entry live render fits Telegram's limit")
    (is (<= (count settled) 4096) "a 300-entry settled render fits Telegram's limit")
    (is (str/includes? running "earlier calls") "the dropped middle is accounted for")
    (is (str/includes? running "tool-299") "the newest entry survives truncation")
    (is (str/includes? running "tool-0") "the origin entry survives truncation")
    (is (str/includes? settled "✅ Finished (300 tool calls") "the settled footer survives truncation")
    (is (str/includes? settled "300 tool calls") "the footer reports the TRUE count, not the visible one")))

(deftest render-flow-compresses-before-truncating
  (let [entries (vec (concat (repeat 80 {:name "file-read" :context "/src/a.clj" :status :ok})
                             (repeat 40 {:name "shell" :context "bb test" :status :ok})
                             [{:name "file-write" :context "/src/x.clj" :status :failed}]
                             (repeat 80 {:name "file-edit" :context "/src/b.clj" :status :ok})))
        html (flow/render-flow {:entries entries :started-ms (System/currentTimeMillis)})]
    (is (<= (count html) 4096) "201 entries compress under the limit")
    (is (not (str/includes? html "earlier calls")) "compression fit — nothing is dropped")
    (is (str/includes? html "file-read ×80") "the run collapses with its true count")
    (is (str/includes? html "shell ×40"))
    (is (str/includes? html "file-edit ×80"))
    (is (str/includes? html "<b>❌ file-write</b> <code>/src/x.clj</code>")
        "a failure inside the runs keeps its own line and context")
    (is (< (.indexOf html "file-read ×80")
           (.indexOf html "shell ×40")
           (.indexOf html "file-write")
           (.indexOf html "file-edit ×80"))
        "the run sequence is preserved in order")
    (is (str/includes? html "201 tool calls") "the footer counts calls, not lines")))

(deftest render-flow-keeps-detail-when-it-fits
  (let [entries [{:name "file-read" :context "/a.clj" :status :ok}
                 {:name "file-read" :context "/b.clj" :status :ok}]
        html (flow/render-flow {:entries entries :started-ms (System/currentTimeMillis)})]
    (is (str/includes? html "/a.clj") "short turns keep every context")
    (is (str/includes? html "/b.clj"))
    (is (not (str/includes? html "×2")) "no compression without pressure")))

(deftest flow-emit-records-self-heal
  (fake-transport!
   (fn []
     (let [f (flow/make-flow)
           emit (flow/flow-emit f {:bot-token "t"} 123 nil)]
       (emit {:status :turn/self-heal
              :attempt 1
              :max-attempts 3
              :backoff-ms 2000
              :reason "stream-cutoff"})
       (is (= 1 (count @sent)))
       (let [[kind html] (first @sent)]
         (is (= :send kind))
         (is (str/includes? html "self-heal"))
         (is (str/includes? html "stream-cutoff")))))))

(deftest async-flow-never-blocks-turn-on-slow-telegram
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-tg-flow-"}))
        calls (atom 0)]
    (try
      (with-redefs [config/home (constantly tmp)
                    delivery/send-message!
                    (fn [_ _ _ _] (Thread/sleep 200) (swap! calls inc) {:message-id 99})
                    delivery/edit-message-text!
                    (fn [_ _ _ _ _] (Thread/sleep 200) (swap! calls inc) {:ok true})
                    presence/typing! (fn [& _] nil)]
        (let [cfg {:token "t" :outbox-root (str tmp "/outbox")}
              f (flow/make-flow {:async? true})
              emit (flow/flow-emit f cfg 123 nil)
              t0 (System/currentTimeMillis)]
          (dotimes [i 10]
            (emit {:status :tool/call :tool "read_file" :args {:path (str "f" i ".clj")}}))
          (let [elapsed (- (System/currentTimeMillis) t0)]
            (is (< elapsed 100) (str "async flow-emit must not block turn thread, took " elapsed "ms")))
          ;; Settle and wait briefly inside with-redefs so the background worker never
          ;; falls through to unstubbed delivery/outbox on live ~/.theseus/state/outbox.
          (flow/settle! f cfg 123 true)
          (Thread/sleep 250)))
      (finally
        (fs/delete-tree (fs/path tmp))))))

(deftest flow-backoff-skips-hammering-unreachable-telegram
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-tg-backoff-"}))
        attempts (atom 0)]
    (try
      (with-redefs [config/home (constantly tmp)
                    delivery/send-message!
                    (fn [_ _ _ _]
                      (swap! attempts inc)
                      (throw (ex-info "request timed out" {})))
                    presence/typing! (fn [& _] nil)]
        (let [cfg {:token "t" :outbox-root (str tmp "/outbox")}
              f (flow/make-flow)
              emit (flow/flow-emit f cfg 123 nil)]
          (dotimes [i 5]
            (emit {:status :tool/call :tool "shell" :args {:cmd (str "c" i)}}))
          (is (= 1 @attempts) "must back off after failure instead of hammering dead Telegram")))
      (finally
        (fs/delete-tree (fs/path tmp))))))

(deftest render-flow-snaps-live-mid-word-frontier-and-labels-synthetic-events
  (let [entries [{:name "shell" :context "git status" :status :ok}
                 {:name "escalate" :context "auto-escalated (pressure)" :status :ok :synthetic? true}]
        html (flow/render-flow {:entries entries
                                :started-ms (System/currentTimeMillis)
                                :stream-preview "I found the m"
                                :stream-round-break? false})]
    (is (str/includes? html "Calling in the heavier brain") "escalate uses whimsical beat instead of Working on escalate")
    (is (str/includes? html "1 tool call") "synthetic events do not pad the real tool-call counter")
    (is (str/includes? html "I found the…") "live streaming frontier snaps back to last completed word")
    (is (not (str/includes? html "I found the m")) "partial trailing word is never flashed"))
  (let [done-html (flow/render-flow {:entries []
                                     :started-ms (System/currentTimeMillis)
                                     :stream-preview "I found the bug."
                                     :stream-round-break? false})]
    (is (str/includes? done-html "I found the bug.") "sentence punctuation renders verbatim")))

(deftest render-flow-dedups-exact-consecutive-entries-and-keeps-distinct-contexts
  (let [entries [{:name "read_file" :context "src/a.clj" :status :ok}
                 {:name "read_file" :context "src/a.clj" :status :ok}
                 {:name "read_file" :context "src/a.clj" :status :ok}
                 {:name "read_file" :context "src/b.clj" :status :ok}
                 {:name "shell" :context "bb test" :status :failed}
                 {:name "shell" :context "bb test" :status :failed}]
        html (flow/render-flow {:entries entries :started-ms (System/currentTimeMillis)})]
    (is (str/includes? html "<b>✅ read_file ×3</b> <code>src/a.clj</code>")
        "exact consecutive :ok duplicates collapse with count and preserved context")
    (is (str/includes? html "<b>✅ read_file</b> <code>src/b.clj</code>")
        "distinct context stays separate")
    (is (= 2 (count (re-seq #"❌ shell" html)))
        "failed entries are never collapsed")
    (is (str/includes? html "6 tool calls") "footer preserves true total call count")))

(deftest tool-context-extracts-modern-tool-hints-and-redacts-secrets
  (is (= "src/bb_agent/core.clj"
         (flow/tool-context "read_file" {:path "src/bb_agent/core.clj" :start_line 1})))
  (is (= "foo-bar"
         (flow/tool-context "search" {:query "foo-bar" :path "src/"})))
  (is (= "test bb-agent.core-test"
         (flow/tool-context "repl_eval" {:action "test" :ns "bb-agent.core-test"})))
  (is (= "update Ship v2"
         (flow/tool-context "plan" {:action "update" :title "Ship v2"})))
  (is (= "https://example.com"
         (flow/tool-context "browser_read" {:url "https://example.com"}))))

(deftest outbound-html-dedup-skips-identical-flow-and-plan-edits
  (fake-transport!
   (fn []
     (let [f (flow/make-flow)
           emit (flow/flow-emit f {:token "t"} 123 nil)
           p {:id "p1" :title "Demo" :steps [{:id :s1 :title "One" :status :in-progress}]}]
       (emit {:status :plan/update :plan p})
       (emit {:status :plan/update :plan p})
       (is (= 1 (count @sent)) "identical plan card HTML is never re-sent")
       (emit {:status :tool/call :tool "read_file" :args {:path "a.clj"}})
       (let [before-dup (count @sent)]
         ;; Repeating exact same delta that snaps to identical HTML must not trigger a new edit
         (emit {:status :text/delta :delta "I found the m"})
         (swap! f assoc :last-stream-edit-ms 0)
         (emit {:status :text/delta :delta "o"})
         (is (<= (- (count @sent) before-dup) 1)
             "identical snapped HTML skips redundant editMessageText"))))))

(deftest classify-telegram-error-handles-not-modified-and-429-retry-after
  (is (= {:kind :not-modified :backoff-ms 0}
         (flow/classify-telegram-error
          (ex-info "400 Bad Request: message is not modified" {:status 400}) 1)))
  (is (= {:kind :rate-limited :backoff-ms 12000}
         (flow/classify-telegram-error
          (ex-info "429 Too Many Requests: retry after 12" {:status 429 :retry-after 12}) 1)))
  (is (= {:kind :transient :backoff-ms 10000}
         (flow/classify-telegram-error
          (ex-info "connection reset" {}) 2))))

(deftest round-break-dedups-identical-retry-echo-paragraph
  (fake-transport!
   (fn []
     (let [f (flow/make-flow)
           emit (flow/flow-emit f {:token "t"} 123 nil)]
       (emit {:status :text/delta :delta "Checking the router state."})
       (emit {:status :turn/self-heal :attempt 1 :reason "stream-cutoff"})
       (emit {:status :text/delta :delta "Checking the router state."})
       (is (= "Checking the router state." (:stream-preview @f))
           "identical consecutive paragraph across round break is not duplicated")))))

(deftest plan-card-reuses-message-id-across-turns
  (flow/clear-plan-card-cache!)
  (let [ops (atom [])]
    (with-redefs [bb-agent.telegram-delivery/send-message!
                  (fn [_cfg _chat text _opts]
                    (swap! ops conj [:send text])
                    {:message-id 777})
                  bb-agent.telegram-delivery/edit-message-text!
                  (fn [_cfg _chat mid text _opts]
                    (swap! ops conj [:edit mid text])
                    {:message-id mid})
                  bb-agent.telegram-presence/typing! (fn [& _] nil)]
      (let [p1 {:title "Ship TikTok watch" :status :active
                :steps [{:index 1 :title "Check" :status :in-progress}]}
            p2 {:title "Ship TikTok watch" :status :active
                :steps [{:index 1 :title "Check" :status :done}]}
            f1 (flow/make-flow)
            f2 (flow/make-flow)]
        ((flow/flow-emit f1 {:token "t"} 999 42) {:status :plan/update :plan p1})
        ((flow/flow-emit f2 {:token "t"} 999 42) {:status :plan/update :plan p2})
        (is (= [:send :edit] (mapv first @ops))
            "second turn edits existing Plan Card in place instead of posting a duplicate")
        (is (= 777 (second (second @ops))))))))

(deftest async-settle-never-reverts-to-working
  (let [edits (atom [])]
    (with-redefs [bb-agent.telegram-delivery/send-message!
                  (fn [_cfg _chat text _opts]
                    (swap! edits conj text)
                    {:message-id 555})
                  bb-agent.telegram-delivery/edit-message-text!
                  (fn [_cfg _chat _mid text _opts]
                    (Thread/sleep 20)
                    (swap! edits conj text)
                    {:message-id 555})
                  bb-agent.telegram-presence/typing! (fn [& _] nil)]
      (let [f (flow/make-flow {:async? true})
            emit (flow/flow-emit f {:token "t"} 123 nil)]
        (emit {:status :tool/call :tool "read_file" :args {:path "a.clj"}})
        (emit {:status :tool/done :tool "read_file" :args {:ok? true}})
        (emit {:status :tool/call :tool "shell" :args {:cmd "bb test"}})
        (emit {:status :tool/done :tool "shell" :args {:ok? false}})
        (flow/settle! f {:token "t"} 123 false)
        (loop [i 0]
          (when (and (< i 40) (:worker-running? @f))
            (Thread/sleep 50)
            (recur (inc i))))
        (is (str/includes? (last @edits) "❌ Failed")
            "final async Flow Card edit is settled ❌ Failed and never overwritten by Working")))))

(deftest telegram-http-client-resets-and-plan-card-shares-backoff
  (let [c1 (bb-agent.telegram-delivery/telegram-http-client)
        _ (bb-agent.telegram-delivery/reset-telegram-http-client!)
        c2 (bb-agent.telegram-delivery/telegram-http-client)]
    (is (some? c1))
    (is (some? c2))
    (is (not (identical? c1 c2))
        "reset-telegram-http-client! forces a fresh HTTP/1.1 client instance"))
  (flow/clear-plan-card-cache!)
  (let [attempts (atom 0)]
    (with-redefs [bb-agent.telegram-delivery/send-message!
                  (fn [& _]
                    (swap! attempts inc)
                    (throw (ex-info "request timed out" {})))
                  bb-agent.telegram-presence/typing! (fn [& _] nil)]
      (let [f (flow/make-flow)
            emit (flow/flow-emit f {:token "t"} 888 nil)
            p {:title "Backoff Plan" :status :active
               :steps [{:index 1 :title "One" :status :in-progress}]}]
        (emit {:status :plan/update :plan p})
        (emit {:status :plan/update :plan (assoc-in p [:steps 0 :status] :done)})
        (is (= 1 @attempts)
            "second plan card update respects shared backoff-until instead of hammering timed-out API")
        (is (> (:backoff-until @f) (System/currentTimeMillis)))))))

(deftest flowcard-v256-thirteen-whimsy-and-resilience-improvements
  ;; 1–2: modern tool-context hints for run_workflow, repo_map, beads_task, session_search
  (is (= "verify-changed! → lint-changed"
         (flow/tool-context "run_workflow" {:code "(let [a (verify-changed!)] (lint-changed))"})))
  (is (= "impact bb-agent.core/run-turn!"
         (flow/tool-context "repo_map" {:graph_op "impact" :query "bb-agent.core/run-turn!"})))
  (is (= "claim bd-1234"
         (flow/tool-context "beads_task" {:action "claim" :id "bd-1234"})))
  (is (= "instagram watch"
         (flow/tool-context "session_search" {:query "instagram watch"})))
  ;; 3–4: per-tool duration (>= 1s) & live running elapsed (>= 5s)
  (let [now (System/currentTimeMillis)
        html (flow/render-flow {:entries [{:name "shell" :context "bb test" :status :ok :duration-ms 3400}
                                          {:name "run_workflow" :context "verify-changed!" :status :running
                                           :started-ms (- now 12000)}]
                                :started-ms (- now 15000)})]
    (is (str/includes? html "(3.4s)") "slow completed calls show elapsed duration")
    (is (str/includes? html "12s…") "long-running active tool shows live elapsed badge"))
  ;; 5–6: rotating whimsy beats & CodeGraph/Workflow beats
  (let [b1 (bb-agent.telegram-delight/narrative-beat {:entries [{:name "read_file" :status :ok}]})
        b2 (bb-agent.telegram-delight/narrative-beat {:entries [{:name "read_file" :status :ok}
                                                                {:name "read_file" :status :ok}]})
        bg (bb-agent.telegram-delight/narrative-beat {:entries [{:name "repo_map" :status :running}]})]
    (is (not= b1 b2) "rotating whimsy pool varies beats across consecutive reads")
    (is (re-find #"wiring|blast radius|breadcrumbs" bg) "CodeGraph has dedicated whimsical beat"))
  ;; 7–8: effort/mode pill + rich settled footer (hiccups + inner ops + whimsical sign-off)
  (let [live (flow/render-flow {:entries [{:name "read_file" :context "a.clj" :status :ok}
                                          {:name "edit_file" :context "a.clj" :status :running}]
                                :effort "high"
                                :tools-mode :codemode
                                :started-ms (System/currentTimeMillis)})
        done (flow/render-flow {:entries [{:name "shell" :context "bb test" :status :failed}
                                          {:name "edit_file" :context "a.clj" :status :ok}
                                          {:name "run_workflow" :context "verify-changed!" :status :ok}]
                                :workflow-inner-ops 9
                                :settled {:ok? true}
                                :started-ms (System/currentTimeMillis)})]
    (is (str/includes? live "⚡ high"))
    (is (str/includes? live "🧩 codemode"))
    (is (str/includes? done "1 hiccup"))
    (is (str/includes? done "9 inner ops"))
    (is (str/includes? done "Patched the bumps and landed green.")))
  ;; 9: mid-stream HTML tag balancer
  (is (= "<b>bold <code>code</code></b>"
         (bb-agent.telegram-flow-render/balance-html-tags "<b>bold <code>code")))
  ;; 10: failure spotlight preserved under heavy truncation
  (let [entries (vec (concat (for [i (range 40)] {:name (str "t-" i) :context (str "p/" i) :status :ok})
                             [{:name "shell" :context "critical-fail-cmd" :status :failed}]
                             (for [i (range 40 300)] {:name (str "t-" i) :context (str "p/" i) :status :ok})))
        html (flow/render-flow {:entries entries :started-ms (System/currentTimeMillis)})]
    (is (<= (count html) 4096))
    (is (str/includes? html "critical-fail-cmd") "dropped failure is spotlighted above fold"))
  ;; 11: adaptive edit pacing
  (is (= 400 (flow/async-edit-interval-ms 5)))
  (is (= 800 (flow/async-edit-interval-ms 20)))
  (is (= 1500 (flow/async-edit-interval-ms 45)))
  ;; 12–13: deleted Flow Card self-recovery & progress-guard events
  (let [ops (atom [])]
    (with-redefs [bb-agent.telegram-delivery/send-message!
                  (fn [_ _ text _]
                    (swap! ops conj [:send text])
                    {:message-id (if (= 1 (count @ops)) 101 202)})
                  bb-agent.telegram-delivery/edit-message-text!
                  (fn [_ _ mid text _]
                    (swap! ops conj [:edit mid text])
                    (if (= mid 101)
                      (throw (ex-info "Bad Request: message to edit not found" {}))
                      {:ok true}))
                  bb-agent.telegram-presence/typing! (fn [& _] nil)]
      (let [f (flow/make-flow)
            emit (flow/flow-emit f {:token "t"} 1 2)]
        (emit {:status :tool/call :tool "read_file" :args {:path "a.clj"}})
        (emit {:status :progress/nudge :reason "10m finish-up nudge"})
        (is (= 202 (:msg-id @f)) "deleted Flow Card recovers by re-sending cleanly")
        (is (str/includes? (last (last @ops)) "Checking the compass")))))
  ;; v2.63.0: classify-telegram-error reads :failure/description, :failure/retry-after, :failure/status from deliver-failure ex-data
  (is (= :not-modified
         (:kind (flow/classify-telegram-error
                 (ex-info "Telegram delivery failed: terminal"
                          {:failure/kind :terminal :failure/status 400
                           :failure/description "Bad Request: message is not modified"})
                 1))))
  (is (= :message-gone
         (:kind (flow/classify-telegram-error
                 (ex-info "Telegram delivery failed: terminal"
                          {:failure/kind :terminal :failure/status 400
                           :failure/description "Bad Request: message to edit not found"})
                 1))))
  (is (= {:kind :rate-limited :backoff-ms 12000}
         (flow/classify-telegram-error
          (ex-info "Telegram delivery failed: rate-limited"
                   {:failure/kind :rate-limited :failure/status 429 :failure/retry-after 12})
          1)))
  ;; v2.64.0: mid-turn narration (reasoning/delta thought tail, workflow :description fallback, text/delta priority)
  (let [f (flow/make-flow)
        emit (flow/flow-emit f {:token "t"} 1 2)]
    (with-redefs [bb-agent.telegram-delivery/send-message! (fn [& _] {:message-id 701})
                  bb-agent.telegram-delivery/edit-message-text! (fn [& _] {:ok true})
                  bb-agent.telegram-presence/typing! (fn [& _] nil)]
      (emit {:status :reasoning/delta :delta "Checking the 46 ACX roundups before building the EPUB."})
      (is (str/includes? (flow/render-flow @f) "💭 <i>Checking the 46 ACX roundups")
          "reasoning/delta renders live thought tail when assistant content is silent")
      (emit {:status :tool/call :tool "run_workflow" :args {:description "Verify 46 ACX roundup files" :script "(inspect-repo \".\")"}})
      (swap! f assoc :reasoning-preview "")
      (is (str/includes? (flow/render-flow @f) "💬 <i>Verify 46 ACX roundup files</i>")
          "workflow :description narrates active round when both content and reasoning are blank")
      (emit {:status :text/delta :delta "All 46 roundups verified — building the EPUB now."})
      (let [html (flow/render-flow @f)]
        (is (str/includes? html "💬 All 46 roundups verified"))
        (is (not (str/includes? html "💭")) "real assistant text/delta supersedes reasoning tail"))))
  ;; v2.67.0: edit-message-text! treats 400 message is not modified as a benign no-op
  (let [res (delivery/edit-message-text!
             {:token "t"} 1 99 "same text"
             {:transport (fn [_ _]
                           {:status 400
                            :body "{\"ok\":false,\"error_code\":400,\"description\":\"Bad Request: message is not modified\"}"})})]
    (is (true? (:ok res)))
    (is (true? (:not-modified? res)))))

(deftest flow-card-renders-plan-beads-live-on-update-and-when-settled
  (flow/clear-plan-card-cache!)
  (let [edits (atom [])
        p1 {:id "p1" :title "Ship fix"
            :steps [{:id :s1 :title "Inspect" :status :done}
                    {:id :s2 :title "Fix" :status :in-progress}
                    {:id :s3 :title "Verify" :status :pending}]}
        p2 (assoc-in p1 [:steps 1 :status] :done)]
    (with-redefs [bb-agent.telegram-delivery/send-message!
                  (fn [_cfg _chat text _opts]
                    (swap! edits conj [:send text])
                    {:message-id (if (str/includes? text "📋") 801 802)})
                  bb-agent.telegram-delivery/edit-message-text!
                  (fn [_cfg _chat mid text _opts]
                    (swap! edits conj [:edit mid text])
                    {:ok true})
                  bb-agent.telegram-presence/typing! (fn [& _] nil)]
      (let [f (flow/make-flow)
            emit (flow/flow-emit f {:token "t"} 1 2)]
        ;; Tool 1 + active plan shows plan beads immediately even when n=1
        (emit {:status :plan/update :plan p1})
        (emit {:status :tool/call :tool "read_file" :args {:path "src/a.clj"}})
        (is (str/includes? (flow/render-flow @f) "1/3")
            "active Flow Card with n=1 renders plan beads in beat header")
        ;; :plan/update while Flow Card is live refreshes the Flow Card in-place
        (emit {:status :plan/update :plan p2})
        (is (some (fn [[op mid txt]] (and (= :edit op) (= 802 mid) (str/includes? txt "2/3")))
                  @edits)
            ":plan/update refreshes live Flow Card message with updated plan beads")
        ;; Settled multi-tool Flow Card preserves plan beads in footer
        (emit {:status :tool/call :tool "shell" :args {:cmd "bb test"}})
        (flow/settle! f {:token "t"} 1 true)
        (let [settled-html (flow/render-flow @f)]
          (is (str/includes? settled-html "✅ Finished"))
          (is (str/includes? settled-html "2/3")
              "settled Flow Card preserves plan beads in footer"))))))
