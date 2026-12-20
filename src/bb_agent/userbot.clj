(ns bb-agent.userbot
  "Embedded single-binary Telegram MTProto Userbot control plane (ADR 0139).
   Talks to the bundled `theseus-tg-userbot` Rust/grammers sidecar via strict
   JSON-over-stdout with:
   - Self-extracting classpath resource resolution (ships inside ONE `theseus` binary)
   - Mechanical FileChannel/.tryLock session lock (prevents AUTH_KEY_DUPLICATED)
   - 3-tier safety classification (:read / :mutate / :destructive)
   - Credential shape validation, 0600 storage, and automatic secret redaction."
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [bb-agent.atomic-io :as aio]
            [bb-agent.config :as config]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.io RandomAccessFile]
           [java.security MessageDigest]))

(def ^:private read-actions
  #{"whoami" "dialogs" "topics" "history" "search" "download"})

(def ^:private mutate-actions
  #{"upload" "upload-video" "send" "topic_split" "create_channel" "invite_link" "promote_admin" "login"})

(def ^:private destructive-actions
  #{"delete_channel" "delete_messages"})

(defn action-tier
  "Classify a userbot action into :read, :mutate, :destructive, or :unknown."
  [action]
  (let [a (some-> action str str/trim str/lower-case)]
    (cond
      (contains? read-actions a) :read
      (contains? mutate-actions a) :mutate
      (contains? destructive-actions a) :destructive
      :else :unknown)))

(defn validate-creds
  "Validate Telegram MTProto credentials by shape without echoing secrets."
  [{:keys [api-id api-hash phone]}]
  (let [id-str (str/trim (str (or api-id "")))
        hash-str (str/trim (str (or api-hash "")))
        phone-str (str/trim (str (or phone "")))
        errors (cond-> {}
                 (not (re-matches #"^\d+$" id-str))
                 (assoc :api-id "must be pure digits")
                 (not (re-matches #"^[0-9a-fA-F]{32}$" hash-str))
                 (assoc :api-hash "must be exactly 32 hex chars")
                 (not (re-matches #"^\+\d{10,15}$" phone-str))
                 (assoc :phone "must start with '+' followed by 10-15 digits"))]
    (if (empty? errors)
      {:ok? true
       :creds {:api-id (parse-long id-str)
               :api-hash hash-str
               :phone phone-str}}
      {:ok? false :errors errors})))

(defn redact-secrets
  "Scrub sensitive credential values from any error or log string."
  [s {:keys [api-hash password]}]
  (reduce (fn [acc secret]
            (if (and (string? secret) (not (str/blank? secret)))
              (str/replace acc secret "[REDACTED]")
              acc))
          (str (or s ""))
          [api-hash password]))

(defn userbot-dir []
  (str (fs/path (config/home) "state" "userbot")))

(defn default-session-path []
  (str (fs/path (userbot-dir) "session.sqlite")))

(defn default-creds-path []
  (str (fs/path (userbot-dir) "creds.toml")))

(defn write-creds!
  "Persist validated MTProto creds as a 0600 TOML file under state/userbot/."
  [creds]
  (let [v (validate-creds creds)]
    (if-not (:ok? v)
      v
      (let [{:keys [api-id api-hash phone]} (:creds v)
            path (default-creds-path)
            body (str "[channels.telegram.userbot]\n"
                      "api_id = " api-id "\n"
                      "api_hash = \"" api-hash "\"\n"
                      "phone = \"" phone "\"\n")]
        (aio/write-private-file! path body)
        {:ok? true :path path}))))

(defn import-session!
  "Import an existing grammers SqliteSession (e.g. from OpenCrabs) into
   <home>/state/userbot/session.sqlite with 0600 permissions. Idempotent
   unless :overwrite? is true."
  ([src-path] (import-session! src-path {}))
  ([src-path {:keys [overwrite?]}]
   (let [src (str src-path)
         dst (default-session-path)]
     (cond
       (not (fs/regular-file? src))
       {:ok? false :error (str "source session not found: " src)}

       (and (fs/exists? dst) (not overwrite?))
       {:ok? true :imported? false :path dst :note "session already exists"}

       :else
       (do
         (fs/create-dirs (fs/parent dst))
         (fs/copy src dst {:replace-existing true})
         (try (fs/set-posix-file-permissions dst "rw-------")
              (catch Exception e
                (binding [*out* *err*]
                  (println (str "userbot chmod 600 warning: " (.getMessage e))))))
         {:ok? true :imported? true :path dst})))))

(defn- sha256-hex [^bytes bs]
  (let [md (MessageDigest/getInstance "SHA-256")]
    (.update md bs)
    (apply str (map #(format "%02x" (bit-and % 0xff)) (.digest md)))))

(defn- extract-embedded-binary!
  "If `bin/theseus-tg-userbot` is embedded in the standalone app archive,
   extract it once (cached by SHA-256) into <home>/state/bin/."
  []
  (when-let [res (io/resource "bin/theseus-tg-userbot")]
    (let [bytes (with-open [in (.openStream res)] (.readAllBytes in))
          tag (subs (sha256-hex bytes) 0 12)
          bin-dir (str (fs/path (config/home) "state" "bin"))
          target (str (fs/path bin-dir (str "theseus-tg-userbot-" tag)))]
      (when-not (fs/executable? target)
        (fs/create-dirs bin-dir)
        (let [tmp (str target ".tmp-" (System/nanoTime))]
          (with-open [out (io/output-stream tmp)]
            (.write out bytes))
          (fs/set-posix-file-permissions tmp "rwx------")
          (fs/move tmp target {:replace-existing true :atomic-move true})))
      target)))

(defn resolve-binary!
  "Locate the `theseus-tg-userbot` executable: explicit cfg/env -> embedded
   app-archive resource -> ~/.local/bin -> dev target/release."
  [cfg]
  (let [home-usr (System/getProperty "user.home")
        candidates (concat
                    (keep identity
                          [(:userbot/bin cfg)
                           (System/getenv "THESEUS_USERBOT_BIN")])
                    (when-let [extracted (extract-embedded-binary!)]
                      [extracted])
                    [(str (fs/path home-usr ".local" "bin" "theseus-tg-userbot"))
                     (str (fs/path "ops" "tg-userbot" "target" "release" "theseus-tg-userbot"))])]
    (first (filter #(and (string? %) (fs/executable? %)) candidates))))

(defn with-session-lock
  "Acquire an exclusive non-blocking FileChannel lock on `<session-path>.lock`
   so two processes (or threads) never open the same MTProto auth_key concurrently.
   Closing the FileChannel via `with-open` deterministically releases the lock."
  [session-path f]
  (let [lock-path (str session-path ".lock")
        busy {:ok? false
              :lock-busy? true
              :error "Another userbot operation holds the session lock (preventing AUTH_KEY_DUPLICATED). Retry shortly."}]
    (fs/create-dirs (fs/parent lock-path))
    (with-open [raf (RandomAccessFile. lock-path "rw")
                ch (.getChannel raf)]
      (let [fl (try (.tryLock ch)
                    (catch Exception e
                      (if (str/includes? (.getName (class e)) "OverlappingFileLock")
                        nil
                        (throw e))))]
        (if fl
          (f)
          busy)))))

(defn- build-argv [bin session-path {:keys [action chat query msg_id file_path out_path caption text limit topic_id
                                       width height duration]}]
  ;; Separate subcommands ensure older sidecars reject topic writes rather than
  ;; interpreting them as chat-wide writes to General.
  (let [base [bin "--session" session-path (if topic_id (str action "-to-topic") action)]
        destination (cond-> (conj base (str chat)) topic_id (conj (str topic_id)))]
    (case action
      "whoami" base
      "dialogs" (cond-> base limit (conj (str limit)))
      "topics" (cond-> destination limit (conj (str limit)))
      "history" (cond-> destination limit (conj (str limit)))
      "search" (cond-> (conj destination (str query)) limit (conj (str limit)))
      "download" (conj destination (str msg_id) (str out_path))
      "upload" (cond-> (conj destination (str file_path))
                 (not (str/blank? (str caption))) (conj (str caption)))
      "upload-video" (conj destination (str file_path) (str width) (str height)
                           (str (double duration)) (str caption))
      "send" (conj destination (str text))
      "login" base
      base)))

(defn- video-args-valid? [{:keys [chat topic_id file_path width height duration]}]
  (and (integer? chat) (neg? chat)
       (integer? topic_id) (<= 2 topic_id Integer/MAX_VALUE)
       (string? file_path) (str/ends-with? file_path ".mp4")
       (pos-int? width) (<= width 4096)
       (pos-int? height) (<= height 4096)
       (number? duration) (< 0 (double duration) 86400)))

(defn upload-video-timeout-ms
  "Pure/bounded upload timeout scaled by local file size so a hung MTProto
   socket on a 20 MB TikTok fails in ~2 min instead of freezing the single-worker
   queue for 15 min. Floor 90s, cap 900s (15 min)."
  [file-path]
  (if (and (string? file-path) (fs/regular-file? file-path))
    (let [mb (/ (double (fs/size file-path)) 1048576.0)]
      (long (min 900000 (max 90000 (+ 45000.0 (* 4000.0 mb))))))
    180000))

(defn- run-sidecar! [argv extra-env action file-path]
  (let [opts {:out :string :err :string :extra-env extra-env}]
    (if (= "upload-video" action)
      (let [timeout-ms (upload-video-timeout-ms file-path)
            p (apply proc/process (assoc opts :in :close :shutdown proc/destroy-tree) argv)]
        (try
          (deref p timeout-ms {:exit 124 :out "" :err (str "Video upload timed out after " (quot timeout-ms 1000) "s")})
          (finally
            (when (.isAlive (:proc p)) (proc/destroy-tree p)))))
      (apply proc/shell (assoc opts :continue true) argv))))

(defn run-userbot-tool
  "Execute a Telegram MTProto userbot action behind 3-tier safety gating,
   mechanical FileChannel locking, and strict JSON parsing."
  [args cfg]
  (let [norm-args (into {} (map (fn [[k v]] [(keyword (name k)) v]) (or args {})))
        action (some-> (:action norm-args) str str/trim str/lower-case)
        tier (action-tier action)
        topic-id (:topic_id norm-args)
        op-approved? (true? (:userbot/operator-approved? cfg))
        confirm-dest? (true? (or (:confirm_destructive norm-args)
                                 (:confirm-destructive? norm-args)))]
    (cond
      (= :unknown tier)
      {:status :error
       :tool/name "tg_userbot"
       :error/message (str "Unknown userbot action: " (pr-str action))}

      (and (= :mutate tier) (not op-approved?))
      {:status :error
       :tool/name "tg_userbot"
       :approval-required? true
       :error/message (str "Mutating userbot action `" action "` requires operator approval.")}

      (and (= :destructive tier) (not (and op-approved? confirm-dest?)))
      {:status :error
       :tool/name "tg_userbot"
       :destructive-confirm-required? true
       :error/message (str "Destructive userbot action `" action "` requires operator approval AND confirm_destructive=true.")}

      (and (contains? norm-args :topic_id)
           (not (and (#{"upload" "upload-video" "send"} action)
                     (integer? topic-id)
                     (<= 2 topic-id Integer/MAX_VALUE))))
      {:status :error
       :tool/name "tg_userbot"
       :error/message "topic_id must be an integer from 2 to 2147483647 and is only supported for upload, upload-video, or send."}

      (and (= "upload-video" action) (not (video-args-valid? norm-args)))
      {:status :error :tool/name "tg_userbot"
       :error/message "upload-video requires a numeric group ID, forum topic ID, MP4 path, and positive dimensions and duration."}

      (= "import_session" action)
      (let [src (or (:source norm-args)
                    (str (fs/path (System/getProperty "user.home")
                                  ".opencrabs" "projects" "tg-userbot-spike" "userbot.session")))
            res (import-session! src {:overwrite? (true? (:overwrite norm-args))})]
        (if (:ok? res)
          {:status :ok :tool/name "tg_userbot" :data res}
          {:status :error :tool/name "tg_userbot" :error/message (:error res)}))

      :else
      (if-let [bin (resolve-binary! cfg)]
        (let [session-path (or (:userbot/session cfg) (default-session-path))
              argv (build-argv bin session-path (assoc norm-args :action action))
              extra-env (cond-> {}
                          (:userbot/config cfg) (assoc "THESEUS_USERBOT_CONFIG" (:userbot/config cfg)))
              locked (with-session-lock
                       session-path
                       (fn []
                         (let [res (run-sidecar! argv extra-env action (:file_path norm-args))
                               out (str/trim (str (:out res)))]
                           (try
                             (let [parsed (json/parse-string out true)]
                               (if (and (map? parsed) (true? (:ok parsed)))
                                 {:status :ok :tool/name "tg_userbot" :data parsed}
                                 {:status :error
                                  :tool/name "tg_userbot"
                                  :error/message (redact-secrets
                                                  (or (:error parsed) (str/trim (str (:err res))) "userbot command failed")
                                                  (:userbot/secrets cfg))}))
                             (catch Exception _
                               {:status :error
                                :tool/name "tg_userbot"
                                :error/message (str "Malformed JSON from userbot sidecar (exit "
                                                    (:exit res) "): "
                                                    (subs out 0 (min 200 (count out))))})))))]
          (if (:lock-busy? locked)
            {:status :error :tool/name "tg_userbot" :lock-busy? true :error/message (:error locked)}
            locked))
        {:status :error
         :tool/name "tg_userbot"
         :error/message "theseus-tg-userbot binary not found (run `cd ops/tg-userbot && cargo build --release` or use standalone `theseus` binary)."}))))

(defn- cli-topic-write [action [chat topic-id payload caption]]
  (let [topic-id (when topic-id (parse-long topic-id))
        args {:action action :chat chat :topic_id topic-id}]
    (case action
      "upload" (assoc args :file_path payload :caption caption)
      "send" (assoc args :text payload))))

(defn -main
  "CLI entrypoint for `bb userbot`. For forum writes, use `upload-to-topic <chat> <topic_id> <file_path> [caption]` or `send-to-topic <chat> <topic_id> <text>`."
  [& args]
  (let [[cmd & rest-args] args]
    (case cmd
      "import-session"
      (let [src (or (first rest-args)
                    (str (fs/path (System/getProperty "user.home")
                                  ".opencrabs" "projects" "tg-userbot-spike" "userbot.session")))
            res (import-session! src)]
        (println (json/generate-string res))
        (when-not (:ok? res) (System/exit 1)))
      (let [parsed (case cmd
                     "whoami" {:action "whoami"}
                     "dialogs" {:action "dialogs" :limit (first rest-args)}
                     "topics" {:action "topics" :chat (first rest-args) :limit (second rest-args)}
                     "history" {:action "history" :chat (first rest-args) :limit (second rest-args)}
                     "search" {:action "search" :chat (first rest-args) :query (second rest-args) :limit (nth rest-args 2 nil)}
                     "download" {:action "download" :chat (first rest-args) :msg_id (second rest-args) :out_path (nth rest-args 2 nil)}
                     "upload" {:action "upload" :chat (first rest-args) :file_path (second rest-args) :caption (nth rest-args 2 nil)}
                     "send" {:action "send" :chat (first rest-args) :text (second rest-args)}
                     "upload-to-topic" (cli-topic-write "upload" rest-args)
                     "send-to-topic" (cli-topic-write "send" rest-args)
                     {:action (or cmd "whoami")})
            res (run-userbot-tool parsed {:userbot/operator-approved? true})]
        (println (json/generate-string res))
        (when-not (= :ok (:status res)) (System/exit 1))))))
