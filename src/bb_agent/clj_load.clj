(ns bb-agent.clj-load
  "Load check behind the write seam (bd-978f).

   A delimiter-balanced file is not a loadable file. The form that cost a whole
   turn -- a defn whose docstring sits where the parameter vector belongs -- has
   every paren matched, reads happily through edamame, and then makes the macro
   treat that string as its arglist, so every later compile throws
   \"Don't know how to create ISeq from: clojure.lang.Symbol\" and each rerun in
   the same turn recompiles the same broken namespace.

   This namespace asks the question after \"does it parse\": does each form have
   the SHAPE its head requires. Structural only -- head, name, and parameter
   vector position -- never macroexpansion, because expanding inside a live nREPL
   resolves against whatever happens to be loaded already, and a gate whose
   verdict depends on REPL history is not a gate.

   Deliberately narrow, and lenient where leniency is cheap: it judges the defn
   family, binding vectors, record field vectors, and def-family names, and
   accepts everything else. Name and arity faults belong to
   clojure.core/require, which reports them loudly at load time; a write gate
   that guesses there blocks valid work (ADR 0122, bb-agent.parse-check)."
  (:require [bb-agent.parse-check :as pc]))

(def ^:private defn-heads
  "Heads whose body must open with a parameter vector or with arity clauses.
   deftest is absent on purpose: its body is assertions, not an arglist."
  #{"defn" "defn-" "defmacro" "defmacro-" "definline"})

(def ^:private bind-heads
  "Heads whose first argument must be a binding vector."
  #{"let" "loop" "letfn" "when-let" "if-let" "some-let" "when-first"
    "binding" "with-open" "with-local-vars" "doseq" "for" "dotimes"})

(def ^:private record-heads
  "Heads whose name is followed by a field vector."
  #{"defrecord" "deftype"})

(def ^:private named-heads
  "Heads whose name is the first non-metadata argument."
  #{"def" "defonce" "defmulti" "defmethod" "defproject"})

(def ^:private opaque-heads
  "Heads whose body is data or a directive: never judged, never walked."
  #{"comment" "quote" "var" "import" "require" "use"})

(defn- head-name [f]
  (when (symbol? (first f)) (name (first f))))

(defn- param-position? [x]
  (or (symbol? x) (sequential? x) (map? x)))

(defn- argvec-error
  "Rest-arg and destructuring shape. [& args] is legal Clojure: an ampersand with
   no fixed parameters before it is a variadic function, not a fault."
  [v]
  (let [items (vec v)
        bad (first (remove param-position? items))
        amps (keep-indexed (fn [i x] (when (and (symbol? x) (= "&" (name x))) i)) items)
        last-i (dec (count items))]
    (cond
      (some? bad)
      (str "parameter position holds " (pr-str bad)
           ", which is neither a symbol nor a destructuring form")
      (empty? amps) nil
      (> (count amps) 1) "only one & is allowed in a parameter vector"
      (some #(= % last-i) amps) "& must be followed by a rest-arg symbol"
      :else nil)))

(defn- clause? [c]
  (and (sequential? c) (some? (first c)) (vector? (first c))))

(defn- defn-error [f]
  (let [h (head-name f)
        after-h (drop 1 f)
        nm (first (remove map? after-h))
        body (->> (drop-while map? after-h) (drop 1) (drop-while #(or (string? %) (map? %))))]
    (cond
      (nil? nm) (str h " is missing its name")
      (not (symbol? nm)) (str h " name is " (pr-str nm) ", which is not a symbol")
      (empty? body) (str h " " nm " has no parameter vector")
      (vector? (first body)) (argvec-error (first body))
      (sequential? (first body))
      (if (every? clause? body)
        (some argvec-error (map first body))
        (str h " " nm " has an arity clause that does not open with a parameter vector: "
             (pr-str (first (remove clause? body)))))
      :else (str h " " nm " expects a parameter vector [args], found "
                 (pr-str (first body))))))

(defn- binding-error [f]
  (when-not (vector? (second f))
    (str (head-name f) " expects a binding vector, found " (pr-str (second f)))))

(defn- record-error [f]
  (let [h (head-name f)
        nm (second f)
        fields (nth f 2 nil)]
    (cond
      (not (symbol? nm)) (str h " name is " (pr-str nm) ", which is not a symbol")
      (not (vector? fields)) (str h " " nm " expects a field vector, found " (pr-str fields)))))

(defn- name-error [f]
  (let [h (head-name f)
        nm (first (remove map? (drop 1 f)))]
    (when (and (some? nm) (not (symbol? nm)))
      (str h " name is " (pr-str nm) ", which is not a symbol"))))

(defn- form-error [f]
  ;; Only LIST forms are calls. A vector is data with slots, so the binding vector
  ;; of (let [def (some? x)] def) holds a local NAMED def rather than a `def`
  ;; missing its symbol; judging vectors produced exactly that false positive in
  ;; the corpus sweep, which must report zero faults across sources that exist.
  (when (seq? f)
    (let [h (head-name f)]
      (cond
        (nil? h) nil
        (opaque-heads h) nil
        (defn-heads h) (defn-error f)
        (bind-heads h) (binding-error f)
        (record-heads h) (record-error f)
        (named-heads h) (name-error f)
        :else nil))))

(defn- walk
  "Faults in this form, then in its nested code. A form whose own head is broken
   reports once and is not descended into, so one typo yields one message instead
   of a cascade."
  [f]
  (if-not (sequential? f)
    []
    (let [h (head-name f)]
      (cond
        (and h (opaque-heads h)) []
        :else (if-let [e (form-error f)]
                [e]
                (into [] (comp (filter sequential?) (mapcat walk)) f))))))

(defn load-error
  "First load-shape fault among already-parsed forms, or nil. Public so a caller
   that has already parsed does not parse twice, and so the two gates cannot
   disagree about what is readable."
  [forms]
  (first (mapcat walk forms)))

(defn reason
  "The bare load-shape fault in this source, or nil. Public so every entry point
   words its OWN refusal: the write seam says the namespace will not load, the two
   eval seams say will not load, and none of them may call a fault a syntax error
   when the source parses cleanly. An UNPARSEABLE source has no reason to give
   here, because that verdict belongs to the delimiter gate."
  [source]
  (try
    (load-error (pc/parse-all source))
    (catch Throwable _
      nil)))

(defn load-check
  "Will this Clojure source actually load? {:ok? true} or {:ok? false :error str}.
   An UNPARSEABLE source is {:ok? true} here on purpose: that is the delimiter
   gate's verdict to give, and this function must not compete with it."
  [source]
  (if-let [e (reason source)]
    {:ok? false :error (str "the namespace will not load: " e)}
    {:ok? true}))
