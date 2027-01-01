(ns bb-agent.repl-session
  "Persistent managed nREPL server and sticky `clone` session manager (ADR 0122).

   Zero new dependencies: speaks native nREPL over Babashka's built-in
   `bencode.core` and auto-starts bounded per-workspace `bb nrepl-server`
   processes with `sanitized-shell-env` when no `.nrepl-port` is active.
   Sticky nREPL session IDs preserve `*1`, `*2`, `*3`, `*e`, `in-ns`, `def`s,
   and `add-tap` collectors across evaluations."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.aci :as aci]
            [bb-agent.config :as config]
            [bb-agent.tool.process :as process]
            [bencode.core :as bencode]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def ^:private max-managed-servers 4)
(def ^:private max-output-chars 16000)
(def ^:private server-boot-timeout-ms 5000)

;; canon-cwd -> {:proc Process :port int :pid long :started-ms long :last-used-ms long}
(defonce ^:private managed-servers (atom {}))

;; [port session-key] -> {:nrepl-sid string :taps-installed? bool}
(defonce ^:private nrepl-sessions (atom {}))

(defn- bound-str [s]
  (:text (aci/bounded-with-offload! (str (or s "")) max-output-chars
                                    {:tag "repl_eval"
                                     :label "...[truncated]"
                                     :strict-cap? true})))

(defn- bytes->str [v]
  (cond
    (bytes? v) (String. ^bytes v "UTF-8")
    (string? v) v
    (nil? v) nil
    :else (str v)))

(defn canon-dir
  "Resolve the effective canonical workspace used for managed REPL state."
  [cwd]
  (let [d (if (and (string? cwd) (fs/directory? cwd)) cwd (str (config/home)))]
    (try (str (fs/canonicalize d))
         (catch Exception _e (str (fs/absolutize d))))))

(defn discover-nrepl-port
  "Read `.nrepl-port` in `dir` (if present and valid integer in 1..65535)."
  [dir]
  (when (and (string? dir) (fs/directory? dir))
    (let [pf (fs/path dir ".nrepl-port")]
      (when (fs/regular-file? pf)
        (try
          (let [port (Integer/parseInt (str/trim (slurp (str pf))))]
            (when (<= 1 port 65535) port))
          (catch Exception _e nil))))))

(declare bencode-exchange!)

(def poison-error-re
  "Signatures of a POISONED server process rather than bad code from us: the
   server's own reader/SCI cannot resolve a JDK class, or it dies inside
   tools/reader/impl/inspect.clj. Deliberately narrow — a bare
   Unable to resolve symbol: is what a typo'd eval says (lowercase symbol, no
   dots), and restarting a healthy lane on every typo is a self-inflicted
   outage. A dot-qualified name whose final segment is capitalised is a Java
   class any JVM has always had."
  #"clojure/tools/reader/impl/inspect\.clj|Unable to resolve symbol: [A-Za-z0-9_.$-]*[A-Z][A-Za-z0-9_$]*")

