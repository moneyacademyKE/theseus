(ns bb-agent.web-a2a
  "Minimal A2A transport over the existing web turn lane.

  The card is public discovery metadata. JSON-RPC is bearer-gated and maps
  message/send to a durable web job; tasks/get is a projection of that same
  job. No second conversation engine, queue, or persistence format."
  (:require [babashka.fs :as fs]
            [bb-agent.atomic-io :as aio]
            [bb-agent.config :as config]
            [bb-agent.web-http :as http]
            [bb-agent.web-turn :as turn]
            [clojure.string :as str])
  (:import (java.nio.file.attribute PosixFilePermissions)
           (java.security SecureRandom)))

(defn- token-file []
  (fs/path (config/home) "state" "a2a-token"))

(defn- new-token []
  (let [bytes (byte-array 32)]
    (.nextBytes (SecureRandom.) bytes)
    (apply str (map #(format "%02x" (bit-and 0xff (long %))) bytes))))

(defn- chmod-600! [path]
  (try
    (fs/set-posix-file-permissions
     path (PosixFilePermissions/fromString "rw-------"))
    (catch Exception _ nil)))

(def ^:private write-private-token! aio/write-private-file!)

(def ^:private token-lock (Object.))
(defonce ^:private token-cache (atom nil))

(defn- token []
  (locking token-lock
    (let [path (token-file)
          path-str (str path)]
      (if (fs/regular-file? path)
        (let [mtime (.toMillis (fs/last-modified-time path))
              cached @token-cache]
          (if (and cached (= path-str (:path cached)) (= mtime (:mtime cached)))
            (:value cached)
            (do
              (chmod-600! path)
              (let [v (str/trim (slurp path-str))]
                (reset! token-cache {:path path-str :mtime mtime :value v})
                v))))
        (let [value (new-token)]
          (write-private-token! path value)
          (let [mtime (try (.toMillis (fs/last-modified-time path)) (catch Exception _ nil))]
            (reset! token-cache {:path path-str :mtime mtime :value value}))
          value)))))

(defn- authorized? [req]
  (let [supplied (http/bearer req)
        expected (token)]
    (and (string? supplied)
         (not (str/blank? supplied))
         (not (str/blank? expected))
         (java.security.MessageDigest/isEqual
          (.getBytes supplied "UTF-8")
          (.getBytes expected "UTF-8")))))

(def ^:private valid-host-re
  #"^(?:[A-Za-z0-9.-]+|\[[0-9A-Fa-f:]+\])(?::\d{1,5})?$")

(defn- safe-proto [raw]
  (let [p (some-> raw str str/trim str/lower-case)]
    (if (contains? #{"http" "https"} p) p "http")))

(defn- safe-host [raw]
  (let [h (some-> raw str str/trim)]
    (if (and (seq h)
             (<= (count h) 255)
             (re-matches valid-host-re h))
      h
      "127.0.0.1:8787")))

(defn- base-url [req]
  (str (safe-proto (get-in req [:headers "x-forwarded-proto"]))
       "://"
       (safe-host (get-in req [:headers "host"]))))

(defn handle-card [req]
  (let [endpoint (str (base-url req) "/a2a/v1")]
    (http/json-res
     200
     {:name "Theseus"
      :description "Theseus agent over its shared web turn lane"
      :url endpoint
      :version "0.1"
      :protocolVersion "1.0"
      :preferredTransport "JSONRPC"
      :supportedInterfaces [{:url endpoint
                             :protocolBinding "JSONRPC"
                             :protocolVersion "1.0"}]
      :capabilities {:streaming false
                     :pushNotifications false
                     :stateTransitionHistory false}
      :defaultInputModes ["text/plain"]
      :defaultOutputModes ["text/plain"]
      :skills [{:id "message-send"
                :name "Send a message"
                :description "Queue a text turn on the Theseus engine"
                :tags ["agent" "theseus"]
                :inputModes ["text/plain"]
                :outputModes ["text/plain"]}]})))

(defn- rpc-error [id code message]
  (http/json-res 200 {:jsonrpc "2.0" :id id
                      :error {:code code :message message}}))

(defn- text-from-message [message]
  (some->> (:parts message)
           (keep (fn [part]
                   (let [kind (some-> (or (:kind part) (:type part)) name)
                         text (:text part)]
                     (when (and (or (nil? kind) (= "text" kind))
                                (string? text))
                       text))))
           first
           str/trim
           not-empty))

(defn- client-context-id
  "The contextId as the CALLER knows it.

  `a2a:` is our own channel prefix — it keeps A2A sessions distinct from
  telegram and web ones in the shared session store — so it must never appear
  on the wire: rendering it would hand the caller back a rewritten identifier
  and the round trip would fail to match. Same defect shape as emitting a
  filesystem-encoded id. Total: a recorded `:context/id` wins, otherwise the
  internal prefix is stripped, otherwise the id passes through untouched."
  [recorded sid]
  (if (some? recorded)
    (str recorded)
    (let [s (str sid)]
      (if (str/starts-with? s "a2a:")
        (subs s (count "a2a:"))
        s))))

(defn- task-view [id]
  (when-let [job (turn/job-view id)]
    (let [state (case (:status job)
                  :queued "submitted"
                  :running "working"
                  :done "completed"
                  :failed "failed"
                  :canceled "canceled"
                  :interrupted "failed"
                  "unknown")]
      {:id id
       ;; The caller's own contextId, byte for byte. Never our internal
       ;; session name and never a filesystem-encoded form of it.
       :contextId (client-context-id (:context/id job) (:session/id job))
       :status (cond-> {:state state}
                 (:error job)
                 (assoc :message {:parts [{:kind "text"
                                           :text (str (:error job))}]}))
       :artifacts (cond-> []
                    (:final job) (conj {:parts [{:kind "text"
                                                 :text (:final job)}]}))})))

(defn handle-rpc [req]
  (if-not (authorized? req)
    (http/json-res 401 {:error "unauthorized"})
    (let [parsed (try {:ok (http/parse-json-body req)}
                      (catch Exception e
                        {:status (or (get (ex-data e) :status) 413)
                         :error (.getMessage e)}))]
      (if (:status parsed)
        (http/json-res (:status parsed) {:error (or (:error parsed) "payload-too-large")})
        (let [payload (:ok parsed)
              id (:id payload)
              method (:method payload)
              params (:params payload)]
          (cond
            (nil? payload) (rpc-error id -32600 "invalid request")
            (= method "message/send")
            (if-let [text (text-from-message (:message params))]
              (try
                ;; Two distinct facts, kept distinct: the caller's contextId is
                ;; the wire contract and travels verbatim; the session id is our
                ;; internal name for it, carrying the `a2a:` channel prefix so
                ;; A2A conversations cannot collide with telegram/web ones.
                ;; Conflating them is what put `a2a_a2a-contract` on the wire.
                (let [cid (or (not-empty (str (:session params)))
                              (not-empty (str (get-in params [:message :contextId])))
                              "default")
                      session (if (str/starts-with? (str cid) "a2a:")
                                (str cid)
                                (str "a2a:" cid))
                      job (turn/submit-turn! {:session session
                                              :context-id cid
                                              :text text
                                              :source :a2a})]
                  (http/json-res 200 {:jsonrpc "2.0" :id id
                                      :result (task-view (:job/id job))}))
                (catch Exception e
                  (rpc-error id -32000 (or (.getMessage e) "could not queue message"))))
              (rpc-error id -32602 "message must contain a non-empty text part"))
            (= method "tasks/get")
            (let [jid (str (:id params))
                  raw-job (get @turn/jobs jid)]
              (if (and raw-job (= :a2a (:source raw-job)))
                (http/json-res 200 {:jsonrpc "2.0" :id id :result (task-view jid)})
                (rpc-error id -32001 "task not found")))
            :else (rpc-error id -32601 "method not found")))))))

(defn routes [req]
  (cond
    (and (= :get (:request-method req))
         (contains? #{"/.well-known/agent.json"
                      "/.well-known/agent-card.json"}
                    (:uri req)))
    (handle-card req)
    (and (= :post (:request-method req))
         (contains? #{"/a2a/v1" "/a2a"} (:uri req)))
    (handle-rpc req)
    :else nil))
