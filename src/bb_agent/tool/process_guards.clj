(ns bb-agent.tool.process-guards
  "Argument-type guards for bb-agent.tool.process.

  Prevents non-string tool arguments (e.g. a map where :cmd belongs, or a map
  inside :commands) from reaching CharSequence-hinted clojure.string fns and
  throwing ClassCastException. Rejects non-strings with structured error maps
  naming the offending argument and received type instead of silently coercing
  them with `str`."
  (:require [bb-agent.tool.common :as common]))

(defn value-type-name
  "Reader-facing name for the type of a value that should have been a string."
  [v]
  (cond
    (nil? v) "nil"
    (string? v) "string"
    (map? v) "map"
    (vector? v) "vector"
    (sequential? v) "sequential"
    (set? v) "set"
    (number? v) "number"
    (keyword? v) "keyword"
    (boolean? v) "boolean"
    (symbol? v) "symbol"
    :else (str (some-> v class .getSimpleName))))

(defn invalid-string-arg
  "Structured error for a string-typed argument that arrived as another type."
  [tool-name arg-kw value]
  (let [t (value-type-name value)]
    (common/error-result
     tool-name
     (str "Invalid :" (name arg-kw) " — expected a string, got " t
          ". Pass the value as a plain string (not a map, vector, number, or nil).")
     {:arg arg-kw
      :arg/type t
      :executed? false})))

(defn validate-batch-commands
  "Return a structured error if any non-nil element of `:commands` is not a
  string, else nil."
  [commands]
  (when-let [bad (first (keep-indexed (fn [i c]
                                        (when (and (some? c) (not (string? c)))
                                          {:index i :value c}))
                                      commands))]
    (let [t (value-type-name (:value bad))]
      (common/error-result
       "shell"
       (str "Invalid :commands[" (:index bad) "] — expected a string, got " t
            ". Pass each command as a plain string (not a map, vector, number, or nil).")
       {:arg :commands
        :arg/path (str ":commands[" (:index bad) "]")
        :arg/type t
        :executed? false}))))

(defn validate-shell-args
  "Validate top-level `shell` args before any string op or process spawn.
  Returns a structured error map on invalid types, or nil when valid."
  [args]
  (cond
    (not (map? args))
    (let [t (value-type-name args)]
      (common/error-result "shell"
                           (str "Invalid shell arguments — expected a map, got " t ".")
                           {:arg :args :arg/type t :executed? false}))

    (and (some? (:commands args)) (not (sequential? (:commands args))))
    (invalid-string-arg "shell" :commands (:commands args))

    (seq (:commands args))
    (validate-batch-commands (:commands args))

    (not (string? (:cmd args)))
    (invalid-string-arg "shell" :cmd (:cmd args))

    :else nil))

(defn validate-verify-cmd
  "Return an error receipt if `cmd` is not a string, else nil."
  [cmd]
  (when-not (string? cmd)
    {:ok? false :exit/code -1
     :error (str "Invalid verify_cmd — expected a string, got "
                 (value-type-name cmd) ".")}))
