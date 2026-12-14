(ns bb-agent.web-http
  "Bounded HTTP body/JSON parsing utilities shared by local listeners
   (such as `notify_listen.clj`). Web Deck itself was retired in ADR 0150."
  (:require [cheshire.core :as json]))

(def default-max-json-bytes (* 1024 1024))

(defn read-bounded-bytes
  "Read body into a byte array capped at max-bytes; throws ex-info {:status 413}
  before buffering past the ceiling."
  [body max-bytes]
  (cond
    (nil? body) (byte-array 0)
    (bytes? body) (if (> (alength ^bytes body) max-bytes)
                    (throw (ex-info "request body too large" {:status 413}))
                    ^bytes body)
    (string? body) (let [bs (.getBytes ^String body "UTF-8")]
                     (if (> (alength bs) max-bytes)
                       (throw (ex-info "request body too large" {:status 413}))
                       bs))
    (instance? java.io.InputStream body)
    (let [baos (java.io.ByteArrayOutputStream.)
          buf (byte-array 8192)
          ^java.io.InputStream is body]
      (loop [total 0]
        (let [n (.read is buf)]
          (if (neg? n)
            (.toByteArray baos)
            (let [total* (+ total n)]
              (if (> total* max-bytes)
                (throw (ex-info "request body too large" {:status 413}))
                (do (.write baos buf 0 n)
                    (recur total*))))))))
    (instance? java.io.Reader body)
    (let [sb (StringBuilder.)
          buf (char-array 4096)
          ^java.io.Reader rdr body]
      (loop []
        (let [n (.read rdr buf)]
          (if (neg? n)
            (let [bs (.getBytes (.toString sb) "UTF-8")]
              (if (> (alength bs) max-bytes)
                (throw (ex-info "request body too large" {:status 413}))
                bs))
            (do
              (.append sb buf 0 n)
              (when (> (.length sb) max-bytes)
                (throw (ex-info "request body too large" {:status 413})))
              (recur))))))
    :else (read-bounded-bytes (slurp body) max-bytes)))

(defn read-bounded-string
  "Read body as UTF-8 string capped at max-bytes; throws ex-info {:status 413}
  when exceeded."
  [body max-bytes]
  (String. (read-bounded-bytes body max-bytes) "UTF-8"))

(defn parse-json-body
  "Bounded body -> keyword-keyed map, or nil on unparsable non-map input.
  Throws ex-info {:status 413} if body exceeds max-bytes."
  ([req] (parse-json-body req default-max-json-bytes))
  ([req max-bytes]
   (let [raw (read-bounded-string (:body req) max-bytes)]
     (try
       (let [v (json/parse-string raw true)]
         (when (map? v) v))
       (catch Exception _e
         nil)))))
