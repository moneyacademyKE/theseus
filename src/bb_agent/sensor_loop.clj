(ns bb-agent.sensor-loop
  "Live Post-Edit Sensor Loop (ADR 0200): runs fast (<500ms) deterministic
   verification right inside `post-tool-pipeline` after any Clojure file edit:
   1. Full-file syntax/delimiter parse check (`repl/parse-check-clojure`)
   2. Targeted single-file `clj-kondo` lint (bounded 3s timeout, skipped gracefully if absent)
   3. Paired test namespace auto-discovery (`test/..._test.clj`)
   Attaches `:sensor/report` to the tool result so broken edits and paired test
   targets surface in the SAME turn with zero wasted LLM round-trips."
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [bb-agent.repl :as repl]
            [bb-agent.repl-ops :as repl-ops]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(def ^:private kondo-timeout-ms 3000)

(defonce ^:private kondo-bin-cache (atom ::unset))

(defn resolve-kondo-bin
  "Resolve `clj-kondo` once per process (checks KONDO_BIN env, PATH, Homebrew)."
  []
  (let [cached @kondo-bin-cache]
    (if (not= ::unset cached)
      cached
      (let [found (or (let [e (System/getenv "KONDO_BIN")]
                        (when (and e (fs/executable? e)) e))
                      (some-> (fs/which "clj-kondo") str)
                      (when (fs/executable? "/opt/homebrew/bin/clj-kondo") "/opt/homebrew/bin/clj-kondo"))]
        (reset! kondo-bin-cache found)
        found))))

(defn parse-kondo-findings
  "Pure: extract up to 6 concise error/warning strings from clj-kondo EDN output."
  [edn-str]
  (try
    (let [parsed (edn/read-string (str edn-str))
          findings (:findings parsed)]
      (->> findings
           (filter #(#{:error :warning} (:level %)))
           (take 6)
           (mapv (fn [{:keys [row col level message]}]
                   (str "L" row ":" col " [" (name level) "] " message)))))
    (catch Exception _ [])))

(defn run-kondo-file!
  "Run bounded single-file clj-kondo lint; returns {:ok? bool :issues [...]}."
  [file-path]
  (if-let [kondo (resolve-kondo-bin)]
    (let [p (proc/process {:out :string :err :string :in :close :shutdown proc/destroy-tree}
                          kondo "--lint" (str file-path) "--config" "{:output {:format :edn}}")
          res (try
                (deref p kondo-timeout-ms {:exit 124 :out "" :err "kondo timeout"})
                (finally
                  (when (.isAlive (:proc p)) (proc/destroy-tree p))))
          issues (parse-kondo-findings (:out res))]
      {:ok? (empty? issues)
       :issues issues
       :timed-out? (= 124 (:exit res))})
    {:ok? true :issues [] :skipped? true}))

(defn paired-test-ns
  "Pure/FS: if `file-path` is a source file under `src/`, check whether the
   conventional `test/..._test.clj` sibling exists on disk and return its ns."
  [file-path _cwd]
  (let [p (str file-path)
        norm (str/replace p "\\" "/")]
    (when (and (str/includes? norm "/src/")
               (not (str/ends-with? norm "_test.clj"))
               (str/ends-with? norm ".clj"))
      (let [test-path (-> norm
                          (str/replace-first "/src/" "/test/")
                          (str/replace #"\.clj$" "_test.clj"))]
        (when (fs/regular-file? test-path)
          (repl-ops/extract-file-ns test-path))))))

(defn after-edit!
  "Run the deterministic post-edit sensor pipeline on `file-path`.
   Returns nil for non-Clojure or non-existent files; otherwise returns
   {:ok? bool :file path :issues [...] :paired-test ns-or-nil :ms elapsed}."
  [file-path {:keys [cwd run-kondo?] :or {run-kondo? true}}]
  (let [fp (when file-path
             (if (fs/absolute? file-path)
               (str file-path)
               (str (fs/path (or cwd (System/getProperty "user.dir")) file-path))))]
    (when (and fp (repl/clojure-file? fp) (fs/regular-file? fp))
      (let [t0 (System/nanoTime)
            parse-res (repl/parse-check-clojure (slurp fp))
            parse-issues (if (:ok? parse-res)
                           []
                           [(str "Syntax error: " (:error parse-res))])
            kondo-res (if (and run-kondo? (empty? parse-issues))
                        (run-kondo-file! fp)
                        {:ok? true :issues []})
            issues (into parse-issues (:issues kondo-res))
            paired (paired-test-ns fp cwd)
            ms (long (/ (- (System/nanoTime) t0) 1000000))]
        (cond-> {:ok? (empty? issues)
                 :file fp
                 :issues issues
                 :ms ms}
          paired (assoc :paired-test paired)
          (seq issues) (assoc :advisory
                              (str "Post-Edit Sensor caught " (count issues)
                                   " issue(s) in " (fs/file-name fp) ": "
                                   (str/join " | " issues))))))))

(defn maybe-after-edit!
  "Fail-open post-edit sensor hook for `autonomy_wiring/post-tool-pipeline`."
  [file-path cfg]
  (when-not (false? (:sensor/enabled? cfg))
    (try (after-edit! file-path {:cwd (:cwd cfg) :run-kondo? (not (false? (:sensor/kondo? cfg)))})
         (catch Throwable t
           (binding [*out* *err*] (println (str "[autonomy:sensor-loop] " (.getMessage t))))
           nil))))
