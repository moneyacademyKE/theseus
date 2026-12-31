(ns bb-agent.repl-selector
  "Pure test-selector normalization and namespace fallback helpers for `repl_ops`."
  (:require [clojure.string :as str]
            [clojure.walk :as walk]))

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

;; Reloading a test ns first reloads its already-loaded upstream project
;; namespaces, deepest-first, so an edited dependency cannot survive in the
;; nREPL session as a stale function object (msg 3159 / msg 3163, 2026-12-31).
;; Project means file-backed (jar namespaces skipped); best-effort, bounded at
;; 64 namespaces: a dep that refuses to reload is skipped, never fatal.
;; Forward-direction sibling of reload-with-dependents! (ADR 0195).

(def ^:private upstream-dep-reload-template
  "Emitted form as DATA, not as a string template: NS-S / SRC-NS are substituted
   per call and the result is pr-str'd, so the code the nREPL session receives
   is exactly the form the reader accepted here. String interpolation into
   emitted Clojure is how the duplicate-key bug happened."
  '(let [root 'NS-S
         src 'SRC-NS
         sys? (fn [nm]
                (let [s (str nm)]
                  (or (= s "user")
                      (clojure.string/starts-with? s "clojure.")
                      (clojure.string/starts-with? s "babashka.")
                      (clojure.string/starts-with? s "sci."))))
         proj? (fn [nm]
                 (let [u (try (str (clojure.java.io/resource
                                    (str (clojure.string/replace (clojure.core/munge (str nm)) "." "/") ".clj")))
                              (catch Exception _e nil))]
                   (boolean (and u (clojure.string/starts-with? u "file:")))))
         ups (fn [t]
               (let [tn (find-ns t)]
                 (if-not tn
                   []
                   (->> (concat (vals (ns-aliases tn))
                                (keep (comp :ns meta) (vals (ns-refers tn))))
                        (keep (fn [o] (when o (ns-name o))))
                        (remove (fn [n] (= n t)))
                        (remove sys?)
                        (filter proj?)
                        distinct
                        sort
                        vec))))
         order (loop [stack [[root false]] seen #{} got []]
                 (if (empty? stack)
                   got
                   (let [n (first (peek stack))
                         done? (second (peek stack))
                         st (pop stack)]
                     (cond
                       done? (recur st seen (if (or (= n root) (= n src)) got (conj got n)))
                       (contains? seen n) (recur st seen got)
                       (>= (count got) 64) got
                       :else (recur (into (conj st [n true])
                                          (map (fn [d] [d false]) (ups n)))
                                    (conj seen n)
                                    got)))))]
     (doseq [d order] (try (require d :reload) (catch Exception _e nil)))))

(defn- upstream-dep-reload-form
  "Emitted nREPL form string: reload loaded upstream project deps, deepest-first."
  [ns-s src-ns]
  (-> (walk/postwalk-replace
       {'NS-S (symbol ns-s)
        'SRC-NS (when src-ns (symbol src-ns))}
       upstream-dep-reload-template)
      pr-str))

(defn ns-req-form [ns-s reload?]
  (let [src-ns (when (and reload? ns-s (str/ends-with? ns-s "-test"))
                 (subs ns-s 0 (- (count ns-s) 5)))
        src-reload (when (and src-ns (valid-sym-str? src-ns))
                     (str "(try (require '" src-ns " :reload) (catch Exception _e :no-src-ns)) "))
        dep-reload (when (and reload? ns-s (valid-sym-str? ns-s))
                     (str (upstream-dep-reload-form
                           ns-s (when (and src-ns (valid-sym-str? src-ns)) src-ns))
                          " "))]
    (str dep-reload src-reload "(require '" ns-s (when reload? " :reload") ")")))
