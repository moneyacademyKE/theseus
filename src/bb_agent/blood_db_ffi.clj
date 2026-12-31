(ns bb-agent.blood-db-ffi
  "In-process Babashka FFI adapter over `libblooddb.dylib` (`babashka.ffi`).

  Calls `blooddb_open`, `blooddb_handle_exec`, `blooddb_close`, and
  `blooddb_exec` directly in-process with zero subprocess overhead.
  Falls back transparently to `bb-agent.blood-db/run-cmd!` (`:engine :cli`)
  when the shared library is missing or fails to load."
  (:require [babashka.ffi :as ffi]
            [babashka.fs :as fs]
            [bb-agent.blood-db :as bdb]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def default-lib "/Users/moe/.local/lib/libblooddb.dylib")
(def default-capacity 65536)
(def ^:private control-capacity 4096)

(def ^:private read-only-cmds
  #{"get" "get-many" "scan" "search" "context" "verify"
    "history" "diff" "blame" "search-diff" "bisect" "eval" "review"})

(def ^:private list-subcmd-parents #{"snapshot" "branch" "edge"})

(defn- non-blank [x]
  (when (and (string? x) (not (str/blank? x))) x))

(defn resolve-lib
  "Precedence: (:lib opts) > $BLOODDB_LIB > default-lib."
  ([] (resolve-lib {} (System/getenv)))
  ([opts] (resolve-lib opts (System/getenv)))
  ([opts env]
   (or (non-blank (:lib opts))
       (non-blank (get env "BLOODDB_LIB"))
       default-lib)))

(defn available?
  "True when the resolved `libblooddb` shared library exists on disk."
  ([] (available? {}))
  ([opts]
   (let [path (resolve-lib opts)]
     (boolean (and (non-blank path) (fs/regular-file? path))))))

(def ^:private lib-cache* (atom {}))

(defn- load-bindings! [lib-path]
  (or (get @lib-cache* lib-path)
      (let [lib (ffi/load-library lib-path)
            b {:lib lib
               :path lib-path
               :enter (ffi/cfn lib "blood_thread_enter" [] :int32)
               :leave (ffi/cfn lib "blood_thread_leave" [] :void)
               :trap (ffi/cfn lib "blood_last_trap_code" [] :int32)
               :exec (ffi/cfn lib "blooddb_exec"
                              [:pointer :uint64 :pointer :uint64 :uint32 :pointer :uint64]
                              :uint64)
               :open (ffi/cfn lib "blooddb_open"
                              [:pointer :uint64 :uint32 :pointer :uint64]
                              :uint64)
               :handle-exec (ffi/cfn lib "blooddb_handle_exec"
                                     [:uint64 :pointer :uint64 :pointer :uint64 :pointer :uint64]
                                     :uint64)
               :close (ffi/cfn lib "blooddb_close" [:uint64 :pointer :uint64] :uint64)}]
        (swap! lib-cache* assoc lib-path b)
        b)))

(defn- try-bindings [opts]
  (let [path (resolve-lib opts)]
    (when (and (non-blank path) (fs/regular-file? path))
      (try (load-bindings! path) (catch Throwable _ nil)))))

(defn- invoke-native! [{:keys [enter leave trap]} call-fn]
  (when-not (zero? (enter))
    (throw (ex-info "Unable to register thread with Blood runtime" {:error :thread-enter-failed})))
  (try
    (let [rc (call-fn)
          code (trap)]
      (when-not (zero? code)
        (throw (ex-info (str "Blood runtime trap " code) {:error :runtime-trap :trap code})))
      rc)
    (finally (leave))))

(defn- unpack-rc [rc]
  [(unsigned-bit-shift-right rc 32) (bit-and rc 0xffffffff)])

(defn- read-utf8 [ptr n]
  (if (pos? n) (String. ^bytes (ffi/read-array ptr :byte n) "UTF-8") ""))

(defn- alloc-bytes [arena ^bytes bs]
  (let [n (alength bs)
        ptr (ffi/alloc arena (max 1 n))]
    (when (pos? n) (ffi/write-array ptr :byte bs))
    [ptr n]))

(defn- read-only-argv? [argv]
  (loop [xs (seq argv)]
    (when xs
      (let [x (str (first xs))]
        (cond
          (str/starts-with? x "--") (recur (nnext xs))
          (contains? read-only-cmds x) true
          (contains? list-subcmd-parents x) (= "list" (some-> (nth xs 2 nil) str))
          :else false)))))

(defn- parse-err-text [raw]
  (let [parsed (bdb/parse-output raw)]
    (if (and (map? parsed) (map? (:error parsed)))
      (str (get-in parsed [:error :code]) ": " (get-in parsed [:error :message]))
      raw)))

(defn- decode-result [status size cap out-ptr {:keys [ndjson? lib-path handle]}]
  (let [raw (read-utf8 out-ptr (min size cap))
        ok? (zero? status)]
    (cond-> {:ok? ok?
             :exit status
             :out (if ok? raw "")
             :data (when ok? (if ndjson? (bdb/parse-ndjson raw) (bdb/parse-output raw)))
             :err (if ok? "" (parse-err-text raw))
             :lib lib-path
             :engine :ffi}
      handle (assoc :handle handle))))

(defn- run-buffered-call!
  [bindings argv {:keys [in capacity retry-on-overflow? ndjson? handle]} call-once]
  (let [argv-bytes (.getBytes (json/generate-string (mapv str argv)) "UTF-8")
        in-bytes (.getBytes (str (or in "")) "UTF-8")
        init-cap (long (or capacity default-capacity))
        retry? (if (some? retry-on-overflow?) retry-on-overflow? (read-only-argv? argv))]
    (loop [cap init-cap attempts 0]
      (let [res (with-open [arena (ffi/confined-arena)]
                  (let [[argv-ptr argv-len] (alloc-bytes arena argv-bytes)
                        [in-ptr in-len] (alloc-bytes arena in-bytes)
                        out-ptr (ffi/alloc arena (max 1 cap))
                        rc (invoke-native! bindings #(call-once argv-ptr argv-len in-ptr in-len out-ptr cap))
                        [status size] (unpack-rc rc)]
                    (if (> size cap)
                      {:overflow? true :status status :size size :cap cap}
                      (decode-result status size cap out-ptr
                                     {:ndjson? ndjson? :lib-path (:path bindings) :handle handle}))))]
        (if-not (:overflow? res)
          res
          (if (and retry? (< attempts 2))
            (recur (:size res) (inc attempts))
            (cond-> {:ok? false :exit (:status res) :out "" :data nil
                     :err (str "Response too large: needed " (:size res) " bytes, buffer " (:cap res))
                     :error :response-too-large :needed-bytes (:size res)
                     :lib (:path bindings) :engine :ffi}
              handle (assoc :handle handle))))))))

(defn open-session!
  "Open a reusable native BloodDB handle for `db-path`."
  ([db-path] (open-session! db-path {}))
  ([db-path {:keys [buffered? lock-timeout-ms] :or {buffered? false} :as opts}]
   (let [lib-path (resolve-lib opts)]
     (if-let [bindings (try-bindings opts)]
       (with-open [arena (ffi/confined-arena)]
         (let [[path-ptr path-len] (alloc-bytes arena (.getBytes (str db-path) "UTF-8"))
               out-ptr (ffi/alloc arena control-capacity)
               rc (invoke-native! bindings
                                  #((:open bindings) path-ptr path-len (if buffered? 1 0) out-ptr control-capacity))
               [status val] (unpack-rc rc)]
           (if (zero? status)
             {:ok? true :handle val :db-path (str db-path) :buffered? (boolean buffered?)
              :lock-timeout-ms lock-timeout-ms :lib lib-path :engine :ffi
              :bindings bindings :state (atom {:handle val :closed? false}) :lock (Object.)}
             {:ok? false :exit status :out "" :data nil
              :err (parse-err-text (read-utf8 out-ptr (min val control-capacity)))
              :lib lib-path :engine :ffi})))
       {:ok? false :exit -1 :out "" :data nil
        :err (str "libblooddb unavailable: " lib-path)
        :error :lib-missing :lib lib-path :engine :ffi}))))

(defn exec-session!
  "Execute `argv` against an open native BloodDB session handle."
  ([session argv] (exec-session! session argv {}))
  ([{:keys [bindings state lock lock-timeout-ms lib]} argv opts]
   (locking lock
     (let [{:keys [handle closed?]} @state]
       (if (or closed? (not (pos? (long (or handle 0)))))
         {:ok? false :exit 2 :out "" :data nil
          :err "Session is closed" :error :session-closed :lib lib :engine :ffi}
         (let [lt (or (:lock-timeout-ms opts) lock-timeout-ms)
               full-argv (if (and lt (not= "--lock-timeout-ms" (first argv)))
                           (into ["--lock-timeout-ms" (str lt)] argv)
                           (vec argv))]
           (run-buffered-call!
            bindings full-argv (assoc opts :handle handle)
            (fn [ap al ip il op cap]
              ((:handle-exec bindings) handle ap al ip il op cap)))))))))

(defn close-session!
  "Idempotently close an open native BloodDB session handle."
  [{:keys [bindings state lock lib]}]
  (if-not (and state lock bindings)
    {:ok? true :exit 0 :err "" :lib lib :engine :ffi}
    (locking lock
      (let [{:keys [handle closed?]} @state]
        (if (or closed? (not (pos? (long (or handle 0)))))
          {:ok? true :exit 0 :err "" :lib lib :engine :ffi}
          (do
            (reset! state {:handle 0 :closed? true})
            (with-open [arena (ffi/confined-arena)]
              (let [out-ptr (ffi/alloc arena control-capacity)
                    rc (invoke-native! bindings #((:close bindings) handle out-ptr control-capacity))
                    [status size] (unpack-rc rc)]
                {:ok? (zero? status) :exit status
                 :err (if (zero? status) "" (parse-err-text (read-utf8 out-ptr (min size control-capacity))))
                 :lib lib :engine :ffi}))))))))

(defn with-session
  "Open a native BloodDB session for `db-path`, invoke `(f session)`, and close on exit."
  ([db-path f] (with-session db-path {} f))
  ([db-path opts f]
   (let [sess (open-session! db-path opts)]
     (try
       (f sess)
       (finally
         (when (:ok? sess) (close-session! sess)))))))

(defn exec!
  "Execute `argv` in-process via `libblooddb` FFI (`:engine :ffi`), falling back
  cleanly to `bb-agent.blood-db/run-cmd!` (`:engine :cli`) if unavailable."
  ([argv] (exec! argv {}))
  ([argv {:keys [buffered?] :or {buffered? false} :as opts}]
   (if-let [bindings (try-bindings opts)]
     (run-buffered-call!
      bindings argv opts
      (fn [ap al ip il op cap]
        ((:exec bindings) ap al ip il (if buffered? 1 0) op cap)))
     (assoc (bdb/run-cmd! argv opts) :engine :cli))))
