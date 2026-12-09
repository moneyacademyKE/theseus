(ns bb-agent.vision-chain-test
  "An image turn whose model answers with nothing must not read as success.

  glm-4.6v returns HTTP 200 with blank content intermittently (2026-12-09
  probe). Before the guard, the turn completed silently blank and the vision
  chain never advanced, so the user got an empty reply with no error."
  (:require [clojure.test :as t]
            [bb-agent.provider]))

(def ^:private guard #'bb-agent.provider/assert-vision-content!)

(defn- thrown-vision-empty? [f]
  (try (f) false
       (catch clojure.lang.ExceptionInfo e
         (boolean (:vision/empty-response? (ex-data e))))))

(t/deftest reasoning-only-vision-answer-is-rejected
  (t/is (thrown-vision-empty? #(guard [{:kind :photo :path "/tmp/p.jpg"}]
                                      {:role :assistant :reasoning "thinking..."}))
        "reasoning with no content and no tool calls must throw"))

(t/deftest fully-blank-vision-answer-is-rejected
  (t/is (thrown-vision-empty? #(guard [{:kind :photo :path "/tmp/p.jpg"}]
                                      {:role :assistant}))))

(t/deftest real-content-passes-the-guard
  (t/is (nil? (guard [{:kind :photo :path "/tmp/p.jpg"}]
                     {:role :assistant :content "A Binance screenshot"}))))

(t/deftest tool-call-answer-passes-the-guard
  (t/is (nil? (guard [{:kind :photo :path "/tmp/p.jpg"}]
                     {:role :assistant :tool/requests [{:tool/name :read_file}]}))))

(t/deftest text-turns-are-unaffected
  ;; No images: a blank answer is the stream reader's business, not a vision
  ;; failure. This is what keeps the guard from changing text-turn behaviour.
  (t/is (nil? (guard [] {:role :assistant :reasoning "thinking..."}))))

(t/deftest thrown-error-is-typed-for-the-chain-ledger
  (t/is (= 502 (:status (try (guard [{:kind :photo :path "/tmp/p.jpg"}] {:role :assistant})
                               (catch clojure.lang.ExceptionInfo e (ex-data e)))))))
