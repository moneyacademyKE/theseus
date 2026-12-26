(ns hillclimb-toolcalls
  "Karpathy Autoresearch benchmark for hillclimbing Theseus tool calls per
   completed task. Creates an isolated mini Clojure/Babashka repo per task,
   runs `bb-agent.core/run-turn!` live, verifies objective postconditions,
   and reports exact pass rate, tool calls, LLM rounds, errors, and latency."
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [bb-agent.config :as config]
            [bb-agent.core :as core]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(def ^:private fixture-files
  {"bb.edn" "{:paths [\"src\" \"test\"]}"
   "src/demo/math.clj"
   "(ns demo.math)\n\n(defn sum-range\n  \"Sum integers from a to b inclusive.\"\n  [a b]\n  ;; BUG: range excludes b\n  (reduce + 0 (range a b)))\n"
   "src/demo/fmt.clj"
   "(ns demo.fmt)\n\n(defn format-price\n  \"Format cents as $X.YY.\"\n  [cents]\n  ;; BUG: divides by 10 instead of 100\n  (format \"$%.2f\" (/ (double cents) 10.0)))\n\n(defn tag-line [label value]\n  (str label \": \" value))\n"
   "src/demo/config.clj"
   "(ns demo.config)\n\n;; TODO: raise default timeout from 5000 to 15000\n(def default-timeout-ms 5000)\n"
   "src/demo/app.clj"
   "(ns demo.app\n  (:require [demo.fmt :as fmt]\n            [demo.math :as math]\n            [demo.config :as cfg]))\n\n(defn invoice-line [cents]\n  (fmt/tag-line \"Total\" (fmt/format-price cents)))\n\n(defn summary []\n  {:sum (math/sum-range 1 5)\n   :line (invoice-line 1250)\n   :timeout cfg/default-timeout-ms})\n"
   "test/demo/math_test.clj"
   "(ns demo.math-test\n  (:require [clojure.test :refer [deftest is]]\n            [demo.math :as math]))\n\n(deftest sum-range-test\n  (is (= 15 (math/sum-range 1 5)))\n  (is (= 10 (math/sum-range 1 4))))\n"
   "test/demo/app_test.clj"
   "(ns demo.app-test\n  (:require [clojure.test :refer [deftest is]]\n            [demo.app :as app]))\n\n(deftest invoice-line-test\n  (is (= \"Total: $125.00\" (app/invoice-line 1250))))\n"
   "test/demo/config_test.clj"
   "(ns demo.config-test\n  (:require [clojure.test :refer [deftest is]]\n            [demo.config :as cfg]))\n\n(deftest timeout-test\n  (is (= 15000 cfg/default-timeout-ms)))\n"})

(defn- setup-workspace! []
  (let [dir (str (fs/create-temp-dir {:prefix "theseus-hc-"}))]
    (doseq [[rel content] fixture-files]
      (let [p (fs/path dir rel)]
        (fs/create-dirs (fs/parent p))
        (spit (str p) content)))
    dir))

(defn- run-bb-test [dir ns-sym]
  (let [r (proc/shell {:dir dir :out :string :err :string :continue true}
                      "bb" "-cp" "src:test" "-e"
                      (str "(require '[clojure.test :as t] '[" ns-sym "]) "
                           "(let [r (t/run-tests '" ns-sym ")] "
                           "(when (or (pos? (:fail r)) (pos? (:error r))) (System/exit 1)))"))]
    (zero? (:exit r))))

(def tasks
  [{:id "T1-recon"
    :prompt "Read src/demo/math.clj, src/demo/fmt.clj, and src/demo/app.clj. Do not edit any files. Report the exact bug in format-price and which file/function calls it."
    :verify (fn [_dir res]
              (let [txt (str/lower-case (str (:assistant/final res)))]
                (and (str/includes? txt "format-price")
                     (or (str/includes? txt "10.0") (str/includes? txt "100"))
                     (str/includes? txt "invoice-line"))))}
   {:id "T2-bugfix"
    :prompt "Fix the bug in src/demo/math.clj so demo.math-test passes, and verify by running demo.math-test."
    :verify (fn [dir _res] (run-bb-test dir 'demo.math-test))}
   {:id "T3-refactor"
    :prompt "Rename demo.fmt/tag-line to demo.fmt/render-tag across src/demo/fmt.clj and src/demo/app.clj, fix format-price to divide by 100.0, update test/demo/app_test.clj to expect \"Total: $12.50\", and verify demo.app-test passes."
    :verify (fn [dir _res]
              (and (run-bb-test dir 'demo.app-test)
                   (not (str/includes? (slurp (str (fs/path dir "src/demo/fmt.clj"))) "tag-line"))
                   (str/includes? (slurp (str (fs/path dir "src/demo/app.clj"))) "render-tag")))}
   {:id "T4-feature"
    :prompt "Add (defn clamp [x lo hi] ...) to src/demo/math.clj (also fix sum-range), add a deftest clamp-test in test/demo/math_test.clj testing below/inside/above bounds, and verify demo.math-test passes."
    :verify (fn [dir _res]
              (let [r (proc/shell {:dir dir :out :string :err :string :continue true}
                                  "bb" "-cp" "src:test" "-e"
                                  "(require '[demo.math :as m] '[clojure.test :as t] '[demo.math-test]) (let [r (t/run-tests 'demo.math-test)] (assert (and (= 5 (m/clamp 5 0 10)) (= 0 (m/clamp -3 0 10)) (= 10 (m/clamp 99 0 10)) (zero? (:fail r)) (zero? (:error r)))))")]
                (zero? (:exit r))))}
   {:id "T5-search-patch"
    :prompt "Find the TODO in src/ and apply what it asks, remove the TODO comment, and verify demo.config-test passes."
    :verify (fn [dir _res]
              (and (run-bb-test dir 'demo.config-test)
                   (not (str/includes? (slurp (str (fs/path dir "src/demo/config.clj"))) "TODO"))))}])

(defn run-one-task [base-cfg {:keys [id prompt verify]}]
  (let [dir (setup-workspace!)
        t0 (System/currentTimeMillis)
        rounds (atom 0)
        cfg (-> base-cfg
                (assoc :cwd dir
                       :session/id (str "hc-" id "-" t0)
                       :session/shared? true
                       :max-tool-rounds 16
                       :repl/enforce false
                       :approval/mode :auto-all
                       :status/fn (fn [ev]
                                    (when (= :llm/request (:status ev))
                                      (swap! rounds inc)))))]
    (try
      (let [res (core/run-turn! cfg prompt)
            ms (- (System/currentTimeMillis) t0)
            tcalls (vec (or (:tool/results res) []))
            inner (reduce + 0 (map #(let [ic (:workflow/inner-calls %)]
                                      (cond (sequential? ic) (count ic)
                                            (number? ic) (long ic)
                                            :else 0))
                                   tcalls))
            errs (count (filter #(= :error (:status %)) tcalls))
            err-msgs (vec (take 2 (keep #(when (= :error (:status %))
                                           (str (:tool/name %) ": " (subs (str (or (:error/message %) (:stderr %) "")) 0 (min 90 (count (str (or (:error/message %) (:stderr %) "")))))))
                                        tcalls)))
            ok? (boolean (try (verify dir res) (catch Exception _ false)))
            tools-used (mapv :tool/name tcalls)]
        {:id id
         :pass? ok?
         :tool-calls (count tcalls)
         :inner-calls inner
         :rounds (max 1 @rounds)
         :errors errs
         :err-msgs err-msgs
         :ms ms
         :tools tools-used})
      (catch Exception e
        {:id id :pass? false :tool-calls 0 :rounds @rounds :errors 1
         :ms (- (System/currentTimeMillis) t0) :error (.getMessage e) :tools []})
      (finally
        (try (fs/delete-tree dir) (catch Exception _ nil))))))

(defn -main [& args]
  (let [mode-arg (first args)
        base-cfg (cond-> (config/load-config)
                   mode-arg (assoc :tools/mode (keyword mode-arg)))
        t0 (System/currentTimeMillis)
        futs (mapv #(future (run-one-task base-cfg %)) tasks)
        results (mapv deref futs)
        total-ms (- (System/currentTimeMillis) t0)
        passed (count (filter :pass? results))
        total-tc (reduce + 0 (map :tool-calls results))
        total-rounds (reduce + 0 (map :rounds results))
        total-errs (reduce + 0 (map :errors results))]
    (println (format "=== HILLCLIMB BENCHMARK (mode=%s, model=%s/%s) ==="
                     (name (or (:tools/mode base-cfg) :classic))
                     (name (or (:provider base-cfg) :default))
                     (:model base-cfg)))
    (doseq [{:keys [id pass? tool-calls rounds errors err-msgs ms tools error]} results]
      (println (format "  %-16s | %s | tools=%2d | rounds=%2d | errs=%d | %5dms | %s%s%s"
                       id (if pass? "PASS" "FAIL") tool-calls rounds errors ms
                       (pr-str tools)
                       (if (seq err-msgs) (str " ERRS:" (pr-str err-msgs)) "")
                       (if error (str " ERR:" error) ""))))
    (println (format "TOTAL: pass=%d/%d | total_tools=%d (mean=%.2f) | total_rounds=%d (mean=%.2f) | errs=%d | wall=%dms"
                     passed (count results)
                     total-tc (/ (double total-tc) (count results))
                     total-rounds (/ (double total-rounds) (count results))
                     total-errs total-ms))
    (when (< passed (count results))
      (System/exit 1))))

(apply -main *command-line-args*)
