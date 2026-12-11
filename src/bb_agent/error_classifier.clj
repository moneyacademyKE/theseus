(ns bb-agent.error-classifier
  "Classify raw provider/network error strings into a failure kind.

  Ported from hermes-beam's error_classifier.gleam: pattern tables and
  precedence preserved, Gleam display sugar dropped. Retry semantics,
  per lm-eval-harness per-error-type lore:

    :auth        never retry — the key will not fix itself
    :rate-limit  back off, then advance
    :infra       retry, then advance
    :logic       do not retry — our bug (bad request or model id)
    :unknown     caller's judgement call"
  (:require [clojure.string :as str]))

(def ^:private patterns
  "First category whose pattern matches wins: auth over billing over rate over
  infra over logic. Terminal billing/quota exhaustion fails fast (non-retryable)
  so fallback chains advance immediately instead of burning backoff sleeps."
  [[:auth ["401" "403" "invalid api key" "unauthorized"
           "authentication" "forbidden"]]
   [:billing ["402" "insufficient_quota" "insufficient quota" "billing_hard_limit"
              "spend_limit_exceeded" "spend limit" "credit balance is too low"
              "out of credits" "payment required"]]
   ;; "quota exceeded" is a TRANSIENT quota, not a terminal one: Google-style
   ;; providers say it when a per-minute quota is hit and it clears on backoff.
   ;; ADR 0069 (ef774f7) moved the bare "quota" pattern into :billing and left
   ;; this wording matching nothing, so it classified :unknown — not retryable,
   ;; so a burst of 429s advanced the fallback chain instead of waiting. The
   ;; terminal spellings ("insufficient_quota", "insufficient quota") stay in
   ;; :billing above, which is checked first, so the split is unambiguous.
   [:rate-limit ["429" "rate limit" "too many requests" "quota exceeded"]]
   ;; "timed out" beside "timeout": that is the wording the JVM and
   ;; http-client actually emit, and missing it filed real provider
   ;; timeouts as :unknown — unretryable, and invisible to rsi as infra.
   [:infra ["408" "499" "500" "502" "503" "504" "520" "522" "524" "525" "526" "529"
            "timeout" "timed out" "connection refused" "econnrefused"
            "econnreset" "connection reset" "reset by peer" "broken pipe" "eof"
            "socket closed" "unexpected end of file"
            "sslhandshakeexception" "remote host terminated" "goaway"
            "rst_stream" "protocol error" "stream reset" "channel closed"
            "stream failed" "stream interrupted" "stream idle"
            "cut off during tool_calls"
            "did not include assistant content" "did not include content"
            "overloaded" "provider returned error" "model is unavailable"]]
   [:logic ["400" "invalid model" "not a valid model" "not found"]]])

(def ^:private context-overflow-patterns
  ["context_length_exceeded" "maximum context length" "prompt is too long"
   "too many tokens" "context window" "input is too long" "tokens exceed"])

(defn context-overflow?
  "True when a provider error indicates the prompt exceeded the model's
  context window — recoverable by pruning old tool results and retrying."
  [raw]
  (let [lower (str/lower-case (str (or raw "")))]
    (boolean (some #(str/includes? lower %) context-overflow-patterns))))

(defn classify
  "Classify a raw error string into {:kind k :reason raw}."
  [raw]
  (let [lower (str/lower-case (str raw))]
    (or (some (fn [[kind pats]]
                (when (some #(str/includes? lower %) pats)
                  {:kind kind :reason raw}))
              patterns)
        {:kind :unknown :reason raw})))

(defn retryable?
  "True for kinds the standard policy retries (after backoff for
  rate limits). Auth and logic errors are never retried."
  [{:keys [kind]}]
  (contains? #{:rate-limit :infra} kind))
