(ns bb-agent.v196-systemic-blindspots-sweep-test
  "Red/green TDD suite for v1.96.0 (ADR 0112) — permanently closing 4 systemic
   blindspot classes:
   1. delivery/send-or-enqueue! durably queues transient failures & rethrows terminal 4xx.
   2. Web Deck /api/context-budget reports real tool-schema & model-window telemetry
      (never fake placeholder strings).
   3. session/append-turn! caps oversized :tool/requests arg strings at persistence.
   4. doctor/run-checks accepts all consumed config keys (:aci/threshold, :aci/max-chars,
      :miniapp, etc.) without false-positive BOOT DEGRADED alarms."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.doctor :as doctor]
            [bb-agent.outbox :as outbox]
            [bb-agent.session :as session]
            [bb-agent.telegram-delivery :as delivery]
            [bb-agent.web-http :as web-http]
            [bb-agent.web-routes :as web-routes]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest delivery-send-or-enqueue-queues-transient-and-rethrows-terminal
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-v196-soe-"}))
        tcfg {:bot-token "test-tok" :outbox-root tmp}]
    (try
      (testing "transient timeout enqueues into durable outbox and returns :queued? true"
        (with-redefs [delivery/send-message! (fn [& _]
                                               (throw (ex-info "request timed out" {:timeout true})))]
          (let [res (delivery/send-or-enqueue! tcfg -1004253270604 "important notice"
                                               {:thread-id 161 :reply-to-message-id 99})
                pend (outbox/pending tcfg)]
            (is (true? (:queued? res)))
            (is (= 1 (count pend)))
            (is (= "sendMessage" (get-in (first pend) [:record :method])))
            (is (= 161 (get-in (first pend) [:record :params :message_thread_id]))))))
      (testing "terminal Telegram 4xx error is NOT enqueued into outbox"
        (with-redefs [delivery/send-message! (fn [& _]
                                               (throw (ex-info "Telegram delivery failed: terminal"
                                                               {:telegram/delivery? true
                                                                :failure/kind :terminal})))]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"terminal"
                                (delivery/send-or-enqueue! tcfg -1004253270604 "gone" {})))
          (is (= 1 (count (outbox/pending tcfg))))))
      (finally
        (fs/delete-tree tmp)))))

(deftest web-context-budget-reports-real-tool-schemas-and-model-window
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-v196-webcb-"}))]
    (try
      (spit (str (fs/path tmp "config.edn"))
            (pr-str {:provider :fake :model "infered/auto" :cwd tmp}))
      (with-redefs [config/home (constantly tmp)
                    web-http/authorized? (constantly true)]
        (session/append-turn! "s-web" {:user/input (apply str (repeat 80 "session history "))
                                       :assistant/final "ok"})
        (let [resp (web-routes/handle-context-budget {:query-string "session=s-web" :headers {}})
              body (json/parse-string (:body resp) true)
              acct (:account body)]
          (is (= 200 (:status resp)))
          (is (= 128000 (:window-tokens acct)) "must reflect real model window (infered/auto = 128000)")
          (is (> (get-in acct [:slots :tools :tokens]) 200)
              (str "must count real tool definitions, not placeholder string (got "
                   (get-in acct [:slots :tools]) ")"))
          (is (> (get-in acct [:slots :history :tokens]) 50)
              "must include live session history when ?session= is provided")))
      (finally
        (fs/delete-tree tmp)))))

(deftest session-append-turn-caps-oversized-tool-request-args
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-v196-sess-"}))
        huge-body (apply str (repeat 2000 "0123456789"))]
    (try
      (with-redefs [config/home (constantly tmp)]
        (session/append-turn! "s-v196"
                              {:user/input "write file"
                               :assistant/final "done"
                               :tool/requests [{:tool/name "write_file"
                                                :tool/args {:path "a.txt" :content huge-body}}]
                               :tool/results []})
        (let [loaded (first (session/load-turns "s-v196"))
              persisted-content (get-in loaded [:tool/requests 0 :tool/args :content])]
          (is (< (count persisted-content) 4500)
              (str "oversized :tool/requests arg must be capped (got " (count persisted-content) ")"))
          (is (str/includes? persisted-content "truncated"))))
      (finally
        (fs/delete-tree tmp)))))

(deftest doctor-config-keys-accepts-all-consumed-keys-and-formats-qualified-unknowns
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-v196-doc-"}))]
    (try
      (with-redefs [config/home (constantly tmp)]
        (spit (str (fs/path tmp "config.edn"))
              (pr-str {:provider :fake
                       :model "infered/auto"
                       :aci/threshold 4000
                       :aci/max-chars 3200
                       :miniapp {:deck-url "https://example.test"}
                       :context/window-tokens 128000
                       :graceful-max-rounds? true}))
        (let [checks (doctor/run-checks)
              ck (first (filter #(= :config-keys (:check %)) checks))]
          (is (= :ok (:status ck))
              (str "consumed keys must not trigger BOOT DEGRADED: " (:message ck))))
        (spit (str (fs/path tmp "config.edn"))
              (pr-str {:provider :fake :bogus/key 1}))
        (let [checks (doctor/run-checks)
              ck (first (filter #(= :config-keys (:check %)) checks))]
          (is (= :error (:status ck)))
          (is (str/includes? (:message ck) "bogus/key")
              "unknown namespaced keys should display qualified ns/name")))
      (finally
        (fs/delete-tree tmp)))))
