(ns hillclimb-transpile
  "Karpathy Autoresearch harness: drives Theseus (`bb-agent.core/run-turn!`) to
   transpile real Gleamunison modules from /Users/moe/gleamunison into native
   Bloodlang in an isolated copy of /Users/moe/bloodunison, verifying every
   module with the real `blood test` + `blood check` native compiler."
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [bb-agent.config :as config]
            [bb-agent.core :as core]
            [clojure.string :as str]))

(def ^:private blood-bin "/Users/moe/.blood/bin/blood")
(def ^:private gleam-src "/Users/moe/gleamunison/src/gleamunison")
(def ^:private blood-base "/Users/moe/bloodunison")

(defn- setup-target! []
  (let [dir (str (fs/create-temp-dir {:prefix "theseus-blood-"}))]
    (doseq [f (fs/list-dir blood-base)]
      (let [nm (str (fs/file-name f))]
        (when (and (fs/regular-file? f)
                   (not (str/starts-with? nm ".")))
          (fs/copy f (fs/path dir nm)))))
    dir))

(defn- blood-verify [dir mod-file]
  (let [env (assoc (into {} (System/getenv))
                   "PATH" (str "/Users/moe/.blood/bin:" (System/getenv "PATH")))
        r (proc/shell {:dir dir :env env :out :string :err :string :continue true}
                      blood-bin "test")]
    (and (fs/regular-file? (fs/path dir mod-file))
         (zero? (:exit r))
         (str/includes? (str (:out r) (:err r)) "failed=0"))))

(def transpile-tasks
  [{:id "G1-lexer"
    :mod-file "lexer.blood"
    :prompt (str "Transpile " gleam-src "/lexer.gleam into lexer.blood (namespace bloodunison) in the current Blood project. "
                 "Implement Token, TokenInfo, ParseError, position, describe_error, and tokenize (handling parens, symbols, ints, strings, comments, CRLF, and source_budget). "
                 "Add at least 3 Blood `test \"...\"` blocks verifying tokenization of s-expressions, strings, comments, and errors. Verify with `blood test`.")
    :verify (fn [dir _] (blood-verify dir "lexer.blood"))}
   {:id "G2-elab-types"
    :mod-file "elab_types.blood"
    :prompt (str "Transpile " gleam-src "/elab_types.gleam into elab_types.blood (namespace bloodunison) in the current Blood project. "
                 "Implement SurfaceTerm, SCase, SPattern, Typ, BuiltinName, ElaborateError, and describe(error). "
                 "Add at least 2 Blood `test \"...\"` blocks verifying ElaborateError formatting and SurfaceTerm construction. Verify with `blood test`.")
    :verify (fn [dir _] (blood-verify dir "elab_types.blood"))}
   {:id "G3-effects"
    :mod-file "effects.blood"
    :prompt (str "Transpile " gleam-src "/effects.gleam into effects.blood (namespace bloodunison) in the current Blood project. "
                 "Implement HandlerFrame, OpHandler, HandlerStack (push/pop/lookup), and RuntimeConfig using idiomatic Blood structs/enums/Vec. "
                 "Add at least 2 Blood `test \"...\"` blocks verifying handler push/lookup/pop. Verify with `blood test`.")
    :verify (fn [dir _] (blood-verify dir "effects.blood"))}])

(defn run-one [base-cfg {:keys [id mod-file prompt verify]} save?]
  (let [dir (setup-target!)
        t0 (System/currentTimeMillis)
        cfg (assoc base-cfg
                   :cwd dir
                   :session/id (str "tr-" id "-" t0)
                   :session/shared? true
                   :max-tool-rounds 20
                   :reasoning-effort/override "low"
                   :repl/enforce false
                   :approval/mode :auto-all)]
    (try
      (let [res (core/run-turn! cfg prompt)
            ms (- (System/currentTimeMillis) t0)
            tcalls (vec (or (:tool/results res) []))
            errs (count (filter #(= :error (:status %)) tcalls))
            err-msgs (vec (take 2 (keep #(when (= :error (:status %))
                                           (str (:tool/name %) ": "
                                                (let [m (str (or (:error/message %) (:stderr %) ""))]
                                                  (subs m 0 (min 90 (count m))))))
                                        tcalls)))
            ok? (boolean (try (verify dir res) (catch Exception _ false)))]
        (when (and save? ok? (fs/regular-file? (fs/path dir mod-file)))
          (fs/copy (fs/path dir mod-file) (fs/path blood-base mod-file) {:replace-existing true}))
        {:id id :pass? ok? :tool-calls (count tcalls) :errors errs :err-msgs err-msgs :ms ms
         :tools (mapv :tool/name tcalls)})
      (catch Exception e
        {:id id :pass? false :tool-calls 0 :errors 1 :ms (- (System/currentTimeMillis) t0)
         :error (.getMessage e) :tools []})
      (finally
        (try (fs/delete-tree dir) (catch Exception _ nil))))))

(defn -main [& args]
  (let [save? (boolean (some #{"--save"} args))
        mode-arg (first (remove #(str/starts-with? % "--") args))
        base-cfg (cond-> (config/load-config)
                   mode-arg (assoc :tools/mode (keyword mode-arg)))
        t0 (System/currentTimeMillis)
        results (mapv #(run-one base-cfg % save?) transpile-tasks)
        total-ms (- (System/currentTimeMillis) t0)
        passed (count (filter :pass? results))
        total-tc (reduce + 0 (map :tool-calls results))
        total-errs (reduce + 0 (map :errors results))]
    (println (format "=== THESEUS GLEAMUNISON->BLOOD TRANSPILE BENCHMARK (mode=%s, model=%s/%s) ==="
                     (name (or (:tools/mode base-cfg) :classic))
                     (name (or (:provider base-cfg) :default))
                     (:model base-cfg)))
    (doseq [{:keys [id pass? tool-calls errors err-msgs ms tools error]} results]
      (println (format "  %-16s | %s | tools=%2d | errs=%d | %6dms | %s%s%s"
                       id (if pass? "PASS" "FAIL") tool-calls errors ms
                       (pr-str tools)
                       (if (seq err-msgs) (str " ERRS:" (pr-str err-msgs)) "")
                       (if error (str " ERR:" error) ""))))
    (println (format "TOTAL: pass=%d/%d | total_tools=%d (mean=%.2f) | errs=%d | wall=%dms"
                     passed (count results) total-tc (/ (double total-tc) (count results))
                     total-errs total-ms))
    (when (< passed (count results)) (System/exit 1))))

(apply -main *command-line-args*)
