(ns bb-agent.parse-check
  "Syntax-only Clojure parse policy behind the pre-write gate (ADR 0122).

   `bb-agent.repl/parse-check-clojure` is what every `.clj`/`.cljc`/`.cljs`/`.bb`
   edit passes through before it reaches disk. Edamame resolves `::alias/kw`
   eagerly, and an alias it cannot see is a NAME-resolution question, not a
   delimiter fault — yet the gate refused unmodified, suite-green files for
   exactly that (`file_search.clj:228` -> \"Alias `common` not found\"), so every
   edit into a file using `::alias/kw` was a coin flip.

   The shape is measured, not assumed (against Babashka's built-in edamame):
   `:auto-resolve` accepts a MAP or a FUNCTION, the `:aliases` key inside the map
   is IGNORED (map form still throws), and only the function form answers unknown
   aliases. So the gate hands edamame a function seeded from the source's own
   `(ns ...)` require clauses, answering an unknown alias with a placeholder.

   Deliberately lenient: a typo'd alias is `clojure.core/require`'s problem to
   catch at load time, where the failure is loud and correct. A syntax gate that
   guesses at semantics is a gate that blocks valid work. Real delimiter faults
   still refuse through `bb-agent.clj-delims/enrich-parse-error`, unchanged."
  (:require [clojure.string :as str]
            [edamame.core :as edamame]))

(def placeholder-ns
  "Namespace answered for any alias the source does not declare. The gate's
   verdict depends on readability, never on which namespace is returned."
  'bb-agent.parse-check.probe)

(def ^:private require-clause-re
  "Bare `[a.b.c]` and `[a.b.c :as d]` clauses as they appear under `:require`
   or `:use` in an `(ns ...)` form. A bare clause aliases to its full namespace
   name, matching what `require` does."
  #"\[\s*([A-Za-z][A-Za-z0-9.*\-]*)\s*(?::as\s+([A-Za-z][A-Za-z0-9_\-]*))?")

(defn declared-aliases
  "Alias map declared by the source's own `(ns ...)` require clauses, so the
   common case resolves against what the author actually wrote rather than a
   placeholder. Named to avoid shadowing `clojure.core/ns-aliases`. Empty map,
   never nil, when the source declares no `(ns ...)` form."
  [source]
  (let [s (str (or source ""))]
    (if-let [i (str/index-of s "(ns ")]
      (reduce (fn [m [_ full alias]]
                (let [sym (symbol full)]
                  (assoc m (symbol (or alias (name sym))) sym)))
              {}
              (re-seq require-clause-re (subs s i)))
      {})))

(defn resolve-alias
  "The `:auto-resolve` target for `alias-sym`: its declared namespace, else
   `placeholder-ns`. Total by construction — it never throws."
  [aliases alias-sym]
  (get aliases alias-sym placeholder-ns))

(defn parse-all
  "Parse every form in `source`, resolving aliases leniently. Returns a seq of
   forms; throws exactly when the source is not readable Clojure."
  ([source] (parse-all source (declared-aliases source)))
  ([source aliases]
   (edamame/parse-string-all
    (str (or source ""))
    {:all true
     :readers (fn [_] identity)
     :auto-resolve (fn [alias-sym] (resolve-alias aliases alias-sym))})))
