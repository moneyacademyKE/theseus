(ns bb-agent.blood-marrow-nrepl
  "Zero-dependency bencode-over-TCP nREPL server backed by persistent
   `bloodunison marrow --json` subprocesses (one subprocess per nREPL session).

   Uses Babashka's built-in `bencode.core`, `cheshire.core`, `babashka.process`,
   and `java.net.ServerSocket` with zero external dependencies."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.blood-marrow :as marrow]
            [bencode.core :as bencode]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.io BufferedReader BufferedWriter EOFException InputStream OutputStreamWriter PushbackInputStream]
           [java.net InetAddress ServerSocket Socket SocketException]
           [java.nio.charset StandardCharsets]
           [java.util UUID]))

(def ^:private default-marrow-version "0.2.8")

(def ^:private builtin-completions
  ["define" "lam" "let" "if" "require"
   "map-empty" "map-assoc" "map-get" "map-get-or" "map-dissoc"
   "map-keys" "map-vals" "map-has?" "map-merge"
   "read-file" "write-file" "file-exists?" "list-dir" "env-get" "shell"
   ":load" ":reload" ":type" ":hash" ":doc" ":vars" ":undo" ":reset" ":help" ":quit"])

(defn available?
  "True when a `bloodunison` executable is resolved and runnable."
  ([] (marrow/available?))
  ([opts] (marrow/available? opts))
  ([opts env] (marrow/available? opts env)))

(defn- bytes->str [v]
  (cond
    (bytes? v) (String. ^bytes v StandardCharsets/UTF_8)
    (string? v) v
    (nil? v) nil
    :else (str v)))

(defn- decode-req [raw]
  (when (map? raw)
    (into {}
          (map (fn [[k v]]
                 [(bytes->str k)
                  (cond
                    (bytes? v) (bytes->str v)
                    (sequential? v) (mapv bytes->str v)
                    :else v)]))
          raw)))

(defn- drain-stream-async! [^InputStream in]
  (when in
    (let [t (Thread.
              ^Runnable
              (fn []
                (try
                  (let [buf (byte-array 4096)]
                    (loop [] (when (pos? (.read in buf)) (recur))))
                  (catch Exception _ nil)
                  (finally (try (.close in) (catch Exception _ nil))))))]
      (.setDaemon t true)
      (.start t))))

