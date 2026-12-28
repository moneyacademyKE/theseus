(ns bb-agent.repl-selector
  "Pure test-selector normalization and namespace fallback helpers for `repl_ops`."
  (:require [clojure.string :as str]))

(defn valid-sym-str? [s]
  (boolean (and (string? s)
                (re-matches #"[A-Za-z*+!_?$%&=<>-][A-Za-z0-9*+!_?$%&=<>.:/-]*" s))))

(defn sym-str
  "Coerce a string or symbol selector to a trimmed non-empty string, stripping a
   stray leading quote if present (e.g. \"'bb-agent.core\" -> \"bb-agent.core\")."
  [x]
  (let [s (cond
            (string? x) (str/trim x)
            (symbol? x) (str x)
            :else nil)
        s (when (and s (not (str/blank? s)))
            (if (and (> (count s) 1) (str/starts-with? s "'"))
              (subs s 1)
              s))]
    (not-empty s)))

(defn ns-like-sym?
  "True when `s` looks like a Clojure namespace name (valid symbol, no `/`,
   contains `.` internally, e.g. `bb-agent.core` or `demo.calc-test`)."
  [s]
  (and (valid-sym-str? s)
       (not (str/includes? s "/"))
       (str/includes? s ".")
       (not (str/starts-with? s "."))
       (not (str/ends-with? s "."))))

(defn extract-ns-target
  "If `s` is a bare namespace-like symbol (`demo.a-test`) or a qualified
   `ns-a/ns-b` where the right-hand side is namespace-like (`demo.a-test/demo.b-test`),
   return the target namespace string; otherwise nil."
  [s]
  (when (string? s)
    (let [parts (str/split s #"/" -1)]
      (cond
        (and (= 1 (count parts)) (ns-like-sym? (first parts)))
        (first parts)

        (and (= 2 (count parts))
             (valid-sym-str? (first parts))
             (ns-like-sym? (second parts)))
        (second parts)

        :else nil))))

(defn fallback-ns-from-args
  "When `:ns` and `:file` are omitted on a test call, accept a bare namespace
   name passed in `:symbol` or `:code` (e.g. `bb-agent.core-test`)."
  [code sym]
  (some (fn [cand]
          (let [s (sym-str cand)]
            (when (and (valid-sym-str? s) (not (str/includes? s "/")))
              s)))
        [sym code]))

(defn selected-test-vars [vars var ns-s]
  (let [vars* (cond
                (nil? vars) nil
                (sequential? vars) vars
                (or (string? vars) (symbol? vars)) (when-let [s (sym-str vars)] [s])
                :else ::invalid)]
    (cond
      (nil? vars) nil
      (some? var) {:error "Choose either :var or :vars, not both"}
      (or (= ::invalid vars*)
          (not (<= 1 (bounded-count 33 vars*) 32)))
      {:error ":vars requires 1–32 test names"}
      :else
      (let [names (mapv sym-str vars*)
            ns-targets (when (every? some? names)
                         (let [ts (mapv extract-ns-target names)]
                           (when (every? some? ts)
                             (vec (distinct ts)))))]
        (if (seq ns-targets)
          {:ns (first ns-targets) :ns-targets ns-targets :normalized-from names}
          (let [ns-s* (sym-str ns-s)
                target (or ns-s* (some #(when (and % (str/includes? % "/"))
                                          (first (str/split % #"/" 2))) names))
                parts (mapv #(when % (str/split % #"/" -1)) names)]
            (cond
              (or (not (valid-sym-str? target)) (str/includes? target "/"))
              {:error ":vars needs a namespace via a qualified name, :ns, or :file"}
              (not-every? (fn [p]
                            (and (valid-sym-str? (peek p))
                                 (or (= 1 (count p)) (and (= 2 (count p)) (= target (first p))))))
                          parts)
              {:error "All :vars entries must be valid test names in the same namespace"}
              :else
              (let [qualified (mapv #(str target "/" (peek %)) parts)]
                (if (= (count qualified) (count (distinct qualified)))
                  {:ns target :qualified qualified}
                  {:error ":vars contains duplicate test names"})))))))))

(defn selected-test-form [qualified]
  (str "(let [targets '" (pr-str (mapv symbol qualified))
       "      resolved (mapv resolve targets)"
       "      missing (first (keep (fn [[s v]] (when-not (:test (meta v)) s))"
       "                           (map vector targets resolved)))]"
       " (if missing {:error (str \"Selected test not found or not a clojure.test test: \" missing"
       "                          (when (clojure.string/includes? (name missing) \".\")"
       "                            (str \" (hint: '\" (name missing) \"' looks like a namespace — pass :ns \\\"\" (name missing) \"\\\" instead of a qualified var)\")))}"
       "  (binding [clojure.test/*report-counters* (ref clojure.test/*initial-report-counters*)]"
       "   (clojure.test/test-vars resolved)"
       "   @clojure.test/*report-counters*)))"))

(defn ns-req-form [ns-s reload?]
  (let [src-ns (when (and reload? ns-s (str/ends-with? ns-s "-test"))
                 (subs ns-s 0 (- (count ns-s) 5)))
        src-reload (when (and src-ns (valid-sym-str? src-ns))
                     (str "(try (require '" src-ns " :reload) (catch Exception _e :no-src-ns)) "))]
    (str src-reload "(require '" ns-s (when reload? " :reload") ")")))
