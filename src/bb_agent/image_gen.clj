(ns bb-agent.image-gen
  "Provider-backed image generation via OpenAI-compatible `/images/generations`
   (ADR 0145). Uses configured providers (e.g. `oai/gpt-image-2.6-sunburst` on
   `:openai-compatible`), writes PNGs atomically under `<home>/state/generated-images/`,
   and optionally sends them straight to Telegram."
  (:require [bb-agent.recovered-failure :as recovered]
            [babashka.fs :as fs]
            [babashka.http-client :as http]
            [bb-agent.config :as config]
            [bb-agent.telegram-upload :as tg-upload]
            [cheshire.core :as json]
            [clojure.string :as str])
  (:import [java.util Base64]))

(def default-image-model "oai/gpt-image-2.6-sunburst")
(def default-image-models
  ["oai/gpt-image-2.6-sunburst"
   "oai/gpt-image-2.6-flare"
   "mm/MiniMax-H3-Image-Highspeed"
   "alitp/qwen-image-3.0-pro"])
(def ^:private default-size "1024x1024")
(def ^:private default-timeout-ms 90000)

(defn- resolve-image-provider
  "Find the configured OpenAI-compatible provider entry for image generation."
  [cfg]
  (let [providers (:providers cfg)
        pref-key (or (:image/provider cfg) :openai-compatible)
        entry (or (get providers pref-key)
                  (some (fn [[_ v]]
                          (when (and (:base-url v) (:api-key v)) v))
                        providers))]
    (when (and (:base-url entry) (not (str/blank? (str (:base-url entry)))))
      entry)))

(defn- slugify [s]
  (let [clean (-> (str/lower-case (str (or s "image")))
                  (str/replace #"[^a-z0-9]+" "-")
                  (str/replace #"^-+|-+$" ""))]
    (subs clean 0 (min 32 (count clean)))))

(defn- save-png-bytes! [prompt ^bytes raw-bytes]
  (let [dir (fs/path (config/home) "state" "generated-images")
        _ (fs/create-dirs dir)
        fname (str (slugify prompt) "-" (quot (System/currentTimeMillis) 1000) ".png")
        out-path (str (fs/path dir fname))]
    (fs/write-bytes out-path raw-bytes)
    {:path out-path :bytes (alength raw-bytes)}))

(defn- try-one-model [url api-key mdl p-txt sz post]
  (let [resp (try
               (post url {:headers (cond-> {"Content-Type" "application/json"}
                                     api-key (assoc "Authorization" (str "Bearer " api-key)))
                          :body (json/generate-string
                                 {:model mdl
                                  :prompt p-txt
                                  :size sz
                                  :n 1
                                  :response_format "b64_json"})})
               (catch Exception e
                 {:status -1 :error (.getMessage e)}))
        status (:status resp)]
    (if-not (and (integer? status) (<= 200 status 299))
      {:ok? false
       :status status
       :model mdl
       :retryable? (contains? #{403 404 429 500 502 503 504} status)
       :error (or (:error resp)
                  (str "Image generation failed (HTTP " status ") "
                       (subs (str (or (:body resp) "")) 0 (min 240 (count (str (or (:body resp) "")))))))}
      (let [parsed (try (json/parse-string (:body resp) true) (catch Exception e (recovered/report! :bb-agent.image-gen/try-one-model e)))
            item (first (:data parsed))
            b64 (:b64_json item)
            img-url (:url item)]
        (cond
          (and (string? b64) (not (str/blank? b64)))
          (let [raw (.decode (Base64/getDecoder) b64)
                {:keys [path bytes]} (save-png-bytes! p-txt raw)]
            {:ok? true :path path :bytes bytes :model mdl})

          (and (string? img-url) (not (str/blank? img-url)))
          (let [dl (http/get img-url {:as :bytes :throw false :timeout 30000})]
            (if (and (<= 200 (:status dl) 299) (:body dl))
              (let [{:keys [path bytes]} (save-png-bytes! p-txt (:body dl))]
                {:ok? true :path path :bytes bytes :model mdl :source-url img-url})
              {:ok? false :model mdl :error "Failed to download generated image URL"}))

          :else
          {:ok? false :model mdl :error "Image provider returned neither b64_json nor url"})))))

(defn generate!
  "Generate an image from `:prompt` using the configured image generation model
   (`:model` or fallback chain `(:image/models cfg)` / `default-image-models`).
   Cascades automatically on 503/429/403/404. Injectable `:transport` for tests."
  ([args cfg] (generate! args cfg {}))
  ([{:keys [prompt model size]} cfg {:keys [transport]}]
   (let [p-txt (str/trim (str (or prompt "")))]
     (if (str/blank? p-txt)
       {:ok? false :error "generate_image requires a non-empty :prompt"}
       (if-let [{:keys [base-url api-key]} (resolve-image-provider cfg)]
         (let [candidates (cond
                            (and (string? model) (not (str/blank? model))) [model]
                            (seq (:image/models cfg)) (vec (:image/models cfg))
                            (:image/model cfg) [(:image/model cfg)]
                            :else default-image-models)
               sz (or size default-size)
               url (str (str/replace (str base-url) #"/+$" "") "/images/generations")
               post (or transport
                        (fn [u req]
                          (http/post u (assoc req :throw false :timeout default-timeout-ms))))]
           (loop [[mdl & more] candidates
                  tried []
                  last-err nil]
             (if-not mdl
               (assoc (or last-err {:ok? false :error "All image models failed"}) :tried-models tried)
               (let [r (try-one-model url api-key mdl p-txt sz post)
                     tried* (conj tried mdl)]
                 (if (:ok? r)
                   (assoc r :tried-models tried*)
                   (if (and (:retryable? r) (seq more))
                     (recur more tried* r)
                     (assoc r :tried-models tried*)))))))
         {:ok? false :error "No image-capable provider configured in config.edn"})))))

(defn run-generate-image-tool
  "Tool entrypoint for `generate_image`: generates an image via the configured
   image model and optionally uploads it directly to the active Telegram chat."
  [{:keys [prompt model size caption send_to_telegram]} cfg]
  (let [res (generate! {:prompt prompt :model model :size size} cfg)]
    (if-not (:ok? res)
      {:tool/name "generate_image"
       :status :error
       :executed? true
       :error/message (:error res)}
      (let [tcfg (:telegram cfg)
            send-ctx (:telegram/send-context cfg)
            sent? (when (and (not (false? send_to_telegram))
                             tcfg (:chat-id send-ctx))
                    (try
                      (tg-upload/send-file! tcfg (:chat-id send-ctx) (:path res) :photo
                                            (cond-> {}
                                              (:thread-id send-ctx) (assoc :thread-id (:thread-id send-ctx))
                                              caption (assoc :caption (str caption))))
                      true
                      (catch Exception _ false)))]
        {:tool/name "generate_image"
         :status :ok
         :executed? true
         :path (:path res)
         :model (:model res)
         :bytes (:bytes res)
         :sent-to-telegram? (boolean sent?)
         :output (str "Generated image (" (:model res) ", " (:bytes res) " bytes): " (:path res)
                      (when sent? " — uploaded to Telegram."))}))))
