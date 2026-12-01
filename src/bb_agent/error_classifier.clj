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
  "First category whose pattern matches wins: auth over rate over
  infra over logic, matching hermes-beam's precedence."
  [[:auth ["401" "403" "invalid api key" "unauthorized"
           "authentication" "forbidden"]]
   [:rate-limit ["429" "402" "rate limit" "quota" "too many requests"]]
   ;; "timed out" beside "timeout": that is the wording the JVM and
   ;; http-client actually emit, and missing it filed real provider
   ;; timeouts as :unknown — unretryable, and invisible to rsi as infra.
   [:infra ["408" "499" "500" "502" "503" "504" "520" "522" "524" "525" "526" "529"
            "timeout" "timed out" "connection refused" "econnrefused"
            "econnreset" "connection reset" "reset by peer" "broken pipe" "eof"
            "socket closed" "unexpected end of file"
            "sslhandshakeexception" "remote host terminated" "goaway"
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
