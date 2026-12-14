(ns bb-agent.telegram-stickers
  "Custom Eileen Telegram Sticker Pack builder, registry & Bot API uploader (ADR 0146).

   Persists registered mood -> {:kind :sticker :ref <file_id> :emoji ...} mappings
   in `<home>/state/eileen-stickers.edn` so `delight/maybe-celebrate!` auto-loads
   them without touching `:forbidden` `config.edn`."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.atomic-io :as aio]
            [bb-agent.config :as config]
            [bb-agent.telegram-delivery :as delivery]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def eileen-moods
  "The 6 canonical Steampunk Eileen sticker moods, emojis, and prompts."
  [{:mood :shipped      :emoji "🚀" :title "Shipped!"
    :prompt "Steampunk coral-copper crab mascot Eileen wearing riveted brass goggles and tiny top hat, launching a brass clockwork rocket with amber steam puffs, crisp sticker art"}
   {:mood :all-green    :emoji "✅" :title "All Green"
    :prompt "Steampunk coral-copper crab mascot Eileen wearing brass goggles giving a triumphant claw-up beside a glowing emerald-glass pressure gauge checkmark, crisp sticker art"}
   {:mood :bug-squashed :emoji "🐛" :title "Bug Squashed"
    :prompt "Steampunk coral-copper crab mascot Eileen wearing brass goggles holding a brass loupe magnifying glass and a tiny clockwork bug in a bell jar, smug grin, crisp sticker art"}
   {:mood :hammock      :emoji "🪑" :title "Hammock Mode"
    :prompt "Steampunk coral-copper crab mascot Eileen wearing brass goggles lounging thoughtfully in a riveted canvas hammock with a copper espresso mug and floating gears, crisp sticker art"}
   {:mood :nope         :emoji "🙅" :title "Nope"
    :prompt "Steampunk coral-copper crab mascot Eileen wearing brass goggles crossing both copper claws in a playful firm nope pose with a steam puff, crisp sticker art"}
   {:mood :spicy        :emoji "🌶️" :title "Spicy Find"
    :prompt "Steampunk coral-copper crab mascot Eileen wearing brass goggles holding a glowing amber vacuum-tube spark with wide curious eyes, crisp sticker art"}])

(defn stickers-state-path []
  (fs/path (config/home) "state" "eileen-stickers.edn"))

(defn load-mood-stickers
  "Load persisted mood -> {:kind :sticker :ref file-id :emoji ...} map."
  []
  (let [d (aio/read-edn-safe (stickers-state-path) {})]
    (if (map? d) d {})))

(defn save-mood-stickers!
  "Atomically persist mood -> sticker map under `<home>/state/eileen-stickers.edn`."
  [mood-map]
  (aio/write-private-file! (stickers-state-path) (pr-str (or mood-map {})))
  mood-map)

(defn to-sticker-image!
  "Ensure a local image conforms to Telegram static sticker spec (512x512 max
   WebP or PNG). Tries ffmpeg libwebp first; falls back to 512x512 PNG via
   ffmpeg/sips (both are natively accepted by Bot API `format: \"static\"`)."
  [in-path out-path]
  (let [ff (some-> (fs/which "ffmpeg") str)]
    (if-not ff
      {:ok? false :error "ffmpeg not found on PATH"}
      (let [webp-res (p/shell {:out :string :err :string :continue true}
                              ff "-y" "-i" (str in-path)
                              "-vf" "scale=512:512:force_original_aspect_ratio=decrease"
                              "-c:v" "libwebp" "-lossless" "1" (str out-path))]
        (if (zero? (:exit webp-res))
          {:ok? true :path (str out-path) :bytes (fs/size out-path)}
          (let [png-out (str/replace (str out-path) #"\.webp$" ".png")
                png-res (p/shell {:out :string :err :string :continue true}
                                 ff "-y" "-i" (str in-path)
                                 "-vf" "scale=512:512:force_original_aspect_ratio=decrease"
                                 png-out)]
            (if (zero? (:exit png-res))
              {:ok? true :path png-out :bytes (fs/size png-out)}
              {:ok? false :error (str/trim (str (:err png-res)))})))))))

(defn get-sticker-set
  "Fetch a Telegram sticker set by `set-name` via Bot API `getStickerSet`."
  ([telegram-cfg set-name] (get-sticker-set telegram-cfg set-name {}))
  ([telegram-cfg set-name opts]
   (let [runtime (merge delivery/default-runtime (select-keys opts [:transport :sleep-fn]))
         base (str/replace (or (:base-url telegram-cfg) "https://api.telegram.org") #"/+$" "")
         url (str base "/bot" (:token telegram-cfg) "/getStickerSet")
         resp ((:transport runtime) url {:headers {"content-type" "application/json"}
                                         :body (json/generate-string {:name set-name})
                                         :throw false})
         parsed (try (json/parse-string (:body resp) true) (catch Exception _ nil))]
     (if (and (map? parsed) (true? (:ok parsed)))
       {:ok? true :set (:result parsed)}
       {:ok? false :error (or (:description parsed) (str "HTTP " (:status resp)))}))))

(defn create-sticker-set!
  "Register a new Telegram static WebP sticker set via Bot API `createNewStickerSet`.
   `entries` is a seq of `{:mood kw :emoji str :path webp-path}`."
  ([telegram-cfg user-id set-name title entries]
   (create-sticker-set! telegram-cfg user-id set-name title entries {}))
  ([telegram-cfg user-id set-name title entries opts]
   (let [indexed (map-indexed (fn [i e] (assoc e :attach-name (str "stk_" i))) entries)
         stickers-json (json/generate-string
                        (mapv (fn [{:keys [attach-name emoji]}]
                                {:sticker (str "attach://" attach-name)
                                 :format "static"
                                 :emoji_list [(or emoji "🦀")]})
                              indexed))
         parts (into [{:name "user_id" :content (str user-id)}
                      {:name "name" :content (str set-name)}
                      {:name "title" :content (str title)}
                      {:name "stickers" :content stickers-json}]
                     (map (fn [{:keys [attach-name path]}]
                            {:name attach-name :content (io/file (str path))})
                          indexed))]
     (delivery/post-api
      telegram-cfg "createNewStickerSet"
      {:multipart parts}
      {}
      (merge delivery/default-runtime (select-keys opts [:transport :sleep-fn]))))))

(defn sync-pack-to-state!
  "Fetch live `file_id`s from `set-name` and persist them into `eileen-stickers.edn`
   mapped to `mood-order` (default `eileen-moods`)."
  ([telegram-cfg set-name] (sync-pack-to-state! telegram-cfg set-name eileen-moods {}))
  ([telegram-cfg set-name mood-specs opts]
   (let [res (get-sticker-set telegram-cfg set-name opts)]
     (if-not (:ok? res)
       res
       (let [stks (get-in res [:set :stickers])
             mapped (into {}
                          (map (fn [{:keys [mood emoji]} stk]
                                 [mood {:kind :sticker
                                        :ref (:file_id stk)
                                        :emoji emoji
                                        :set-name set-name}])
                               mood-specs stks))]
         (save-mood-stickers! mapped)
         {:ok? true :set-name set-name :count (count mapped) :moods mapped})))))
