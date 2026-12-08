(ns bb-agent.skill-trust
  "95% Wilson lower-bound skill trust scoring & quarantine gate
   (ported from OpenCrabs `skill_trust.sh` / `AGENTS.md`, ADR 0117).
   Prevents small lucky runs (e.g. 3/3) from being treated as trusted and
   flags quarantined third-party skills before execution."
  (:require [babashka.fs :as fs]
            [bb-agent.atomic-io :as aio]
            [bb-agent.config :as config]))

(def ^:private z-95 1.959963984540054)
(def ^:private max-outcome-records 1000)

(defn outcomes-file []
  (fs/path (config/home) "state" "skill-outcomes.edn"))

(defn wilson-lower-bound
  "Compute the 95% Wilson score interval lower bound for `ok` successes out of `total`."
  [ok total]
  (let [n (double (or total 0))
        k (double (or ok 0))]
    (if (<= n 0.0)
      0.0
      (let [p (/ k n)
            z2 (* z-95 z-95)
            denom (+ 1.0 (/ z2 n))
            center (+ p (/ z2 (* 2.0 n)))
            margin (* z-95 (Math/sqrt (/ (+ (* p (- 1.0 p)) (/ z2 (* 4.0 n))) n)))]
        (max 0.0 (/ (- center margin) denom))))))

(defn classify-tier
  "Classify a skill's trust tier from `ok` successes out of `total` trials:
   - :new          (< 5 trials)
   - :trusted      (>= 5 trials AND Wilson >= 0.60)
   - :provisional  (>= 5 trials AND Wilson >= 0.40)
   - :low          (>= 5 trials AND Wilson < 0.40)"
  [ok total]
  (let [n (long (or total 0))
        w (wilson-lower-bound ok n)]
    (cond
      (< n 5) :new
      (>= w 0.60) :trusted
      (>= w 0.40) :provisional
      :else :low)))

(defn quarantined?
  "True when a skill map carries `:trust :quarantined`."
  [skill-map]
  (= :quarantined (:trust skill-map)))

(defn load-outcomes []
  (let [raw (aio/read-edn-safe (outcomes-file) [])]
    (if (sequential? raw) (vec raw) [])))

(defn record-outcome!
  "Append one skill execution outcome to `<home>/state/skill-outcomes.edn`."
  ([skill-name success?] (record-outcome! skill-name success? nil))
  ([skill-name success? note]
   (let [entry (cond-> {:skill (str skill-name)
                        :success? (boolean success?)
                        :at (str (java.time.Instant/now))}
                 (seq (str note)) (assoc :note (str note)))]
     (aio/update-edn!
      (outcomes-file)
      []
      (fn [cur]
        (let [v (conj (if (sequential? cur) (vec cur) []) entry)]
          (if (> (count v) max-outcome-records)
            (vec (take-last max-outcome-records v))
            v))))
     entry)))

(defn trust-report
  "Aggregate `<home>/state/skill-outcomes.edn` into `{skill-name {:total :ok :wilson :tier}}`."
  []
  (into {}
        (for [[sk rows] (group-by :skill (load-outcomes))]
          (let [total (count rows)
                ok (count (filter :success? rows))
                w (wilson-lower-bound ok total)]
            [sk {:total total
                 :ok ok
                 :wilson w
                 :tier (classify-tier ok total)}]))))
