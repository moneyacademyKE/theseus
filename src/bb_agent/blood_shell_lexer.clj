(ns bb-agent.blood-shell-lexer
  "Babashka adapter over the native Blood `blood-shell-lexer` kernel for
  Theseus shell lexical analysis, with a graceful pure-Babashka fallback
  backed by `bb-agent.shell-lexer` when the native binary is absent."
  (:require [bb-agent.blood-bin :as blood-bin]
            [babashka.process :as p]
            [bb-agent.shell-lexer :as shell-lexer]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def bin-env-var "BLOOD_SHELL_LEXER_BIN")
(def default-timeout-ms 15000)

(defn default-bin []
  (str (or (System/getProperty "user.home") (System/getenv "HOME"))
       "/.local/bin/blood-shell-lexer"))

(defn resolve-bin
  "Precedence: (:bin opts) > this adapter's env var > default, unchanged."
  ([opts] (resolve-bin opts (System/getenv)))
  ([opts env] (blood-bin/resolve-bin opts env bin-env-var default-bin)))

(defn resolve-info
  "`resolve-bin` plus provenance: {:bin :source :env-var :overridden?}."
  ([opts] (resolve-info opts (System/getenv)))
  ([opts env] (blood-bin/resolve opts env bin-env-var default-bin)))

(defn available?
  "True when the resolved `blood-shell-lexer` binary is an executable file."
  ([] (available? {}))
  ([opts]
   (let [bin (resolve-bin opts)
         f (java.io.File. ^String (str bin))]
     (and (.exists f) (.isFile f) (.canExecute f)))))

(defn- scan-surface-flags
  "Lightweight single-pass scan for fallback mode to detect backticks,
  input redirects, and background '&' outside single quotes."
  [s]
  (let [n (count s)]
    (loop [i 0 mode :normal has-redir false has-sub false has-bg false bt false]
      (if (>= i n)
        {:has-redirect has-redir
         :has-subshell has-sub
         :has-background has-bg
         :unterminated-backtick bt}
        (let [ch (.charAt ^String s i)
              nxt (when (< (inc i) n) (.charAt ^String s (inc i)))]
          (case mode
            :single
            (recur (inc i) (if (= ch \') :normal :single) has-redir has-sub has-bg bt)

            :double
            (cond
              (= ch \\) (recur (+ i 2) :double has-redir has-sub has-bg bt)
              (= ch \") (recur (inc i) :normal has-redir has-sub has-bg bt)
              (and (= ch \$) (= nxt \()) (recur (+ i 2) :double has-redir true has-bg bt)
              (= ch \`) (recur (inc i) :double has-redir true has-bg (not bt))
              :else (recur (inc i) :double has-redir has-sub has-bg bt))

            :normal
            (cond
              (= ch \\) (recur (+ i 2) :normal has-redir has-sub has-bg bt)
              (= ch \') (recur (inc i) :single has-redir has-sub has-bg bt)
              (= ch \") (recur (inc i) :double has-redir has-sub has-bg bt)
              (and (= ch \$) (= nxt \()) (recur (+ i 2) :normal has-redir true has-bg bt)
              (= ch \`) (recur (inc i) :normal has-redir true has-bg (not bt))
              (or (= ch \>) (= ch \<)) (recur (inc i) :normal true has-sub has-bg bt)
              (= ch \&)
              (cond
                (= nxt \&) (recur (+ i 2) :normal has-redir has-sub has-bg bt)
                (= nxt \>) (recur (+ i 2) :normal true has-sub has-bg bt)
                (and (pos? i) (= \> (.charAt ^String s (dec i))))
                (recur (inc i) :normal true has-sub has-bg bt)
                :else (recur (inc i) :normal has-redir has-sub true bt))
              :else (recur (inc i) :normal has-redir has-sub has-bg bt))))))))

(defn- fallback-lex! [cmd]
  (let [s (str (or cmd ""))
        {:keys [commands pipelines writes synced?]} (shell-lexer/lex s)
        flags (scan-surface-flags s)
        tokens (->> commands
                    (mapcat (fn [seg]
                              (map (fn [{:keys [text quoted?]}]
                                     {:kind "word" :value text :quoted (boolean quoted?)})
                                   seg)))
                    vec)
        segments (mapv (fn [seg]
                         (let [argv (mapv :text seg)]
                           {:cmd (or (first argv) "")
                            :argv argv
                            :redirects []}))
                       commands)
        segments* (if (and (seq writes) (seq segments))
                    (update segments (dec (count segments)) assoc :redirects (vec writes))
                    segments)
        has-pipe (boolean (some #(> (count %) 1) pipelines))
        has-redir (or (boolean (seq writes)) (:has-redirect flags))
        has-sub (or (:has-subshell flags)
                    (boolean (some #(str/includes? (:value %) "\uE001") tokens)))
        unterminated (or (not synced?) (:unterminated-backtick flags))]
    {:ok? true
     :engine :babashka
     :data {:tokens tokens
            :segments segments*
            :segment_count (count segments*)
            :has_pipe has-pipe
            :has_redirect has-redir
            :has_subshell has-sub
            :has_background (:has-background flags)
            :unterminated_quote unterminated}}))

(defn lex!
  "Lex a shell command string into `{:tokens :segments :segment_count :has_pipe
  :has_redirect :has_subshell :has_background :unterminated_quote}`.
  Uses the native Blood `blood-shell-lexer` binary when available; falls back
  to `bb-agent.shell-lexer` when absent (unless `:no-fallback? true`)."
  ([cmd] (lex! cmd {}))
  ([cmd opts]
   (let [opts (or opts {})
         bin (resolve-bin opts)
         timeout-ms (long (or (:timeout-ms opts) default-timeout-ms))]
     (if-not (available? opts)
       (if (:no-fallback? opts)
         {:ok? false :engine :blood :error :binary-missing :bin bin
          :err (str "binary not found: " bin)}
         (fallback-lex! cmd))
       (let [proc (p/process {:out :string :err :string}
                             bin "--json" "--" (str (or cmd "")))
             res (deref proc timeout-ms ::timeout)]
         (if (= ::timeout res)
           (do (p/destroy-tree proc)
               {:ok? false :engine :blood :error :timeout :bin bin :err "timed out"})
           (let [{:keys [exit out err]} res]
             (if (zero? (long (or exit 1)))
               (try
                 {:ok? true :engine :blood :bin bin
                  :data (json/parse-string (str/trim (str out)) true)}
                 (catch Exception e
                   {:ok? false :engine :blood :bin bin :error :parse-error
                    :err (ex-message e) :out out}))
               {:ok? false :engine :blood :bin bin :exit exit
                :err (str/trim (str (or (not-empty err) out)))}))))))))

(defn format-summary
  "Render a lex! receipt as concise operator text."
  [receipt]
  (if-not (:ok? receipt)
    (str "blood-shell-lexer (" (name (or (:engine receipt) :unknown)) ") failed: "
         (or (:err receipt) (:error receipt) "unknown error"))
    (let [{:keys [tokens segment_count has_pipe has_redirect
                  has_subshell has_background unterminated_quote]} (:data receipt)]
      (str "blood-shell-lexer [" (name (:engine receipt)) "]: "
           (count tokens) " tokens, " segment_count " segments | "
           "pipe=" (boolean has_pipe)
           " redirect=" (boolean has_redirect)
           " subshell=" (boolean has_subshell)
           " bg=" (boolean has_background)
           " unterminated=" (boolean unterminated_quote)))))
