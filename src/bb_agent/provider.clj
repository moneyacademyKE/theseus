(ns bb-agent.provider
  (:require [bb-agent.recovered-failure :as recovered]
            [babashka.http-client :as http]
            [bb-agent.compression :as compression]
            [bb-agent.redact :as redact]
            [cheshire.core :as json]
            [clojure.string :as str]
            [bb-agent.tools :as tools]
            [bb-agent.vision :as vision]))

(def default-timeout-ms
  "Default HTTP wait per model request (primary or fallback): 120s."
  120000)

(defn- effective-timeout-ms [config]
  (or (:timeout-ms config) default-timeout-ms))

(defmulti complete (fn [provider _request] provider))

;; Test double. Implementation lives in bb-agent.provider-fake, loaded on
;; first use — test support never ships in the hot require graph.
(defmethod complete :fake [_ request]
  (require 'bb-agent.provider-fake)
  ((resolve 'bb-agent.provider-fake/complete-fake) request))

(defonce ^:private connect-clients (atom {}))

(defn connect-client
  "Return a memoized babashka.http-client instance configured with a real
   TCP `:connect-timeout` of `ms` milliseconds (bounded cache, ADR 0119)."
  [ms]
  (let [k (max 100 (long (or ms 15000)))]
    (or (get @connect-clients k)
        (let [c (http/client {:connect-timeout k})]
          (swap! connect-clients (fn [m] (assoc (if (>= (count m) 16) {} m) k c)))
          c))))

(defn- openai-url [{:keys [base-url]}]
  (str (str/replace (or base-url "") #"/+$" "") "/chat/completions"))

(defn- require-config [config key]
  (let [value (get config key)]
    (when (str/blank? value)
      (throw (ex-info (str "Missing provider config: " (name key))
                      {:config/key key})))
    value))

(defn- parse-json-args [args]
  (if (str/blank? (or args ""))
    {}
    (try
      (let [parsed (json/parse-string args keyword)]
        (if (map? parsed) parsed {:_parse_error "Tool arguments JSON must be an object"}))
      (catch Exception e
        {:_parse_error (or (ex-message e) "Malformed tool arguments JSON")}))))

(defn- safe-parse-json
  "Best-effort JSON parse; returns nil on empty or non-JSON payloads (such
   as HTML 502/503 proxy error pages) so status checks fire cleanly."
  [s]
  (when-not (str/blank? (or s ""))
    (try (json/parse-string s keyword)
         (catch Exception e (recovered/report! :bb-agent.provider/safe-parse-json e)))))

(defn openai-tool-request
  "Translate one wire tool_call into an internal request. A call whose
   arguments do not parse has almost always been cut mid-stream by the
   provider output ceiling, so the bytes that actually arrived are stamped on
   the request -- the retry hint needs a measurement, not a guess."
  [tool-call]
  (let [function (:function tool-call)
        raw-args (:arguments function)
        parsed (parse-json-args raw-args)
        non-map? (and (some? parsed) (not (map? parsed)))
        malformed? (or non-map? (boolean (:_parse_error parsed)))
        args (if non-map?
               {:_parse_error "Tool arguments must be a JSON object"}
               (or parsed {}))]
    (cond-> {:tool/name (:name function)
             :tool/args args}
      ;; An oversized call is cut mid-stream by the provider output ceiling,
      ;; so the caller can no longer see what it asked for. Stamp the size that
      ;; actually arrived: the retry needs a number, not a guess.
      malformed? (assoc :tool/args-malformed? true
                        :tool/args-bytes (count (str raw-args))))))

(defn- openai-usage [body]
  (when-let [usage (:usage body)]
    (let [reasoning (or (get-in usage [:completion_tokens_details :reasoning_tokens])
                        (:reasoning_tokens usage))]
      (cond-> {:tokens/input (or (:prompt_tokens usage) (:input_tokens usage) 0)
               :tokens/output (or (:completion_tokens usage) (:output_tokens usage) 0)
               :tokens/cache-read (or (:cached_tokens usage)
                                      (get-in usage [:prompt_tokens_details :cached_tokens])
                                      0)}
        (number? reasoning) (assoc :tokens/reasoning reasoning)))))

(defn openai-wire-messages
  "Translate internal message maps into OpenAI chat-completions wire format.
   Plain messages pass through; an assistant tool round becomes tool_calls
   with synthetic positional ids (call-0, call-1, ...) and its paired
   tool-result message splits into one role=tool message per id, keeping
   tool_call_id linked by position. Missing or dangling tool_call_ids are
   padded with stubs so the wire payload never triggers HTTP 400."
  [messages]
  (letfn [(wire-tool-calls [m ids]
            (cond-> {"role" "assistant"
                     "tool_calls"
                     (mapv (fn [req id]
                             {"id" id
                              "type" "function"
                              "function" {"name" (name (:tool/name req))
                                          "arguments" (json/generate-string (:tool/args req))}})
                           (:tool/requests m) ids)}
              (:content m) (assoc "content" (:content m))))
          (stub-tools [ids msg]
            (mapv (fn [id] {"role" "tool" "tool_call_id" id "content" msg}) ids))]
    (loop [in (seq messages) out [] pending-ids [] next-id 0]
      (if-let [m (first in)]
        (cond
          (:tool/requests m)
          (let [out* (if (seq pending-ids) (into out (stub-tools pending-ids "[tool call interrupted]")) out)
                ids (mapv #(str "call-" %)
                          (range next-id (+ next-id (count (:tool/requests m)))))]
            (recur (next in) (conj out* (wire-tool-calls m ids))
                   ids (+ next-id (count ids))))

          (:tool/results m)
          (let [results (:tool/results m)
                matched (mapv (fn [result id]
                                {"role" "tool"
                                 "tool_call_id" id
                                 "content" (pr-str result)})
                              results pending-ids)
                missing (drop (count matched) pending-ids)
                padded (into matched (stub-tools missing "[tool result missing]"))]
            (recur (next in) (into out padded) [] next-id))

          (and (contains? #{:tool "tool"} (:role m)) (seq pending-ids))
          (let [stub (str (or (:content m) "[tool pruned]"))]
            (recur (next in) (into out (stub-tools pending-ids stub)) [] next-id))

          :else
          (let [out* (if (seq pending-ids) (into out (stub-tools pending-ids "[tool call interrupted]")) out)]
            (recur (next in)
                   (conj out* {"role" (name (:role m)) "content" (or (:content m) "")})
                   [] next-id)))
        (if (seq pending-ids)
          (into out (stub-tools pending-ids "[tool call interrupted]"))
          out)))))

(defn- vision-rejection?
  "True only when a request that carried images is 400'd AND the error body
   itself names image/vision handling. Unrelated 400s must not degrade —
   they fail loudly, exactly like the delivery fallback boundary."
  [status body images]
  (and (seq images)
       (= 400 (long (or status 0)))
       (boolean
        (re-find #"(?i)image|vision|multimodal"
                 (if (string? body) body (pr-str body))))))

(defn parse-duration-ms
  "Parse compact Go/OpenAI rate-limit reset strings like '250ms', '12.5s', '1m30s',
   or numeric seconds into milliseconds (capped at 300000 ms), or nil."
  [s]
  (when (string? s)
    (let [t (str/lower-case (str/trim s))]
      (cond
        (re-matches #"\d+(?:\.\d+)?ms" t)
        (let [v (Double/parseDouble (subs t 0 (- (count t) 2)))]
          (when (pos? v) (long (min 300000 v))))

        (re-matches #"(?:\d+h)?(?:\d+m)?(?:\d+(?:\.\d+)?s)" t)
        (let [[_ h m sec] (re-matches #"(?:(\d+)h)?(?:(\d+)m)?(\d+(?:\.\d+)?)s" t)
              total (+ (* (long (if h (Long/parseLong h) 0)) 3600000.0)
                       (* (long (if m (Long/parseLong m) 0)) 60000.0)
                       (* (Double/parseDouble sec) 1000.0))]
          (when (pos? total) (long (min 300000 total))))

        :else nil))))

(defn parse-retry-after-ms [headers]
  (when (map? headers)
    (let [lc (into {} (map (fn [[k v]] [(str/lower-case (name k)) v])) headers)
          ms-hdr (or (get lc "retry-after-ms") (get lc "x-retry-after-ms"))
          sec-hdr (or (get lc "retry-after") (get lc "x-retry-after"))
          rst-hdr (or (get lc "x-ratelimit-reset-requests")
                      (get lc "x-ratelimit-reset-tokens")
                      (get lc "x-ratelimit-reset"))]
      (or (when (string? ms-hdr)
            (try
              (let [v (Double/parseDouble (str/trim ms-hdr))]
                (when (pos? v) (long (min 30000 v))))
              (catch Exception e (recovered/report! :bb-agent.provider/parse-retry-ms e))))
          (when (string? sec-hdr)
            (let [s (str/trim sec-hdr)]
              (or (try
                    (let [secs (Double/parseDouble s)]
                      (when (pos? secs) (long (min 30000 (* 1000.0 secs)))))
                    (catch Exception e (recovered/report! :bb-agent.provider/parse-retry-seconds e)))
                  (try
                    (let [inst (.toInstant
                                (java.time.ZonedDateTime/parse
                                 s java.time.format.DateTimeFormatter/RFC_1123_DATE_TIME))
                          diff (- (.toEpochMilli inst) (System/currentTimeMillis))]
                      (when (pos? diff) (long (min 30000 diff))))
                    (catch Exception e (recovered/report! :bb-agent.provider/parse-retry-date e))))))
          (when (string? rst-hdr)
            (or (parse-duration-ms rst-hdr)
                (try
                  (let [v (Double/parseDouble (str/trim rst-hdr))
                        now-s (/ (double (System/currentTimeMillis)) 1000.0)
                        delta-ms (if (> v 1000000000.0)
                                   (* 1000.0 (- v now-s))
                                   (* 1000.0 v))]
                    (when (pos? delta-ms) (long (min 300000 delta-ms))))
                  (catch Exception e (recovered/report! :bb-agent.provider/parse-ratelimit-reset e)))))))))

(defn- perform-with-vision-fallback
  "Execute `post!` with images, falling back once to text-only if the model
   returns a vision-specific 400. Throws structured status errors BEFORE
   requiring a valid JSON body so HTML 5xx pages classify as retryable :infra."
  [post! images]
  (let [first-resp (post! images)
        first-body (safe-parse-json (:body first-resp))
        [response body vision-degraded?]
        (if (vision-rejection? (:status first-resp)
                               (or first-body (:body first-resp))
                               images)
          (let [r (post! nil)
                b (safe-parse-json (:body r))]
            [r b true])
          [first-resp first-body false])
        status (:status response)]
    (when (or (nil? status) (>= status 400))
      (let [ra (parse-retry-after-ms (:headers response))]
        (throw (ex-info (str "Provider request failed with status " status)
                        (cond-> {:status status
                                 :body (redact/redact-secrets (:body response))}
                          ra (assoc :retry-after-ms ra))))))
    (when (nil? body)
      (throw (ex-info (str "Provider returned non-JSON response (status " status ")")
                      {:status status
                       :body (redact/redact-secrets (:body response))})))
    [status body vision-degraded? (:headers response)]))

(def ^:private infered-providers #{:infered-local :infered-router})

(defn infered-provider?
  "True when `provider` is an Infered virtual router endpoint."
  [provider]
  (contains? infered-providers (keyword (or provider ""))))

(defn infered-request-headers
  "Build Infered router optimization headers (KV prefix-cache session affinity,
   tier escalation, weights, max-price) for :infered-local and :infered-router."
  [provider request]
  (if-not (infered-provider? provider)
    {}
    (let [cfg (:provider/config request)
          sid (or (:session/id request) (:session/id cfg))
          tier (or (:infered/tier request) (:infered/tier cfg))
          weights (or (:infered/weights request) (:infered/weights cfg))
          max-price (or (:infered/max-price request) (:infered/max-price cfg))]
      (cond-> {}
        (and (some? sid) (not (str/blank? (str sid))))
        (assoc "x-session-id" (str sid))
        (and (some? tier) (not (str/blank? (str tier))))
        (assoc "x-infered-tier" (str tier))
        (and (some? weights) (not (str/blank? (str weights))))
        (assoc "x-infered-weights" (str weights))
        (some? max-price)
        (assoc "x-infered-max-price" (str max-price))))))

(defn extract-infered-meta
  "Extract x-infered-* routing telemetry headers (case-insensitive) from an HTTP
   response headers map. Returns nil when no Infered telemetry headers are present."
  [headers]
  (when (map? headers)
    (let [lc (into {} (map (fn [[k v]] [(str/lower-case (name k)) (str v)])) headers)
          m (cond-> {}
              (get lc "x-infered-selected-model") (assoc :selected-model (get lc "x-infered-selected-model"))
              (get lc "x-infered-provider") (assoc :provider (get lc "x-infered-provider"))
              (get lc "x-infered-savings-pct") (assoc :savings-pct (get lc "x-infered-savings-pct"))
              (get lc "x-infered-latency-ms") (assoc :latency-ms (get lc "x-infered-latency-ms"))
              (get lc "x-infered-ttft-ms") (assoc :ttft-ms (get lc "x-infered-ttft-ms"))
              (get lc "x-infered-cache") (assoc :cache (get lc "x-infered-cache"))
              (get lc "x-infered-budget-tier") (assoc :budget-tier (get lc "x-infered-budget-tier"))
              (get lc "x-infered-escalation-level") (assoc :escalation-level (get lc "x-infered-escalation-level"))
              (get lc "x-infered-attempts") (assoc :attempts (get lc "x-infered-attempts")))]
      (when (seq m) m))))

(def ^:private default-stream-idle-timeout-ms 60000)

(defn adaptive-stream-idle-timeout-ms
  "Scale stream-idle timeout by :reasoning-effort unless :stream-idle-timeout-ms
   is explicitly set: low->35s (fail dead streams faster), medium->60s, high/max->120s."
  [config]
  (or (:stream-idle-timeout-ms config)
      (case (some-> (:reasoning-effort config) str str/trim str/lower-case)
        "low" 35000
        ("high" "max") 120000
        default-stream-idle-timeout-ms)))

(defn stream-request-timeout-ms
  "Total HTTP request timeout for streaming responses. Decouples long actively-
   streaming generations from the per-chunk idle timeout: when the base timeout
   is >= 10s, scales to at least 3x adaptive-stream-idle-timeout-ms (unless
   :stream-total-timeout-ms is explicitly configured), while preserving short
   <10s timeouts used by unit/e2e timeout tests."
  [config]
  (or (:stream-total-timeout-ms config)
      (let [base (long (effective-timeout-ms config))
            idle (long (adaptive-stream-idle-timeout-ms config))]
        (if (>= base 10000)
          (max base (* 3 idle))
          base))))

(defn- safe-tool-index [raw]
  (cond
    (number? raw) (long raw)
    (string? raw) (try (Long/parseLong (str/trim raw)) (catch Exception _ 0))
    :else 0))

(defn- throw-if-body-error! [body]
  (when-let [err (and (map? body) (:error body))]
    (let [code (if (map? err) (or (:code err) (:status err) 502) 502)
          msg (if (map? err) (or (:message err) (pr-str err)) (str err))]
      (throw (ex-info (str "Provider returned error (" code "): " msg)
                      {:status (if (number? code) (long code) 502)
                       :error err})))))

(defn- accumulate-sse-chunk
  "Fold one parsed OpenAI SSE chunk into the streaming response accumulator."
  ([acc chunk on-delta] (accumulate-sse-chunk acc chunk on-delta nil))
  ([acc chunk on-delta on-reasoning]
   (if-let [err (:error chunk)]
     (assoc acc :stream-error err)
     (let [choice (get-in chunk [:choices 0])
           delta (:delta choice)
           txt (:content delta)
           reasoning (or (:reasoning_content delta) (:reasoning delta))
           finish (:finish_reason choice)
           tcs (:tool_calls delta)
           usage (:usage chunk)]
       (when (and (string? txt) (not (empty? txt)) (fn? on-delta))
         (try (on-delta txt) (catch Exception e (recovered/report! :bb-agent.provider/accumulate-sse-chunk e))))
       (when (and (string? reasoning) (not (empty? reasoning)) (fn? on-reasoning))
         (try (on-reasoning reasoning) (catch Exception e (recovered/report! :bb-agent.provider/accumulate-sse-reasoning e))))
       (-> acc
           (cond-> (string? txt) (update :content str txt)
                   (string? reasoning) (update :reasoning str reasoning)
                   finish (assoc :finish-reason finish)
                   usage (assoc :usage usage))
           (update :tool-calls
                   (fn [m]
                     (reduce (fn [tm tc]
                               (let [idx (safe-tool-index (:index tc))
                                     cur (get tm idx {:id nil :function {:name "" :arguments ""}})
                                     fn-d (:function tc)]
                                 (assoc tm idx
                                        {:id (or (:id tc) (:id cur))
                                         :function {:name (str (get-in cur [:function :name])
                                                               (or (:name fn-d) ""))
                                                    :arguments (str (get-in cur [:function :arguments])
                                                                    (or (:arguments fn-d) ""))}})))
                             m
                             (or tcs [])))))))))

(defn- read-openai-sse-stream!
  "Consume an OpenAI SSE InputStream, emitting deltas via `on-delta` (and optional
   `on-reasoning` for reasoning-only streams), and return the normalized assistant
   message map."
  ([^java.io.InputStream is status on-delta]
   (read-openai-sse-stream! is status on-delta default-stream-idle-timeout-ms nil))
  ([^java.io.InputStream is status on-delta idle-timeout-ms]
   (read-openai-sse-stream! is status on-delta idle-timeout-ms nil))
  ([^java.io.InputStream is status on-delta idle-timeout-ms on-reasoning]
   (let [idle-ms (max 50 (long (or idle-timeout-ms default-stream-idle-timeout-ms)))
         last-activity (atom (System/currentTimeMillis))
         finished? (atom false)
         idle-timed-out? (atom false)
         poll-ms (max 20 (min 500 (quot idle-ms 4)))
         watchdog (doto (Thread.
                         (fn []
                           (while (not @finished?)
                             (try (Thread/sleep (long poll-ms))
                                  (catch InterruptedException _ nil))
                             (when (and (not @finished?)
                                        (>= (- (System/currentTimeMillis) @last-activity) idle-ms))
                               (reset! idle-timed-out? true)
                               (reset! finished? true)
                               (try (.close is) (catch Exception e (recovered/report! :bb-agent.provider/close-timed-out-stream e))))))
                         "theseus-sse-watchdog")
                    (.setDaemon true)
                    (.start))]
     (try
       (with-open [rdr (java.io.BufferedReader. (java.io.InputStreamReader. is "UTF-8"))]
         (let [final-acc
               (loop [acc {:content "" :reasoning "" :finish-reason nil :usage nil
                           :tool-calls {} :done? false :io-error nil :stream-error nil}]
                 (let [read-res (try {:line (.readLine rdr)}
                                     (catch java.io.IOException e
                                       {:error (if @idle-timed-out?
                                                 (str "Provider stream idle timeout after " idle-ms "ms")
                                                 (or (ex-message e) "stream interrupted"))}))]
                   (reset! last-activity (System/currentTimeMillis))
                   (if-let [err (:error read-res)]
                     (assoc acc :io-error err)
                     (if-let [line (:line read-res)]
                       (let [t (str/trim line)]
                         (cond
                           (str/blank? t) (recur acc)
                           (= t "data: [DONE]") (recur (assoc acc :done? true))
                           (str/starts-with? t "data:")
                           (if-let [chunk (safe-parse-json (str/trim (subs t 5)))]
                             (let [acc* (accumulate-sse-chunk acc chunk on-delta on-reasoning)]
                               (if (:stream-error acc*)
                                 acc*
                                 (recur acc*)))
                             (recur acc))
                           :else (recur acc)))
                       acc))))
               _ (when-let [serr (:stream-error final-acc)]
                   (let [code (or (:code serr) (:status serr) 502)
                         msg (or (:message serr) (pr-str serr))]
                     (throw (ex-info (str "Provider stream returned error (" code "): " msg)
                                     {:status (if (number? code) (long code) 502)
                                      :error serr}))))
               content (:content final-acc)
               reasoning (:reasoning final-acc)
               tool-calls (->> (:tool-calls final-acc) (sort-by key) (mapv val))
               finish-reason (:finish-reason final-acc)
               clean-finish? (contains? #{"stop" "tool_calls" "end_turn"}
                                        (some-> finish-reason str str/lower-case))
               io-error (:io-error final-acc)
               cut-off? (or (some? io-error)
                            @idle-timed-out?
                            (and (not (:done? final-acc)) (not clean-finish?)))]
           (when (and cut-off? (seq tool-calls))
             (throw (ex-info (str "Provider stream cut off during tool_calls"
                                  (when io-error (str ": " io-error)))
                             {:status 502})))
           (when (and (str/blank? content) (str/blank? reasoning) (empty? tool-calls))
             (throw (ex-info (or io-error "Provider stream did not include assistant content")
                             {:status (if @idle-timed-out? 504 status)})))
           (cond-> {:role :assistant}
             (not (str/blank? content)) (assoc :content content)
             (not (str/blank? reasoning)) (assoc :reasoning reasoning)
             finish-reason (assoc :finish/reason finish-reason)
             (:usage final-acc) (assoc :usage (openai-usage {:usage (:usage final-acc)}))
             (seq tool-calls) (assoc :tool/requests (mapv openai-tool-request tool-calls))
             cut-off? (assoc :stream/cut-off? true
                             :stream/cut-reason (or io-error "stream ended before [DONE]")))))
       (finally
         (reset! finished? true)
         (.interrupt watchdog))))))

(defn- assert-vision-content!
  "A vision turn whose assistant message carries no content and no tool calls
   has not answered: reasoning-only (or fully blank) responses are how flaky
   vision models fail (glm-4.6v returns HTTP 200 with blank content
   intermittently — 2026-12-09 probe). Throwing lets the fallback chain
   advance to the next entry instead of ending the turn silently blank.
   No-op for text turns, where blank answers are the stream reader's problem."
  [images msg]
  (when (and (seq images) (str/blank? (:content msg)) (empty? (:tool/requests msg)))
    (throw (ex-info "Vision model returned no content for an image turn"
                    {:status 502 :vision/empty-response? true}))))

(defn- complete-openai-compatible
  [provider {:keys [model messages images provider/config]
             :as request}]
  (let [_base-url (require-config config :base-url)
        api-key (if (contains? #{:openai-compatible :opencrabs} provider)
                  (require-config config :api-key)
                  (let [k (:api-key config)]
                    (when (and (string? k) (not (str/blank? k))) k)))
        ;; Optional tools ride the request (:provider/tools, set by core from
        ;; config). Absent → fail-closed default: the core registry only, not
        ;; the dormant extras (owner directive 2026-11-12: capabilities must
        ;; be optional).
        advertised-tools (or (:provider/tools request) (tools/active-definitions nil))
        on-delta (:stream/on-delta request)
        on-reasoning (:stream/on-reasoning request)
        stream? (and (fn? on-delta) (empty? images))
        inf-headers (infered-request-headers provider request)
        ;; Some gateways only answer clients that identify themselves: the
        ;; OpenCrabs inference service 403s "client not accepted" for any
        ;; User-Agent that is not opencrabs/<version>. A provider may declare
        ;; its own :user-agent rather than every call site inventing one.
        ua-headers (let [u (:user-agent config)]
                     (when (and (string? u) (not (str/blank? u))) {"user-agent" u}))]
    (if stream?
      (let [post-stream (fn [include-usage?]
                          (http/post (openai-url config)
                                     {:headers (merge {"content-type" "application/json"
                                                       "accept" "text/event-stream"}
                                                      ua-headers
                                                      inf-headers
                                                      (when api-key
                                                        {"authorization" (str "Bearer " api-key)}))
                                      :throw false
                                      :as :stream
                                      :client (connect-client
                                               (min (effective-timeout-ms config)
                                                    (long (or (:connect-timeout-ms config) 15000))))
                                      :timeout (stream-request-timeout-ms config)
                                      :body (json/generate-string
                                             (cond-> {:model model
                                                      :stream true
                                                      :messages (openai-wire-messages messages)
                                                      :tools advertised-tools}
                                               include-usage?
                                               (assoc :stream_options {:include_usage true})
                                               (:reasoning-effort config)
                                               (assoc :reasoning_effort (:reasoning-effort config))
                                               (and (:prompt-cache-key? config) (:session/id request))
                                               (assoc :prompt_cache_key (str "theseus:" (:session/id request)))
                                               true
                                               (assoc :max_tokens (compression/bounded-output-tokens
                                                                   model (or (:max-tokens config) 65536)))))}))
            resp0 (post-stream (not= false (:stream-include-usage? config)))
            resp (if (and (= 400 (:status resp0))
                          (not= false (:stream-include-usage? config)))
                   (let [err-body (try (slurp (:body resp0)) (catch Exception _ ""))]
                     (if (str/includes? (str/lower-case err-body) "stream_options")
                       (post-stream false)
                       (assoc resp0 :cached-err-body err-body)))
                   resp0)
            status (:status resp)
            ctype (str/lower-case (str (or (get-in resp [:headers "content-type"]) "")))
            inf-meta (extract-infered-meta (:headers resp))]
        (when (or (nil? status) (>= status 400))
          (let [err-body (or (:cached-err-body resp)
                             (try (slurp (:body resp)) (catch Exception _ "")))
                retry-after (parse-retry-after-ms (:headers resp))]
            (throw (ex-info (str "Provider request failed with status " status)
                            (cond-> {:status status :body (redact/redact-secrets err-body)}
                              retry-after (assoc :retry-after-ms retry-after))))))
        (if (str/includes? ctype "text/event-stream")
          (let [msg (cond-> (read-openai-sse-stream! (:body resp) status on-delta (adaptive-stream-idle-timeout-ms config) on-reasoning)
                      inf-meta (assoc :infered/meta inf-meta))]
            ;; A vision model that answers with reasoning only (or nothing) has
            ;; not described the image. Left alone the turn ends silently blank;
            ;; throwing makes the vision chain advance to the next entry.
            (assert-vision-content! images msg)
            msg)
          ;; Proxy ignored stream:true and returned plain JSON — decode cleanly
          (let [raw (slurp (:body resp))
                body (safe-parse-json raw)
                _ (throw-if-body-error! body)
                choice (get-in body [:choices 0])
                message (:message choice)
                finish-reason (:finish_reason choice)
                content (:content message)
                tool-calls (:tool_calls message)]
            (when (and (str/blank? content) (empty? tool-calls))
              (throw (ex-info "Provider response did not include assistant content" {:status status})))
            (when (and (string? content) (not (str/blank? content)))
              (try (on-delta content) (catch Exception e (recovered/report! :bb-agent.provider/complete-openai-compatible e))))
            (cond-> {:role :assistant}
              (not (str/blank? content)) (assoc :content content)
              finish-reason (assoc :finish/reason finish-reason)
              (:usage body) (assoc :usage (openai-usage body))
              (seq tool-calls) (assoc :tool/requests (mapv openai-tool-request tool-calls))
              inf-meta (assoc :infered/meta inf-meta)))))
      (let [post! (fn [imgs]
                    (http/post (openai-url config)
                               {:headers (merge {"content-type" "application/json"}
                                                ua-headers
                                                inf-headers
                                                (when api-key
                                                  {"authorization" (str "Bearer " api-key)}))
                                :throw false
                                :client (connect-client
                                         (min (effective-timeout-ms config)
                                              (long (or (:connect-timeout-ms config) 15000))))
                                :timeout (effective-timeout-ms config)
                                :body (json/generate-string
                                       (cond-> {:model model
                                                :messages (openai-wire-messages
                                                           (vision/attach-to-first-user messages imgs :openai))
                                                :tools advertised-tools}
                                         (and (:prompt-cache-key? config) (:session/id request))
                                         (assoc :prompt_cache_key (str "theseus:" (:session/id request)))
                                          (:reasoning-effort config)
                                          (assoc :reasoning_effort (:reasoning-effort config))
                                          true
                                          (assoc :max_tokens (compression/bounded-output-tokens
                                                              model (or (:max-tokens config) 65536)))))}))
            [status body vision-degraded? resp-headers] (perform-with-vision-fallback post! images)
            _ (throw-if-body-error! body)
            inf-meta (extract-infered-meta resp-headers)
            choice (get-in body [:choices 0])
            message (:message choice)
            finish-reason (:finish_reason choice)
            content (:content message)
            tool-calls (:tool_calls message)]
        (when (and (str/blank? content) (empty? tool-calls))
          (throw (ex-info "Provider response did not include assistant content"
                          {:status status})))
        (cond-> {:role :assistant}
          (not (str/blank? content)) (assoc :content content)
          finish-reason (assoc :finish/reason finish-reason)
          (:usage body) (assoc :usage (openai-usage body))
          (seq tool-calls) (assoc :tool/requests (mapv openai-tool-request tool-calls))
          vision-degraded? (assoc :vision/degraded true)
          inf-meta (assoc :infered/meta inf-meta))))))

(defmethod complete :openai-compatible [_ request]
  (complete-openai-compatible :openai-compatible request))

(defmethod complete :infered-local [_ request]
  (complete-openai-compatible :infered-local request))

(defmethod complete :infered-router [_ request]
  (complete-openai-compatible :infered-router request))

(defmethod complete :opencrabs [_ request]
  ;; Built-in OpenCrabs inference service: OpenAI-shaped wire, but the install
  ;; identity (api-key) is mandatory — it is the only auth the service takes.
  (complete-openai-compatible :opencrabs request))

(defn- anthropic-url [{:keys [base-url]}]
  (str (str/replace (or base-url "") #"/+$" "") "/messages"))

(defn- anthropic-tool-request [block]
  (when (= "tool_use" (:type block))
    (cond-> {:tool/name (:name block)
             :tool/args (or (:input block) {})}
      (:id block) (assoc :tool/id (:id block)))))

(defn- anthropic-extract [content-blocks]
  (let [text (->> content-blocks
                  (filter #(= "text" (:type %)))
                  (map :text)
                  (str/join ""))
        tool-requests (->> content-blocks
                           (map anthropic-tool-request)
                           (remove nil?)
                           vec)]
    (cond-> {:role :assistant}
      (not (str/blank? text)) (assoc :content text)
      (seq tool-requests) (assoc :tool/requests tool-requests))))

(defn- anthropic-usage [body]
  (when-let [usage (:usage body)]
    {:tokens/input (or (:input_tokens usage) 0)
     :tokens/output (or (:output_tokens usage) 0)
     :tokens/cache-read (or (:cache_read_input_tokens usage) 0)
     :tokens/cache-write (or (:cache_creation_input_tokens usage) 0)}))

(defn anthropic-tools
  "Translate OpenAI function-calling tool definitions into Anthropic Messages
   API schemas (`:name`, `:description`, `:input_schema`)."
  [defs]
  (mapv (fn [d]
          (let [f (:function d)]
            {:name (:name f)
             :description (:description f)
             :input_schema (:parameters f)}))
        defs))

(defn- merge-anthropic-messages
  "Merge consecutive Anthropic messages that share the same :role so the
   Messages API never rejects adjacent user/user or assistant/assistant turns."
  [msgs]
  (let [to-blocks (fn [c]
                    (cond
                      (vector? c) c
                      (string? c) [{:type "text" :text c}]
                      :else []))]
    (reduce (fn [acc m]
              (let [prev (peek acc)]
                (if (and prev (= (:role prev) (:role m)))
                  (let [c1 (:content prev)
                        c2 (:content m)
                        merged (if (and (string? c1) (string? c2))
                                 (str c1 "\n\n" c2)
                                 (into (to-blocks c1) (to-blocks c2)))]
                    (conj (pop acc) (assoc prev :content merged)))
                  (conj acc m))))
            []
            msgs)))

(defn anthropic-wire-payload
  "Translate internal messages into `{:system str-or-nil :messages [...]}`
   for the Anthropic Messages API: extracts `:system` messages into the
   top-level `:system` string, converts `:tool/requests` into assistant
   `tool_use` blocks preserving `:tool/id` (or synthesizing `toolu-N`),
   converts `:tool/results` into user `tool_result` blocks matching each
   `tool_use_id`, pads missing/dangling tool results, drops empty text turns,
   and merges consecutive same-role messages."
  [messages]
  (let [assign-ids (fn [reqs next-id]
                     (reduce (fn [[ids nid] req]
                               (if-let [explicit (:tool/id req)]
                                 [(conj ids (str explicit)) nid]
                                 [(conj ids (str "toolu-" nid)) (inc nid)]))
                             [[] next-id]
                             reqs))
        stub-results (fn [ids msg]
                       {:role "user"
                        :content (mapv (fn [id]
                                         {:type "tool_result"
                                          :tool_use_id id
                                          :content msg})
                                       ids)})]
    (loop [in (seq messages) sys-parts [] out [] pending-ids [] next-id 0]
      (if-let [m (first in)]
        (cond
          (contains? #{:system "system"} (:role m))
          (recur (next in)
                 (cond-> sys-parts
                   (not (str/blank? (str (:content m)))) (conj (str (:content m))))
                 out
                 pending-ids
                 next-id)

          (:tool/requests m)
          (let [out* (if (seq pending-ids) (conj out (stub-results pending-ids "[tool call interrupted]")) out)
                [ids next-id*] (assign-ids (:tool/requests m) next-id)
                blocks (cond-> []
                         (not (str/blank? (str (:content m))))
                         (conj {:type "text" :text (:content m)})
                         true
                         (into (map (fn [req id]
                                      {:type "tool_use"
                                       :id id
                                       :name (name (:tool/name req))
                                       :input (or (:tool/args req) {})})
                                    (:tool/requests m) ids)))]
            (recur (next in) sys-parts
                   (conj out* {:role "assistant" :content blocks})
                   ids next-id*))

          (:tool/results m)
          (let [results (:tool/results m)
                matched (vec (map-indexed
                              (fn [idx result]
                                {:type "tool_result"
                                 :tool_use_id (or (nth pending-ids idx nil)
                                                  (str "toolu-orphan-" idx))
                                 :content (pr-str result)})
                              results))
                missing (drop (count matched) pending-ids)
                blocks (into matched (map (fn [id] {:type "tool_result"
                                                    :tool_use_id id
                                                    :content "[tool result missing]"})
                                          missing))]
            (recur (next in) sys-parts
                   (conj out {:role "user" :content blocks})
                   [] next-id))

          (and (contains? #{:tool "tool"} (:role m)) (seq pending-ids))
          (let [stub (str (or (:content m) "[tool pruned]"))]
            (recur (next in) sys-parts
                   (conj out (stub-results pending-ids stub))
                   [] next-id))

          :else
          (let [out* (if (seq pending-ids) (conj out (stub-results pending-ids "[tool call interrupted]")) out)
                c (:content m)
                valid-content? (or (and (vector? c) (seq c))
                                   (and (string? c) (not (str/blank? c))))]
            (recur (next in) sys-parts
                   (if valid-content?
                     (conj out* {:role (some-> (:role m) name) :content c})
                     out*)
                   [] next-id)))
        (let [final-out (if (seq pending-ids)
                          (conj out (stub-results pending-ids "[tool call interrupted]"))
                          out)]
          (cond-> {:messages (merge-anthropic-messages final-out)}
            (seq sys-parts) (assoc :system (str/join "\n\n" sys-parts))))))))

(defn- with-cache-marker [msg]
  (let [c (:content msg)]
    (cond
      (string? c)
      (assoc msg :content [{:type "text" :text c :cache_control {:type "ephemeral"}}])

      (and (vector? c) (seq c) (map? (peek c)))
      (assoc msg :content (conj (pop c) (assoc (peek c) :cache_control {:type "ephemeral"})))

      :else msg)))

(defn- mark-anthropic-cache-messages [msgs]
  (let [n (count msgs)]
    (if (<= n 1)
      msgs
      (let [mark-start (max 0 (- n 2))]
        (vec (map-indexed (fn [idx m]
                            (if (>= idx mark-start) (with-cache-marker m) m))
                          msgs))))))

(defn- mark-anthropic-cache-tools [tools-payload]
  (if (and (vector? tools-payload) (seq tools-payload))
    (conj (pop tools-payload)
          (assoc (peek tools-payload) :cache_control {:type "ephemeral"}))
    tools-payload))

(defmethod complete :anthropic-compatible [_ {:keys [model messages images provider/config]
                                              :as request}]
  (let [_base-url (require-config config :base-url)
        api-key (require-config config :api-key)
        advertised-tools (or (:provider/tools request) (tools/active-definitions nil))
        tools-payload (mark-anthropic-cache-tools (anthropic-tools advertised-tools))
        post! (fn [imgs]
                (let [wire (anthropic-wire-payload
                            (vision/attach-to-first-user messages imgs :anthropic))
                      payload (cond-> {:model model
                                       :max_tokens (compression/bounded-output-tokens
                                                    model (or (:max-tokens config) 4096))
                                       :messages (mark-anthropic-cache-messages (:messages wire))}
                                (not (str/blank? (:system wire)))
                                (assoc :system [{:type "text"
                                                 :text (:system wire)
                                                 :cache_control {:type "ephemeral"}}])
                                (seq tools-payload)
                                (assoc :tools tools-payload))]
                  (http/post (anthropic-url config)
                             {:headers {"x-api-key" api-key
                                        "anthropic-version" "2023-06-01"
                                        "content-type" "application/json"}
                              :throw false
                              :client (connect-client
                                       (min (effective-timeout-ms config)
                                            (long (or (:connect-timeout-ms config) 15000))))
                              :timeout (effective-timeout-ms config)
                              :body (json/generate-string payload)})))
        [status body vision-degraded?] (perform-with-vision-fallback post! images)
        content-blocks (:content body)]
    (when (empty? content-blocks)
      (throw (ex-info "Provider response did not include content"
                      {:status status})))
    (let [extracted (anthropic-extract content-blocks)
          on-delta (:stream/on-delta request)]
      (when (and (fn? on-delta) (string? (:content extracted)) (not (str/blank? (:content extracted))))
        (try (on-delta (:content extracted)) (catch Exception e (recovered/report! :bb-agent.provider/mark-anthropic-cache-tools e))))
      (cond-> extracted
        (:stop_reason body) (assoc :finish/reason (:stop_reason body))
        (:usage body) (assoc :usage (anthropic-usage body))
        vision-degraded? (assoc :vision/degraded true)))))

(defmethod complete :default [provider _]
  (throw (ex-info (str "Unsupported provider: " provider)
                  {:provider provider})))
