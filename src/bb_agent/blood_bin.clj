(ns bb-agent.blood-bin
  "One seam for resolving a native Blood kernel binary, with provenance.

  Every `blood_*.clj` adapter carried its own copy of the same precedence rule
  ((:bin opts) > $ENV > default) and threw away which rung fired. Provenance is
  the answer to \"which lever moved this call\": a deploy-time env toggle is
  only an A/B lever if the receipt names the lever that was pulled.

  Data, not mechanism: `resolve` returns a map; `resolve-bin` narrows it to the
  path for callers that only need to exec something."
  (:refer-clojure :exclude [resolve])
  (:require [clojure.string :as str]))

(defn- non-blank [s]
  (when (and (string? s) (not (str/blank? s))) s))

(defn- path-of [x]
  (cond (fn? x) (x) (string? x) x :else nil))

(defn resolve
  "Resolve a Blood binary and say which rung fired.

  Precedence: (:bin opts) > (get env env-var) > default-bin (string or 0-arg fn).

  Returns {:bin path :source (:opt|:env|:default) :env-var name :overridden? bool}."
  [opts env env-var default-bin]
  (let [from-opt (non-blank (:bin (when (map? opts) opts)))
        from-env (non-blank (get (or env {}) env-var))
        fallback (path-of default-bin)]
    (cond
      from-opt {:bin from-opt :source :opt :env-var env-var :overridden? true}
      from-env {:bin from-env :source :env :env-var env-var :overridden? true}
      :else {:bin fallback :source :default :env-var env-var :overridden? false})))

(defn resolve-bin
  "The path alone, for exec callers."
  [opts env env-var default-bin]
  (:bin (resolve opts env env-var default-bin)))

(defn stamp
  "Attach provenance to a receipt so a degraded call shows which lever fired.
  Merges {:bin :bin-source :bin-env-var :bin-overridden?}."
  [receipt {:keys [bin source env-var overridden?]}]
  (assoc receipt
         :bin bin
         :bin-source source
         :bin-env-var env-var
         :bin-overridden? (boolean overridden?)))

(defn provenance
  "The provenance subset of a resolve map — for stamping into receipts."
  [{:keys [bin source env-var overridden?]}]
  {:bin bin :bin-source source :bin-env-var env-var :bin-overridden? (boolean overridden?)})
