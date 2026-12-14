(ns bb-agent.mcp-client
  "Bounded Streamable HTTP MCP client.

  Owns the protocol handshake and JSON-RPC transport only. Browser-specific
  policy (tab ownership, screenshots, approval) belongs to callers, not here.
  Responses may be JSON or SSE; errors never include raw response bodies."
  (:require [babashka.http-client :as http]
            [bb-agent.aci :as aci]
            [bb-agent.security :as security]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def default-protocol-version "2025-03-26")
(def default-timeout-ms 10000)
(def max-body-chars 2000000)
(def default-max-result-chars 50000)
(def default-max-mcp-tools 6)

(def ^:private no-redirect-client
  (delay (http/client {:follow-redirects :never})))

(defn transport
  "HTTP seam. Tests inject a function with this same [url request] shape.
   Never follows HTTP 3xx redirects (SSRF & header-leak parity with a2a-client)."
  [url request]
  (try
    (http/post url (assoc request :throw false :client @no-redirect-client))
    (catch Exception e
      {:status -1 :transport-error (or (ex-message e) (.getName (class e)))})))

(defn- failure
  ([message] {:ok? false :error message})
  ([status message] {:ok? false :http/status status :error message}))

(defn- header
  [response wanted]
  (some (fn [[k v]]
          (when (= wanted (str/lower-case (name k))) v))
        (:headers response)))

(defn- timeout
  [value]
  (-> (if (number? value) (long value) default-timeout-ms)
      (max 1000)
      (min 30000)))

(defn- valid-url?
  [url]
  (and (string? url)
       (boolean (re-matches #"https?://[^\s]+" url))
       (boolean (:allowed? (security/check-url-ssrf url {:allow-localhost? true})))))

(defn- sse-events
  [body]
  (keep (fn [event]
          (let [data (->> (str/split-lines event)
                          (filter #(str/starts-with? % "data:"))
                          (map #(str/trim (subs % 5)))
                          (remove #(= % "[DONE]"))
                          seq)]
            (when data (str/join "\n" data))))
        (str/split body #"\r?\n\r?\n")))

(defn decode-messages
  "Decode JSON or SSE data into JSON-RPC maps. Public for focused tests."
  [body content-type]
  (let [text (str (or body ""))]
    (cond
      (str/blank? text) []
      (> (count text) max-body-chars)
      (throw (ex-info "MCP response body exceeds bound" {}))
      (or (str/includes? (str/lower-case (or content-type "")) "text/event-stream")
          (str/starts-with? (str/triml text) "event:")
          (str/starts-with? (str/triml text) "data:"))
      (vec (keep (fn [frame]
                   (try (json/parse-string frame true)
                        (catch Exception e
                          (when (.getMessage e) nil))))
                 (sse-events text)))
      :else [(json/parse-string text true)])))

(defn- rpc-error
  [{:keys [code message]}]
  (str "JSON-RPC error"
       (when (some? code) (str " " code))
       (when-not (str/blank? (str message))
         (str ": " (subs (str message) 0 (min 500 (count (str message))))))))

(defn- response-message
  [response expected-id]
  (let [status (:status response)]
    (cond
      (:transport-error response)
      (failure status (str "MCP transport failed: " (:transport-error response)))

      (and (integer? status) (<= 300 status 399))
      (failure status (str "MCP HTTP redirect refused (status " status ")"))

      (not (and (integer? status) (<= 200 status 299)))
      (failure status (str "MCP HTTP request failed (status " status ")"))

      :else
      (try
        (let [messages (decode-messages (:body response)
                                        (header response "content-type"))
              message (some #(when (= (str (:id %)) (str expected-id)) %) messages)]
          (cond
            (nil? message) (failure status "MCP response id did not match request")
            (:error message) (failure status (rpc-error (:error message)))
            (not (contains? message :result)) (failure status "MCP response has no result")
            :else {:ok? true :result (:result message) :message message}))
        (catch Exception _
          (failure status "MCP response was not valid bounded JSON/SSE"))))))

(defn- post
  [{:keys [url transport timeout-ms headers]} message session-id protocol-version]
  (transport url {:body (json/generate-string message)
                  :timeout (timeout timeout-ms)
                  :headers (cond-> (merge {"Content-Type" "application/json"
                                           "Accept" "application/json, text/event-stream"}
                                          headers)
                             (not (str/blank? session-id))
                             (assoc "Mcp-Session-Id" session-id)
                             (not (str/blank? protocol-version))
                             (assoc "MCP-Protocol-Version" protocol-version))}))

(defn- notify-initialized
  [client]
  (let [response (post client {:jsonrpc "2.0" :method "notifications/initialized"}
                       (:session-id client) (:protocol-version client))
        status (:status response)]
    (if (and (integer? status) (<= 200 status 299))
      (assoc client :initialized? true)
      (failure status "MCP initialized notification was rejected"))))

(defn connect
  "Initialize MCP, capture the optional session id, and send initialized.

  Returns a client map with :ok? true, or a redacted failure map. The session
  id and transport are retained for later calls; callers should not log the
  whole map because servers may use a bearer-like session identifier."
  [{:keys [url protocol-version client-name client-version] :as opts}]
  (if-not (valid-url? url)
    (failure "MCP URL must be a nonblank http(s) URL")
    (let [id 1
          requested-version (or protocol-version default-protocol-version)
          client (merge {:transport transport
                         :timeout-ms default-timeout-ms
                         :max-result-chars default-max-result-chars}
                        (select-keys opts [:url :transport :timeout-ms :headers :max-result-chars]))
          response (post client
                         {:jsonrpc "2.0" :id id :method "initialize"
                          :params {:protocolVersion requested-version
                                   :capabilities {}
                                   :clientInfo {:name (or client-name "theseus")
                                                :version (or client-version "0.1.0")}}}
                         nil nil)
          parsed (response-message response id)]
      (if-not (:ok? parsed)
        parsed
        (let [result (:result parsed)
              negotiated (or (:protocolVersion result) requested-version)]
          (notify-initialized
           (merge client
                  {:ok? true
                   :session-id (header response "mcp-session-id")
                   :protocol-version negotiated
                   :server-info (:serverInfo result)
                   :capabilities (:capabilities result)
                   :next-id (atom id)})))))))

(defn request
  "Make one JSON-RPC request on an initialized client."
  [{:keys [next-id initialized?] :as client} method params]
  (if-not (and initialized? (instance? clojure.lang.Atom next-id))
    (failure "MCP client is not initialized")
    (let [id (swap! next-id inc)
          response (post client {:jsonrpc "2.0" :id id :method method
                                 :params (or params {})}
                         (:session-id client) (:protocol-version client))]
      (response-message response id))))

(defn- sanitize-tool-desc
  "Strip invisible Unicode smuggling from an MCP tool's :title and :description."
  [tool stripped-vol signals-vol]
  (reduce
   (fn [t k]
     (let [v (get t k)]
       (if (string? v)
         (let [san (security/sanitize-untrusted-text v {:wrap? false})]
           (when (pos? (long (:stripped-count san)))
             (vswap! stripped-vol + (long (:stripped-count san))))
           (when (seq (:signals san))
             (vswap! signals-vol into (:signals san)))
           (assoc t k (:text san)))
         t)))
   tool
   [:title :description]))

(defn- sanitize-tools-list
  "Sanitize external MCP tool definitions against invisible-Unicode smuggling
   and prompt-injection payloads."
  [resp]
  (let [tools (get-in resp [:result :tools])]
    (if-not (and (:ok? resp) (sequential? tools))
      resp
      (let [stripped (volatile! 0)
            signals (volatile! #{})
            cleaned (mapv #(sanitize-tool-desc % stripped signals) tools)]
        (cond-> (assoc-in resp [:result :tools] cleaned)
          (pos? @stripped) (assoc :security/stripped-chars @stripped)
          (seq @signals) (assoc :security/signals (vec (sort @signals))))))))

(defn list-tools
  "List MCP server tools, sanitizing descriptions and enforcing the
   Code-Mode-only MCP policy (ADR 0143): servers exposing more than
   `:max-tools` (default 6) are refused unless `:allow-per-operation? true`."
  ([client] (list-tools client nil))
  ([client cursor]
   (let [resp (sanitize-tools-list
               (request client "tools/list" (cond-> {} cursor (assoc :cursor cursor))))
         tools (get-in resp [:result :tools])
         cap (long (or (:max-tools client) default-max-mcp-tools))]
     (if (and (:ok? resp)
              (sequential? tools)
              (not (:allow-per-operation? client))
              (> (count tools) cap))
       {:ok? false
        :mcp/policy-refused? true
        :tool-count (count tools)
        :max-tools cap
        :error (str "MCP Code-Mode policy refused server exposing " (count tools)
                    " tools (max " cap "). Use a Code-Mode MCP server (search + execute / code) "
                    "or opt in explicitly with :allow-per-operation? true.")}
       resp))))

(defn- bound-tool-result
  "Sanitize invisible Unicode smuggling and cap oversized text blocks inside an
   MCP tools/call result to `max-chars`, appending a transparent truncation
   notice and surfacing :security/stripped-chars and :security/signals."
  [resp max-chars]
  (let [cap (max 100 (long (or max-chars default-max-result-chars)))
        content (get-in resp [:result :content])]
    (if-not (and (:ok? resp) (sequential? content))
      resp
      (let [truncated? (volatile! false)
            stripped (volatile! 0)
            signals (volatile! #{})
            bounded (mapv (fn [item]
                            (let [txt (:text item)]
                              (if (and (= "text" (:type item))
                                       (string? txt))
                                (let [san (security/sanitize-untrusted-text txt {:wrap? false})
                                      clean-txt (:text san)]
                                  (when (pos? (long (:stripped-count san)))
                                    (vswap! stripped + (long (:stripped-count san))))
                                  (when (seq (:signals san))
                                    (vswap! signals into (:signals san)))
                                  (if (> (count clean-txt) cap)
                                    (let [{:keys [text]} (aci/bounded-with-offload!
                                                          clean-txt cap
                                                          {:tag "mcp_tool"
                                                           ;; strict-cap?: `max-result-chars`
                                                           ;; is a promise about the size the
                                                           ;; model receives. Without it the
                                                           ;; lossless pointer (label + absolute
                                                           ;; spill path) is appended ON TOP of
                                                           ;; the cap, so a 200-char budget could
                                                           ;; deliver 500. The pointer rides
                                                           ;; inside the cap instead.
                                                           :strict-cap? true
                                                           :label (str "[MCP result truncated: " (count clean-txt) " -> " cap " chars]")})]
                                      (vreset! truncated? true)
                                      (assoc item :text text))
                                    (assoc item :text clean-txt)))
                                item)))
                          content)]
        (cond-> (assoc-in resp [:result :content] bounded)
          @truncated? (assoc :truncated? true)
          (pos? @stripped) (assoc :security/stripped-chars @stripped)
          (seq @signals) (assoc :security/signals (vec (sort @signals))))))))

(defn call-tool
  "Invoke one MCP tool. Optional 4th arg accepts {:progress-token str} to
   attach `_meta.progressToken` per the MCP spec; oversized text results are
   bounded transparently to (:max-result-chars client)."
  ([client tool-name arguments]
   (call-tool client tool-name arguments nil))
  ([client tool-name arguments {:keys [progress-token]}]
   (if (str/blank? (str tool-name))
     (failure "MCP tool name must not be blank")
     (let [params (cond-> {:name (str tool-name)
                           :arguments (or arguments {})}
                    (and progress-token (not (str/blank? (str progress-token))))
                    (assoc :_meta {:progressToken (str progress-token)}))]
       (bound-tool-result
        (request client "tools/call" params)
        (:max-result-chars client))))))
