(ns bb-agent.telegram-upload
  "Outbound local files: documents and photos.

   Validation happens entirely before any network call - existence, size
   cap per kind, caption length - then the multipart request rides the one
   bounded delivery ladder (429 retry, structured terminal failures)."
  (:require [babashka.fs :as fs]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [cheshire.core :as json]
            [bb-agent.atomic-io :as aio]
            [bb-agent.config :as config]
            [bb-agent.preflight :as preflight]
            [bb-agent.telegram-delivery :as delivery]
            [bb-agent.telegram-rich :as tr]))

(def document-max-bytes 52428800)
(def photo-max-bytes 10485760)
(def max-caption-chars 1024)

(def ^:private kind-caps {:document document-max-bytes :photo photo-max-bytes})
(def ^:private kind-endpoints {:document "sendDocument" :photo "sendPhoto"})
(def ^:private kind-fields {:document "document" :photo "photo"})

(defn- inspect-outbound!
  "One door. Delegates to bb-agent.preflight/inspect-outbound! and tags the
   refusal as this transport's, so a caller still sees {:telegram/send-file? true}."
  [file]
  (preflight/inspect-outbound! file {:telegram/send-file? true}))

(defn- validate-local-file
  [path kind max-bytes]
  (let [file (io/file (str path))]
    (if (or (str/blank? (str path))
            (not (fs/exists? file))
            (not (fs/regular-file? file)))
      (throw (ex-info (str "Telegram send-file: file not found: " (pr-str (str path)))
                      {:telegram/send-file? true :kind kind}))
      (let [size (fs/size file)]
        (when (> size max-bytes)
          (throw (ex-info (str "Telegram send-file exceeds the " (name kind)
                               " byte limit")
                          {:telegram/send-file? true
                           :file-size size
                           :max-bytes max-bytes})))
        file))))

(defn send-file!
  "Send one local file as a document or photo through the bounded ladder.
   Existence, size, and caption length are validated before any network
   call. Returns {:attempts n :message-id id} or throws structured
   delivery failure data."
  ([cfg chat-id path kind] (send-file! cfg chat-id path kind {}))
  ([cfg chat-id path kind
    {:keys [caption thread-id reply-to-message-id max-bytes]
     :or {max-bytes (get kind-caps kind)}
     :as opts}]
   (when-not (contains? kind-caps kind)
     (throw (ex-info (str "Telegram send-file: unsupported kind " (pr-str kind))
                     {:telegram/send-file? true :kind kind})))
   (when (and caption (> (count caption) max-caption-chars))
     (throw (ex-info (str "Telegram send-file caption exceeds "
                          max-caption-chars " characters")
                     {:telegram/send-file? true
                      :caption-chars (count caption)})))
   (let [file (validate-local-file path kind max-bytes)
         _ (inspect-outbound! file)
         runtime (merge delivery/default-runtime (select-keys opts [:transport :sleep-fn]))
         parts (cond-> [{:name "chat_id" :content (str chat-id)}]
                 caption (conj {:name "caption" :content caption})
                 thread-id (conj {:name "message_thread_id"
                                  :content (str thread-id)})
                 reply-to-message-id (conj {:name "reply_parameters"
                                            :content (json/generate-string
                                                      {:message_id reply-to-message-id})})
                 :always (conj {:name (get kind-fields kind) :content file}))]
     (delivery/post-api cfg (get kind-endpoints kind)
                        {:multipart parts}
                        {:chat-id chat-id :thread-id thread-id}
                        runtime))))

(defn deliver-turn-reply!
  "Deliver an LLM turn's Markdown reply to Telegram with the ADR 0144 mechanical
   `.md` offload backstop: short replies go inline via `delivery/send-html!`;
   long replies (> `:md-offload-chars`, default 1800) write the full Markdown to
   `<home>/state/reply-docs/<filename>` and upload it as a document. The summary
   replies directly to that document so Telegram keeps the reference. Fall back
   to inline HTML if the upload fails, except when outbound preflight refuses it."
  ([telegram-cfg chat-id markdown] (deliver-turn-reply! telegram-cfg chat-id markdown {}))
  ([telegram-cfg chat-id markdown {:keys [thread-id reply-to-message-id reply-markup] :as opts}]
   (let [offload-opts {:md-offload? (if (contains? telegram-cfg :md-offload?)
                                      (:md-offload? telegram-cfg)
                                      (:md-offload? opts true))
                       :md-offload-chars (or (:md-offload-chars telegram-cfg)
                                             (:md-offload-chars opts))}
         plan (delivery/plan-md-offload markdown offload-opts)
         send-opts (cond-> {:thread-id thread-id :reply-to-message-id reply-to-message-id}
                     reply-markup (assoc :reply-markup reply-markup))]
     (if-not (:offload? plan)
       (delivery/send-html! telegram-cfg chat-id (tr/to-html (str (or markdown ""))) send-opts)
       (let [docs-dir (fs/path (config/home) "state" "reply-docs")
             doc-path (str (fs/path docs-dir (:filename plan)))
             document-id (try
                           (aio/write-private-file! doc-path (:full-markdown plan))
                           (:message-id (send-file! telegram-cfg chat-id doc-path :document
                                                    (select-keys send-opts [:thread-id :reply-to-message-id])))
                           (catch Exception e
                             (when (:preflight/blocked (ex-data e))
                               (throw e))))]
         (if (pos-int? document-id)
           (delivery/send-html! telegram-cfg chat-id (tr/to-html (:compass-text plan))
                                (assoc send-opts :reply-to-message-id document-id))
           (delivery/send-html! telegram-cfg chat-id (tr/to-html (:full-markdown plan))
                                send-opts)))))))
