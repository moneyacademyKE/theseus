(ns bb-agent.blood-repl
  "Blood REPL engine, Option A: file-and-run.

  One concern: hold a session (accumulated definitions + engine), render the
  next expression into a self-contained Blood test block, drop it in a
  throwaway package dir, run `blood test --engine <vm|native>`, and hand back a
  plain receipt. Zero line-protocol state, zero hidden processes.

  The value channel is the test verdict. Verified against the binary: a bare
  expression statement (e.g. `dbg(1 + 1)`) is rejected by the type checker
  (expected `()`, found value), so write an assertion — `assert triple(4) ==
  12` — or a statement block. Exit 0 means the snippet compiled and its
  assertions held; non-zero carries the compiler/assert diagnostics in :err.

  `--show-output` is deliberately never passed: the VM engine refuses it with
  `--engine vm cannot capture output; host effects require native execution`.
  Host/MemFs effects ride `provide { std.sys.Host } { .. }` inside the test
  body, which both engines accept."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]))

(def default-bin "/Users/moe/.blood/bin/blood")
(def default-timeout-ms 60000)
(def blood-ns "brepl")
(def default-test-name "repl")
(def engines #{:vm :native})

;; ---------------------------------------------------------------------------
;; Binary resolution
;; ---------------------------------------------------------------------------

(defn- blank? [s]
  (or (nil? s) (str/blank? (str s))))

(defn resolve-bin
  "Resolve the blood executable: opts :bin, then $BLOOD_BIN, then the default
  install path. Pure — opts may carry :env as a map so tests can exercise the
  env branch without touching the process environment."
  ([] (resolve-bin {}))
  ([{:keys [bin env]}]
   (let [env (or env (into {} (System/getenv)))]
     (first (remove blank? [bin (get env "BLOOD_BIN") default-bin])))))

(defn- executable? [path]
  (let [f (java.io.File. (str path))]
    (and (.exists f) (.canExecute f))))

(defn available?
  "True when the resolved blood binary exists and is executable."
  ([] (available? {}))
  ([opts] (executable? (resolve-bin opts))))

;; ---------------------------------------------------------------------------
;; Pure session state
;; ---------------------------------------------------------------------------

(defn set-engine
  "Return session with the evaluation engine set to :vm or :native. Any other
  value throws — an unknown engine is an explicit failure, not a silent
  fallback."
  [session engine]
  (when-not (contains? engines engine)
    (throw (ex-info (str "unknown blood engine: " (pr-str engine)
                         " (expected :vm or :native)")
                    {:engine engine :allowed engines})))
  (assoc session :engine engine))

(defn new-session
  ([] (new-session {}))
  ([{:keys [engine] :or {engine :vm}}]
   (-> {:engine :vm :defs []} (set-engine engine))))

(defn add-def
  "Append a definition to the session. Blank input is a no-op."
  [session form]
  (let [s (str/trim (str (or form "")))]
    (if (str/blank? s)
      session
      (update session :defs (fnil conj []) s))))

(defn reset-session
  "Clear accumulated definitions, keeping the chosen engine."
  [session]
  (assoc session :defs []))

(defn list-defs
  "Accumulated definitions, oldest first."
  [session]
  (vec (or (:defs session) [])))

(def ^:private item-keywords
  #{"fn" "struct" "enum" "const" "type" "extern" "trait" "impl"})

(defn definition?
  "True when a form is a top-level item (fn/struct/enum/const/type, optionally
  pub/priv or @derive-prefixed) rather than a statement. Items belong in the
  package's item section; statements belong inside the test body."
  [form]
  (let [t (str/trim (str (or form "")))]
    (boolean
     (and (not (str/blank? t))
          (or (str/starts-with? t "@derive")
              (str/starts-with? t "@overflow")
              (let [toks (str/split t #"\s+")
                    head (if (#{"pub" "priv"} (first toks))
                           (second toks)
                           (first toks))]
                (contains? item-keywords
                           (some-> head (str/replace #"[(<:].*" "")))))))))

;; ---------------------------------------------------------------------------
;; Rendering — pure
;; ---------------------------------------------------------------------------

(defn- indent-lines [s n]
  (let [pad (apply str (repeat n " "))]
    (->> (str/split-lines (str/trim (str s)))
         (map (fn [line] (if (str/blank? line) "" (str pad line))))
         (str/join "\n"))))

(defn- provide-clause
  "Render the provide list: :host -> std.sys.Host, :memfs -> std.sys.MemFs,
  strings passed through, collections joined."
  [provide]
  (let [one (fn [p] (case (keyword p)
                     :host "std.sys.Host"
                     :memfs "std.sys.MemFs"
                     (str p)))]
    (when provide
      (let [ps (if (coll? provide) provide [provide])]
        (when (seq ps) (str/join ", " (map one ps)))))))

(defn render-package
  "The package.blood manifest for the throwaway REPL package."
  []
  (str "Package {\n    name: \"" blood-ns "\"\n    version: \"0.1.0\"\n}\n"))

(defn render-snippet
  "Render accumulated definitions + expr as one Blood test block.

  A definition-shaped expr is placed in the item section (and the body falls
  back to a trivially typed assertion, `assert 1u64 == 1u64`); anything else
  lands verbatim in the test body.
  opts :provide (:host, :memfs, a string, or a collection of those) wraps the
  body in `provide { .. } { }`; opts :test-name renames the test."
  ([session expr] (render-snippet session expr {}))
  ([session expr {:keys [provide test-name]
                  :or {test-name default-test-name}}]
   (let [expr-str (str/trim (str (or expr "")))
         item-expr? (definition? expr-str)
         defs (cond-> (list-defs session) item-expr? (conj expr-str))
         ;; The fallback body must be *typed*: a bare `assert 1 == 1` is rejected
         ;; by the checker with untyped_literal when a definition is in scope.
         src (if (or item-expr? (str/blank? expr-str)) "assert 1u64 == 1u64" expr-str)
         body (if-let [clause (provide-clause provide)]
                (str "    provide { " clause " } {\n"
                     (indent-lines src 8) "\n"
                     "    }")
                (indent-lines src 4))]
     (str "namespace " blood-ns "\n\n"
          (when (seq defs) (str (str/join "\n\n" defs) "\n\n"))
          "test \"" test-name "\" {\n"
          body "\n}\n"))))

;; ---------------------------------------------------------------------------
;; Evaluation — bounded shell-out to `blood test`
;; ---------------------------------------------------------------------------

(defn blood-args
  "Argv tail for `blood test`. Pure. No --show-output: the VM engine refuses
  output capture as a host effect."
  [engine]
  ["test" "--engine" (name engine) "--no-color"])

(defn eval!
  "Evaluate expr against session: write a throwaway Blood package, run
  `blood test --engine <vm|native>`, delete the temp dir.

  Returns {:ok? bool :session updated-or-orig :out str :err str :engine kw},
  plus :error (:binary-missing | :timeout | :exception) when the run could not
  finish. A successful definition-shaped expr joins the session; a failed eval
  leaves the session exactly as passed in."
  ([session expr] (eval! session expr {}))
  ([session expr opts]
   (let [engine (or (:engine opts) (:engine session) :vm)
         bin (str (resolve-bin opts))
         timeout-ms (or (:timeout opts) default-timeout-ms)]
     (if-not (executable? bin)
       {:ok? false :error :binary-missing :session session :engine engine
        :out "" :err (str "blood binary not found: " bin)}
       (let [dir (str (fs/create-temp-dir {:prefix "blood-repl-"}))]
         (try
           (fs/create-dirs (fs/path dir "src"))
           (spit (str (fs/path dir "package.blood")) (render-package))
           (spit (str (fs/path dir "src" (str blood-ns ".blood")))
                 (render-snippet session expr opts))
           (let [argv (cond-> [bin]
                        (:db opts) (into ["--db" (str (:db opts))])
                        :always (into (blood-args engine)))
                 proc (apply p/process
                             {:out :string :err :string :in :close :dir dir
                              :shutdown p/destroy-tree}
                             argv)
                 r (deref proc timeout-ms ::timeout)]
             (if (= ::timeout r)
               (do (try (p/destroy-tree proc) (catch Exception _ nil))
                   {:ok? false :error :timeout :session session :engine engine
                    :out "" :err (str "blood test timed out after " timeout-ms "ms")})
               (let [exit (long (or (:exit r) 1))
                     ok? (zero? exit)]
                 {:ok? ok?
                  :session (if (and ok? (definition? expr))
                             (add-def session expr)
                             session)
                  :out (or (:out r) "")
                  :err (or (:err r) "")
                  :engine engine})))
           (catch Exception e
             {:ok? false :error :exception :session session :engine engine
              :out "" :err (or (ex-message e) (str e))})
           (finally
             (try (fs/delete-tree dir) (catch Exception _ nil)))))))))

;; ---------------------------------------------------------------------------
;; Command surface
;; ---------------------------------------------------------------------------

(def help-text
  (str "Blood REPL commands:\n"
       "  :help     show this help\n"
       "  :defs     list accumulated definitions\n"
       "  :reset    clear accumulated definitions\n"
       "  :vm       evaluate with the Blood VM engine\n"
       "  :native   evaluate with the native engine\n"
       "  Anything else is a Blood test-body statement (`assert f(4) == 12`) or a\n"
       "  definition (`pub fn f(n: i64) -> i64 { n * 3 }`). Definitions that compile\n"
       "  are kept for later expressions."))

(defn- command-name [line]
  (let [t (str/trim (str (or line "")))]
    (when (re-find #"^[:/]" t)
      (-> t (subs 1) str/trim str/lower-case))))

(defn- defs-text [session]
  (let [ds (list-defs session)]
    (if (seq ds)
      (str/join "\n\n" (map-indexed (fn [i d] (str "[" (inc i) "]\n" d)) ds))
      "No definitions yet.")))

(defn- command-receipt [session command out]
  {:ok? true :command command :session session :engine (:engine session)
   :out out :err ""})

(defn handle-command!
  "Dispatch one REPL line. Leading `:` or `/` selects a local command
  (:help, :defs, :reset, :vm, :native); anything else is evaluated as a Blood
  definition or test-body statement through eval!. Same receipt shape as eval!,
  with :command naming what happened."
  ([session line] (handle-command! session line {}))
  ([session line opts]
   (let [cmd (command-name line)]
     (cond
       (blank? line)
       {:ok? true :command :noop :session session :engine (:engine session)
        :out "" :err ""}

       (= cmd "help") (command-receipt session :help help-text)
       (= cmd "defs") (command-receipt session :defs (defs-text session))
       (= cmd "reset") (command-receipt (reset-session session) :reset
                                        "Session reset: definitions cleared.")
       (= cmd "vm") (command-receipt (set-engine session :vm) :vm "Engine: vm")
       (= cmd "native") (command-receipt (set-engine session :native) :native
                                         "Engine: native")

       (and cmd (not (str/blank? cmd)))
       {:ok? false :command (keyword cmd) :error :unknown-command
        :session session :engine (:engine session)
        :out "" :err (str "Unknown command: :" cmd "\n\n" help-text)}

       :else (assoc (eval! session line opts) :command :eval)))))
