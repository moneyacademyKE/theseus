(ns bb-agent.goal.predicates
  "The interpreted predicate DSL and progress signature calculation.
  Provides evaluation, structural validation, and signature hashing."
  (:require [clojure.string :as str]))

(defn valid?
  "Static structural check: is `pred` a well-formed predicate? Does NOT
  evaluate it (no world needed). Used by `validate-config` to reject
  malformed goals/integrity checks at load time."
  [pred]
  (cond
    (keyword? pred) true
    (map? pred)
    (let [op (:op pred)]
      (case op
        (:>= :<= := :not= :> :<) (and (:ref pred) (contains? pred :value))
        :exists  (boolean (:ref pred))
        :not     (valid? (:expr pred))
        :and     (and (coll? (:exprs pred)) (seq (:exprs pred))
                      (every? valid? (:exprs pred)))
        :or      (and (coll? (:exprs pred)) (seq (:exprs pred))
                      (every? valid? (:exprs pred)))
        false))
    :else false))

(defn- num-cmp
  "Fail-safe numeric comparison: a missing/non-numeric ref is treated as
  'not satisfied' (false) rather than throwing. Observers yield nil on
  failure, so a predicate must never crash the loop on a broken observer."
  [f cur value]
  (and (number? cur) (f cur value)))

(defn eval-pred
  "Pure interpreter over a world map. Returns boolean.
  Grammar: bare keyword, comparisons (:>= :<= := :not= :> :<), :exists, :not, :and, :or."
  [world pred]
  (cond
    (keyword? pred)
    (boolean (get world pred))

    (map? pred)
    (let [op     (:op pred)
          ref    (:ref pred)
          cur    (get world ref)]
      (case op
        :>=     (num-cmp >=  cur (:value pred))
        :<=     (num-cmp <=  cur (:value pred))
        :=      (=   cur (:value pred))
        :not=   (not= cur (:value pred))
        :>      (num-cmp >   cur (:value pred))
        :<      (num-cmp <   cur (:value pred))
        :exists (some? cur)
        :not    (not  (eval-pred world (:expr pred)))
        :and    (every? #(eval-pred world %) (:exprs pred))
        :or     (some   #(eval-pred world %) (:exprs pred))
        (throw (ex-info (str "Unknown predicate op: " op)
                        {:op op :pred pred}))))
    :else
    (throw (ex-info (str "Bad predicate: " (pr-str pred)) {:pred pred}))))

(defn integrity-violations
  "Returns a seq of violated integrity checks. Empty = all integrity checks hold."
  [world integrity-spec]
  (keep (fn [check]
          (when-not (eval-pred world check)
            {:check check}))
        (or integrity-spec [])))

(defn goal-met?
  "Does the world satisfy the goal predicate?"
  [world goal-spec]
  (eval-pred world goal-spec))

(def ^:private volatile-tokens
  "Tokens that change on every run without carrying any signal.

  A signature computed straight off observer stdout is never stable, so the
  stall guard can never fire: the observed 959-iteration runaway printed a
  fresh `/var/folders/.../gl-test17971247059788755609` each iteration and so
  looked like forward progress for eight hours and forty-five minutes. Two
  consecutive iterations differed at character 108 and nowhere else. Strip
  the noise, not the signal."
  [[#"/private/var/folders/[^\s\"')\]]*" "<tmp>"]
   [#"/var/folders/[^\s\"')\]]*" "<tmp>"]
   [#"/tmp/[^\s\"')\]]*" "<tmp>"]
   ;; ids with a 6+ digit run AND a letter (gl-test17971247059788755609).
   ;; A letter is required so a plain count (`100000`) stays signal.
   [#"(?=[A-Za-z0-9._-]*[A-Za-z])[A-Za-z0-9._-]*\d{6,}[A-Za-z0-9._-]*" "<id>"]
   ;; elapsed durations (412ms, 1.8s, 900us)
   [#"\b\d+(?:\.\d+)?(?:ms|us|ns|s)\b" "<dur>"]])

(defn- normalize
  "Strip volatile tokens from a world value, walking collections.
  Shape-preserving: strings stay strings, nil stays nil."
  [v]
  (cond
    (string? v) (reduce (fn [s [re repl]] (str/replace s re repl)) v volatile-tokens)
    (map? v)    (into (empty v) (map (fn [[k x]] [k (normalize x)])) v)
    (coll? v)   (mapv normalize v)
    :else       v))

(defn progress-sig
  "Compute the monotonic progress signature from a world map.
  Unchanged signature across iterations = no forward progress. Values are
  normalized first: an observer that prints a temp path, a pid-suffixed file
  or an elapsed duration yields a different string every iteration while the
  state it describes is byte-identical."
  [world progress-spec]
  (cond
    (keyword? progress-spec) (normalize (get world progress-spec))
    (coll?    progress-spec) (hash (mapv #(normalize (get world %)) progress-spec))
    :else                    (hash (normalize world))))