(defn split-forms
  "Split `code` into single-line forms suitable for `bloodunison marrow --json`.
   Multi-line balanced S-expressions are collapsed onto one line; `;` comments
   outside string literals are stripped so collapsing never comments out code."
  [code]
  (let [s (str (or code ""))
        n (count s)]
    (loop [i 0
           depth 0
           in-str? false
           esc? false
           in-comment? false
           buf (StringBuilder.)
           forms []]
      (if (>= i n)
        (let [tail (str/trim (str buf))]
          (if (str/blank? tail) forms (conj forms tail)))
        (let [ch (.charAt s i)]
          (cond
            in-comment?
            (if (or (= ch \newline) (= ch \return))
              (if (zero? depth)
                (let [cur (str/trim (str buf))]
                  (recur (inc i) depth false false false
                         (StringBuilder.)
                         (if (str/blank? cur) forms (conj forms cur))))
                (do (.append buf \space)
                    (recur (inc i) depth false false false buf forms)))
              (recur (inc i) depth false false true buf forms))

            in-str?
            (do (.append buf ch)
                (cond
                  esc? (recur (inc i) depth true false false buf forms)
                  (= ch \\) (recur (inc i) depth true true false buf forms)
                  (= ch \") (recur (inc i) depth false false false buf forms)
                  :else (recur (inc i) depth true false false buf forms)))

            (= ch \;)
            (recur (inc i) depth false false true buf forms)

            (= ch \")
            (do (.append buf ch)
                (recur (inc i) depth true false false buf forms))

            (or (= ch \() (= ch \[) (= ch \{))
            (do (.append buf ch)
                (recur (inc i) (inc depth) false false false buf forms))

            (or (= ch \)) (= ch \]) (= ch \}))
            (do (.append buf ch)
                (recur (inc i) (max 0 (dec depth)) false false false buf forms))

            (or (= ch \newline) (= ch \return))
            (if (zero? depth)
              (let [cur (str/trim (str buf))]
                (recur (inc i) 0 false false false
                       (StringBuilder.)
                       (if (str/blank? cur) forms (conj forms cur))))
              (do (.append buf \space)
                  (recur (inc i) depth false false false buf forms)))

            :else
            (do (.append buf ch)
                (recur (inc i) depth false false false buf forms))))))))

(defn- spawn-session!
  "Spawn a persistent `bloodunison marrow --json` subprocess for one nREPL session."
  [bin sid]
  (let [proc (p/process [bin "marrow" "--json"]
                        {:in :stream
                         :out :stream
                         :err :stream})
        writer (BufferedWriter. (OutputStreamWriter. (:in proc) StandardCharsets/UTF_8))
        reader (BufferedReader. (io/reader (:out proc) :encoding "UTF-8"))]
    (drain-stream-async! (:err proc))
    {:id sid
     :proc proc
     :writer writer
     :reader reader
     :lock (Object.)
     :closed? (atom false)}))

(defn- close-session-entry! [{:keys [proc writer reader closed?]}]
  (when (and closed? (compare-and-set! closed? false true))
    (try (.close ^BufferedWriter writer) (catch Exception _ nil))
    (try (.close ^BufferedReader reader) (catch Exception _ nil))
    (when proc
      (try
        (p/destroy-tree proc)
        (deref proc 300 nil)
        (catch Exception _ nil)))))

(defn- send-line!
  "Send one line to a session's Marrow subprocess and parse its JSON response."
  [{:keys [writer reader lock closed?]} line]
  (locking lock
    (if @closed?
      {:ok? false :output "" :error "session closed"}
      (try
        (.write ^BufferedWriter writer (str line "\n"))
        (.flush ^BufferedWriter writer)
        (if-let [resp-line (.readLine ^BufferedReader reader)]
          (let [parsed (json/parse-string resp-line true)]
            {:ok? (boolean (:ok parsed))
             :output (str (or (:output parsed) ""))
             :error (str (or (:error parsed) ""))})
          {:ok? false :output "" :error "marrow subprocess exited unexpectedly"})
        (catch Exception e
          {:ok? false :output "" :error (or (ex-message e) (.getName (class e)))})))))

(defn- probe-version [bin]
  (try
    (let [{:keys [exit out]} @(p/process [bin "marrow" "--version"] {:out :string :err :string})]
      (if (zero? (long (or exit 1)))
        (or (second (re-find #"(\d+\.\d+\.\d+[^\s]*)" (str out)))
            default-marrow-version)
        default-marrow-version))
    (catch Exception _ default-marrow-version)))

(defn- attach-meta [resp req-id sid]
  (cond-> resp
    req-id (assoc "id" req-id)
    sid (assoc "session" sid)))

(defn- get-or-create-session! [state req-sid]
  (let [{:keys [bin sessions*]} state]
    (if (str/blank? (str req-sid))
      (let [default-id "default"]
        (or (get @sessions* default-id)
            (let [s (spawn-session! bin default-id)]
              (swap! sessions* assoc default-id s)
              s)))
      (get @sessions* req-sid))))

(defn- eval-forms! [session forms req-id sid]
  (if (empty? forms)
    (attach-meta {"value" "" "out" "" "status" ["done"]} req-id sid)
    (loop [remaining forms
           outputs []]
      (let [form (first remaining)
            res (send-line! session form)]
        (if-not (:ok? res)
          (attach-meta {"err" (:error res)
                        "ex" "marrow.error"
                        "status" ["eval-error" "done"]}
                       req-id sid)
          (let [outputs' (conj outputs (:output res))]
            (if (next remaining)
              (recur (next remaining) outputs')
              (let [val-str (peek outputs')
                    out-str (if (> (count outputs') 1)
                              (str (str/join "\n" (pop outputs')) "\n")
                              "")]
                (attach-meta {"value" val-str
                              "out" out-str
                              "status" ["done"]}
                             req-id sid)))))))))

(defn- parse-vars-output [output]
  (let [trimmed (str/trim (str output))]
    (if (or (str/blank? trimmed) (= trimmed "(no definitions)"))
      []
      (str/split trimmed #"\s+"))))

(defn- build-completions [vars prefix]
  (let [p (str (or prefix ""))
        var-set (set vars)
        var-items (map (fn [v] {"candidate" v "type" "var"}) vars)
        builtin-items (->> builtin-completions
                           (remove var-set)
                           (map (fn [b] {"candidate" b "type" "special-form"})))]
    (->> (concat var-items builtin-items)
         (filter (fn [m] (str/starts-with? (get m "candidate") p)))
         (sort-by #(get % "candidate"))
         vec)))

(defn- handle-message! [state msg]
  (let [{:keys [bin sessions* version]} state
        op (get msg "op")
        req-id (get msg "id")
        req-sid (get msg "session")]
    (case op
      "describe"
      (attach-meta
        {"ops" {"clone" {}
                "close" {}
                "describe" {}
                "eval" {}
                "info" {}
                "load-file" {}
                "completions" {}}
         "versions" {"marrow" {"version-string" version}}
         "status" ["done"]}
        req-id req-sid)

      "clone"
      (let [sid (str (UUID/randomUUID))
            session (spawn-session! bin sid)]
        (swap! sessions* assoc sid session)
        (attach-meta {"new-session" sid
                      "status" ["done"]}
                     req-id sid))

      "close"
      (do
        (when-let [s (and (not (str/blank? (str req-sid)))
                          (get @sessions* req-sid))]
          (swap! sessions* dissoc req-sid)
          (close-session-entry! s))
        (attach-meta {"status" ["done"]} req-id req-sid))

      "eval"
      (if-let [session (get-or-create-session! state req-sid)]
        (eval-forms! session (split-forms (get msg "code")) req-id (:id session))
        (attach-meta {"status" ["error" "unknown-session" "done"]} req-id req-sid))

      "info"
      (if-let [session (get-or-create-session! state req-sid)]
        (let [sym (or (get msg "sym") (get msg "symbol"))]
          (if (str/blank? (str sym))
            (attach-meta {"status" ["no-info" "done"]} req-id (:id session))
            (let [res (send-line! session (str ":doc " sym))]
              (if (:ok? res)
                (attach-meta {"doc" (:output res)
                              "name" (str sym)
                              "status" ["done"]}
                             req-id (:id session))
                (attach-meta {"err" (:error res)
                              "name" (str sym)
                              "status" ["no-info" "done"]}
                             req-id (:id session))))))
        (attach-meta {"status" ["error" "unknown-session" "done"]} req-id req-sid))

      "load-file"
      (if-let [session (get-or-create-session! state req-sid)]
        (let [file-path (get msg "file-path")
              file-code (get msg "file")]
          (cond
            (and (not (str/blank? (str file-path))) (fs/exists? file-path))
            (let [res (send-line! session (str ":load " file-path))]
              (if (:ok? res)
                (attach-meta {"value" (:output res) "out" "" "status" ["done"]}
                             req-id (:id session))
                (attach-meta {"err" (:error res)
                              "ex" "marrow.error"
                              "status" ["eval-error" "done"]}
                             req-id (:id session))))

            (not (str/blank? (str file-code)))
            (eval-forms! session (split-forms file-code) req-id (:id session))

            :else
            (attach-meta {"err" "load-file requires file-path or file"
                          "ex" "marrow.error"
                          "status" ["eval-error" "done"]}
                         req-id (:id session))))
        (attach-meta {"status" ["error" "unknown-session" "done"]} req-id req-sid))

      "completions"
      (if-let [session (get-or-create-session! state req-sid)]
        (let [prefix (or (get msg "prefix") (get msg "symbol") "")
              res (send-line! session ":vars")
              vars (if (:ok? res) (parse-vars-output (:output res)) [])]
          (attach-meta {"completions" (build-completions vars prefix)
                        "status" ["done"]}
                       req-id (:id session)))
        (attach-meta {"status" ["error" "unknown-session" "done"]} req-id req-sid))

      ;; Unknown op
      (attach-meta {"status" ["error" "unknown-op" "done"]} req-id req-sid))))

(defn- handle-client! [state ^Socket sock]
  (let [{:keys [stopped? client-sockets*]} state]
    (swap! client-sockets* conj sock)
    (try
      (let [in (PushbackInputStream. (.getInputStream sock))
            out (.getOutputStream sock)
            write-lock (Object.)]
        (loop []
          (when-not @stopped?
            (let [raw (try
                        (bencode/read-bencode in)
                        (catch EOFException _ ::eof)
                        (catch SocketException _ ::eof))]
              (when (not= raw ::eof)
                (let [req (decode-req raw)
                      resp (handle-message! state req)]
                  (locking write-lock
                    (bencode/write-bencode out resp)
                    (.flush out)))
                (recur))))))
      (catch Exception _ nil)
      (finally
        (swap! client-sockets* disj sock)
        (try (.close sock) (catch Exception _ nil))))))

(defn start!
  "Start a bencode-over-TCP nREPL server backed by `bloodunison marrow --json`.

   Options:
   - `:host`      bind address (default \"127.0.0.1\")
   - `:port`      TCP port; `0` picks an ephemeral port (default `0`)
   - `:port-file` optional path to write the bound port on start and remove on `stop!`
   - `:bin`       optional explicit path to `bloodunison`

   Returns `{:port actual-port :host host :stop! fn :port-file port-file :version version}`."
  ([] (start! {}))
  ([{:keys [host port port-file bin]
     :or {host "127.0.0.1" port 0}}]
   (let [resolved-bin (or bin (marrow/resolve-bin))]
     (when-not (and resolved-bin (fs/executable? resolved-bin))
       (throw (ex-info "bloodunison binary not found or not executable"
                       {:bin resolved-bin})))
     (let [version (probe-version resolved-bin)
           server-sock (ServerSocket. (int port) 50 (InetAddress/getByName host))
           actual-port (.getLocalPort server-sock)
           stopped? (atom false)
           sessions* (atom {})
           client-sockets* (atom #{})
           state {:bin resolved-bin
                  :version version
                  :server-sock server-sock
                  :stopped? stopped?
                  :sessions* sessions*
                  :client-sockets* client-sockets*}
           port-file-str (when (and port-file (not (str/blank? (str port-file))))
                           (str port-file))
           stop! (fn []
                   (when (compare-and-set! stopped? false true)
                     (try (.close server-sock) (catch Exception _ nil))
                     (doseq [^Socket s @client-sockets*]
                       (try (.close s) (catch Exception _ nil)))
                     (reset! client-sockets* #{})
                     (let [all-sessions (vals @sessions*)]
                       (reset! sessions* {})
                       (doseq [s all-sessions]
                         (close-session-entry! s)))
                     (when port-file-str
                       (try (fs/delete-if-exists port-file-str) (catch Exception _ nil)))
                     true))
           accept-thread (Thread.
                           ^Runnable
                           (fn []
                             (loop []
                               (when-not @stopped?
                                 (let [client (try
                                                (.accept server-sock)
                                                (catch SocketException _ nil)
                                                (catch Exception _ nil))]
                                   (when client
                                     (let [ct (Thread. ^Runnable #(handle-client! state client))]
                                       (.setDaemon ct true)
                                       (.start ct))
                                     (recur)))))))]
       (when port-file-str
         (spit port-file-str (str actual-port "\n")))
       (.setDaemon accept-thread true)
       (.start accept-thread)
       {:port actual-port
        :host host
        :port-file port-file-str
        :version version
        :stop! stop!}))))

(defn -main
  "CLI entrypoint for `bb blood:nrepl [port]`."
  [& args]
  (let [clean (vec (remove #{"--"} args))
        port (if (seq clean)
               (or (parse-long (first clean))
                   (do (binding [*out* *err*]
                         (println "Invalid port:" (first clean)))
                       (System/exit 2)))
               7890)
        srv (start! {:port port :port-file ".marrow-nrepl-port"})]
    (.addShutdownHook (Runtime/getRuntime)
                      (Thread. ^Runnable (fn [] ((:stop! srv)))))
    (println (str "Marrow nREPL server started on port " (:port srv)
                  " on host " (:host srv)
                  " - nrepl://" (:host srv) ":" (:port srv)))
    (println (str "Port file written: " (:port-file srv)))
    @(promise)))