(def ^:private refused-re
  "A refused/unreachable socket is a DEAD lane. A read timeout is NOT: nREPL
   services one op at a time, so a long eval in flight looks identical from the
   probe and must never be mistaken for a server that isn't there."
  #"(?i)connection refused|connection timed out|no route to host|network is unreachable|broken pipe|connection reset")

(defn poisoned-result?
  "True when an nREPL reply carries the poisoned-server signature."
  [res]
  (when (map? res)
    (boolean (and (not (:ok? res))
                  (some #(re-find poison-error-re (str %)) [(:error res) (:stderr res)])))))

(def ^:private quarantine-ttl-ms 120000)
(def ^:private probe-ttl-ms 30000)
(def ^:private probe-timeout-ms 1500)
(defonce ^:private port-verdicts (atom {}))
(defonce ^:private port-quarantine (atom {}))

(defn quarantine-port!
  "Refuse to pin `port` as a lane for the quarantine window. The poisoned server
   is often an orphan we do not own and cannot kill, but it must never be handed
   another repl_eval."
  ([port] (quarantine-port! port quarantine-ttl-ms))
  ([port ttl-ms]
   (when port
     (swap! port-quarantine assoc port (+ (System/currentTimeMillis) (long ttl-ms))))))

(defn quarantined?
  [port]
  (when-let [until (get @port-quarantine port)]
    (if (< (System/currentTimeMillis) until)
      true
      (do (swap! port-quarantine dissoc port) false))))

(defn probe-port!
  "Classify a .nrepl-port lane that merely EXISTS as :live, :poisoned or :dead.
   The cheapest honest probe is one eval of (+ 1 2) on an untitled session; the
   verdict is cached per port so the round-trip is never paid on every
   repl_eval. An unexplained non-poison failure stays :live — restarting on a
   verdict we cannot explain is how lanes get thrashed."
  [port]
  (let [now (System/currentTimeMillis)
        cached (get @port-verdicts port)]
    (if (and cached (< (- now (:at cached)) probe-ttl-ms))
      (:verdict cached)
      (let [res (bencode-exchange! port {"op" "eval" "code" "(+ 1 2)"} probe-timeout-ms)
            verdict (cond
                      (poisoned-result? res) :poisoned
                      (:connect-error? res) (if (re-find refused-re (str (:error res))) :dead :live)
                      :else :live)
            verdict (if (= :poisoned verdict) (do (quarantine-port! port) verdict) verdict)]
        (swap! port-verdicts assoc port {:at now :verdict verdict})
        verdict))))

(defn- lane-trusted?
  "A number in .nrepl-port earns trust only when it answers. With auto-start?
   false (pure diagnostics) the quarantine still applies, but no probe is paid."
  [port auto-start?]
  (and (integer? port)
       (not (quarantined? port))
       (or (not auto-start?) (= :live (probe-port! port)))))

(defn reset-lane-cache!
  "Ops/test seam: forget probe verdicts and quarantine (whole cache, or one port)."
  ([] (reset! port-verdicts {}) (reset! port-quarantine {}))
  ([port] (swap! port-verdicts dissoc port) (swap! port-quarantine dissoc port)))

(defn- destroy-server-entry! [{:keys [proc port]}]
  (when port
    (swap! nrepl-sessions (fn [m] (into {} (remove (fn [[[p _] _]] (= p port)) m)))))
  (when proc
    (try
      (p/destroy-tree proc)
      (deref proc 300 nil)
      (catch Exception e
        (binding [*out* *err*]
          (println "[repl-session] destroy server failed:" (.getMessage e)))))))

(defn stop-server!
  "Stop and remove any managed nREPL server for `cwd`."
  [cwd]
  (let [k (canon-dir cwd)
        entry (get @managed-servers k)]
    (when entry
      (swap! managed-servers dissoc k)
      (destroy-server-entry! entry)
      true)))

(defn stop-all-servers!
  "Stop all managed nREPL servers and clear session state."
  []
  (let [entries (vals @managed-servers)]
    (reset! managed-servers {})
    (reset! nrepl-sessions {})
    (doseq [e entries] (destroy-server-entry! e))
    (count entries)))

(defonce shutdown-hook-registered
  (do (.addShutdownHook (Runtime/getRuntime)
                        (Thread. ^Runnable (fn [] (stop-all-servers!))))
      true))

(defn- evict-lru-if-full! []
  (let [cur @managed-servers]
    (when (>= (count cur) max-managed-servers)
      (when-let [[oldest-k oldest-v] (first (sort-by (comp :last-used-ms val) cur))]
        (swap! managed-servers dissoc oldest-k)
        (destroy-server-entry! oldest-v)))))

(defn- drain-stream-async! [^java.io.InputStream in]
  (when in
    (future
      (try
        (let [buf (byte-array 4096)]
          (loop [] (when (pos? (.read in buf)) (recur))))
        (catch Exception _e nil)
        (finally (try (.close in) (catch Exception _e nil)))))))

(defn- read-bound-port [proc]
  (let [fut (future
              (try
                (let [rdr (io/reader (:out proc))]
                  (loop [tries 0]
                    (when (< tries 20)
                      (when-let [line (.readLine rdr)]
                        (if-let [m (re-find #":(\d+)" line)]
                          (parse-long (second m))
                          (recur (inc tries)))))))
                (catch Exception _e nil)))
        port (deref fut server-boot-timeout-ms ::timeout)]
    (if (= ::timeout port)
      (do (future-cancel fut) nil)
      (do
        ;; Drain remaining stdout/stderr so OS pipe buffers never fill & deadlock nREPL
        (drain-stream-async! (:out proc))
        (drain-stream-async! (:err proc))
        port))))

(defonce ^:private start-server-lock (Object.))

(defn start-managed-server!
  "Start a managed `bb nrepl-server 127.0.0.1:0` for `cwd` with sanitized env.
   Serialized per process so concurrent callers never leak duplicate servers."
  [cwd]
  (locking start-server-lock
    (let [k (canon-dir cwd)
          existing (get @managed-servers k)]
      (if (and existing (some-> (:proc existing) :proc (.isAlive)))
        (do
          (swap! managed-servers assoc-in [k :last-used-ms] (System/currentTimeMillis))
          {:port (:port existing) :managed? true :pid (:pid existing) :cwd k})
        (do
          (evict-lru-if-full!)
          (let [proc (p/process ["bb" "nrepl-server" "127.0.0.1:0"]
                                {:dir k
                                 :in ""
                                 :out :stream
                                 :err :stream
                                 :env (process/sanitized-shell-env (System/getenv))})
                port (read-bound-port proc)]
            (if (and (integer? port) (pos? port))
              (let [now (System/currentTimeMillis)
                    pid (try (some-> proc :proc (.pid)) (catch Exception _e nil))
                    entry {:proc proc :port port :pid pid :started-ms now :last-used-ms now :cwd k}]
                (swap! managed-servers assoc k entry)
                {:port port :managed? true :pid pid :cwd k})
              (do
                (destroy-server-entry! {:proc proc})
                nil))))))))

(defn ensure-port!
  "Resolve an active nREPL port for `cwd`: explicit `:nrepl-port`, a
   PROBE-VERIFIED reachable `.nrepl-port`, existing managed server, or an
   auto-started managed server. A `.nrepl-port` that merely exists is no longer
   pinned: a live-but-poisoned server used to capture every repl_eval in this
   process for its whole lifetime."
  [cwd {:keys [nrepl-port auto-start?] :or {auto-start? true}}]
  (let [k (canon-dir cwd)]
    (cond
      (and (integer? nrepl-port) (<= 1 nrepl-port 65535))
      {:port nrepl-port :managed? false :cwd k}

      :else
      (let [dot-port (discover-nrepl-port k)]
        (if (lane-trusted? dot-port auto-start?)
          {:port dot-port :managed? false :external? true :cwd k}
          (let [existing (get @managed-servers k)]
            (if (and existing
                     (some-> (:proc existing) :proc (.isAlive)))
              (do
                (swap! managed-servers assoc-in [k :last-used-ms] (System/currentTimeMillis))
                {:port (:port existing) :managed? true :pid (:pid existing) :cwd k})
              (do
                (when existing (stop-server! k))
                (when auto-start?
                  (start-managed-server! k))))))))))

(defn bencode-exchange!
  "Send one bencode nREPL request to 127.0.0.1:`port` and collect replies until `done`.
   Enforces a total monotonic wall-clock deadline across all frames."
  [port req timeout-ms]
  (let [started (System/nanoTime)
        deadline-ns (+ started (* (long (max 100 (long (or timeout-ms 10000)))) 1000000))]
    (try
      (with-open [sock (java.net.Socket.)]
        (.connect sock (java.net.InetSocketAddress. "127.0.0.1" (int port)) 2000)
        (.setSoTimeout sock (int (max 100 (long (or timeout-ms 10000)))))
        (let [in (java.io.PushbackInputStream. (.getInputStream sock))
              out (.getOutputStream sock)]
          (bencode/write-bencode out req)
          (.flush out)
          (loop [stdout [] stderr [] val nil ret-ns nil err nil new-sid nil all-st #{}]
            (let [rem-ms (long (/ (- deadline-ns (System/nanoTime)) 1000000))]
              (when (<= rem-ms 0)
                (throw (java.net.SocketTimeoutException. (str "nREPL total deadline exceeded (" timeout-ms "ms)"))))
              (.setSoTimeout sock (int (max 1 rem-ms))))
            (let [msg (bencode/read-bencode in)
                  out-s (bytes->str (get msg "out"))
                  err-s (bytes->str (get msg "err"))
                  val-s (bytes->str (get msg "value"))
                  ns-s (bytes->str (get msg "ns"))
                  ex-s (bytes->str (get msg "ex"))
                  nsid (bytes->str (get msg "new-session"))
                  statuses (set (map bytes->str (get msg "status")))
                  stdout' (if out-s (conj stdout out-s) stdout)
                  stderr' (if err-s (conj stderr err-s) stderr)
                  val' (or val-s val)
                  ret-ns' (or ns-s ret-ns)
                  err' (or ex-s err)
                  new-sid' (or nsid new-sid)
                  all-st' (into all-st statuses)
                  err-msg (cond
                            (re-find #"\S" (str ex-s)) ex-s
                            (re-find #"\S" (str err)) err
                            (contains? all-st' "error") "nREPL reported an error with no message"
                            :else nil)]
              (if (contains? statuses "done")
                (let [ms (long (/ (- (System/nanoTime) started) 1000000))]
                  {:ok? (nil? err')
                   :mode :nrepl
                   :port port
                   :ms ms
                   :ns ret-ns'
                   :value (when (some? val') (bound-str val'))
                   :stdout (bound-str (apply str stdout'))
                   :stderr (bound-str (apply str stderr'))
                   :error (when err'
                            (bound-str (str err-msg (when (seq stderr') (str ": " (apply str stderr'))))))
                   :new-session new-sid'
                   :statuses all-st'})
                (recur stdout' stderr' val' ret-ns' err' new-sid' all-st'))))))
      (catch Exception e
        {:ok? false
         :mode :nrepl
         :port port
         :connect-error? true
         :error (or (ex-message e) (.getName (class e)))}))))

(defn ensure-session-id!
  "Return sticky nREPL `session` UUID for `[port session-key]`, cloning if needed."
  [port session-key timeout-ms]
  (let [sk [port (or session-key "default")]]
    (or (:nrepl-sid (get @nrepl-sessions sk))
        (let [res (bencode-exchange! port {"op" "clone"} (min 3000 timeout-ms))]
          (when-let [sid (:new-session res)]
            (swap! nrepl-sessions assoc sk {:nrepl-sid sid :taps-installed? false})
            sid)))))

(defn mark-taps-installed! [port session-key]
  (swap! nrepl-sessions assoc-in [[port (or session-key "default")] :taps-installed?] true))

(defn taps-installed? [port session-key]
  (boolean (get-in @nrepl-sessions [[port (or session-key "default")] :taps-installed?])))

(defn eval-in-session!
  "Evaluate `code` inside a sticky nREPL session for `[cwd session-id]`.
   Automatically retries once with a freshly cloned session if the server reports
   `unknown-session`."
  [{:keys [code ns cwd session-id timeout-ms nrepl-port auto-start?]
    :or {timeout-ms 10000 auto-start? true}}]
  (if-let [{:keys [port managed? external?]} (ensure-port! cwd {:nrepl-port nrepl-port :auto-start? auto-start?})]
    (let [skey (or session-id "default")
          run-once (fn [sid]
                     (let [req (cond-> {"op" "eval" "code" code}
                                 sid (assoc "session" sid)
                                 (and (string? ns) (not (str/blank? ns))) (assoc "ns" ns))]
                       (bencode-exchange! port req timeout-ms)))
          sid (when (or managed? (some? session-id))
                (ensure-session-id! port skey timeout-ms))
          res (run-once sid)
          res' (if (contains? (:statuses res) "unknown-session")
                 (do
                   (swap! nrepl-sessions dissoc [port skey])
                   (run-once (ensure-session-id! port skey timeout-ms)))
                 res)
          final-sid (:nrepl-sid (get @nrepl-sessions [port skey]))
          poisoned (poisoned-result? res')]
      (cond
        ;; A poisoned server answers NOTHING for the rest of its life, so the
        ;; retry is worth a boot. It runs with :auto-start? false, which is what
        ;; makes a restart loop mechanically impossible rather than merely
        ;; unlikely: this branch cannot re-open the recursive call.
        (and poisoned auto-start?)
        (do
          (quarantine-port! port)
          (stop-server! cwd)
          (if-let [m (start-managed-server! cwd)]
            (let [retry (eval-in-session! {:code code :ns ns :cwd cwd :session-id session-id
                                           :timeout-ms timeout-ms :nrepl-port (:port m)
                                           :auto-start? false})]
              (if (:ok? retry)
                (assoc retry :repl/healed? true :repl/poisoned-port port)
                (assoc res' :repl/heal-failed? true)))
            (assoc res' :repl/heal-failed? true)))

        (and external? (:connect-error? res') auto-start?)
        (if-let [m (start-managed-server! cwd)]
          (eval-in-session! {:code code :ns ns :cwd cwd :session-id session-id
                             :timeout-ms timeout-ms :nrepl-port (:port m) :auto-start? false})
          res')

        :else
        (-> res'
            (dissoc :new-session :statuses)
            (assoc :managed? managed?
                   :nrepl/session final-sid
                   :ns (or (:ns res') ns "user")
                   :value (or (:value res') "nil")))))
    {:ok? false :mode :nrepl :connect-error? true
     :error "No active nREPL server available"}))

(defn restart-server!
  "Stop any managed server for `cwd` and start a clean replacement."
  [cwd]
  (stop-server! cwd)
  (start-managed-server! cwd))

(defn active-port-for
  "Return the currently active nREPL port for `cwd` without starting a new server."
  [cwd]
  (some-> (ensure-port! cwd {:auto-start? false}) :port))

(defn session-status
  "Diagnostic status map for the nREPL server & sticky session backing `[cwd session-id]`."
  [cwd session-id]
  (let [k (canon-dir cwd)
        info (ensure-port! k {:auto-start? false})
        port (:port info)
        sess (when port (get @nrepl-sessions [port (or session-id "default")]))]
    {:cwd k
     :active? (boolean port)
     :port port
     :managed? (boolean (:managed? info))
     :pid (:pid info)
     :nrepl/session (:nrepl-sid sess)
     :taps-installed? (boolean (:taps-installed? sess))
     :managed-servers (count @managed-servers)}))
