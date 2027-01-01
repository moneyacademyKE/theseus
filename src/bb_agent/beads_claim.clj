(ns bb-agent.beads-claim
  "Typed witness claim kinds (bd-0b09).

   A witness is a CLAIM about what was observed, and the ledger used to treat
   any non-blank map as proof. blood-craft-anything's evidence.blood is the
   model: record_finding returns .None unless every cited ev-* id resolves to
   a real record, and it refuses an ambiguous citation
   (evidence.blood:277, evidence.blood:632).

   Claim kinds:
     :observed  a receipt - the command that ran and what it returned.
                Needs a non-blank :command and a concrete :exit.
     :inferred  a conclusion drawn from receipts. Needs a non-blank :basis.
                Never sufficient on its own to close a bead.
     :legacy    prose written before this gate existed. Grandfathered through
                the migration path, and recorded as grandfathered so the
                ledger says which witnesses were never typed.

   An :observed claim whose citations map two different ids to the SAME
   receipt is ambiguous and is refused: the citation does not identify one
   thing."
  (:require [clojure.string :as str]))

(def observed-kind :observed)
(def inferred-kind :inferred)
(def legacy-kind :legacy)
(def known-kinds #{observed-kind inferred-kind legacy-kind})

(def placeholder-witness-re
  #"(?i)^(?:todo|tbd|tba|wip|placeholder|pending|fixme|n/a|none|done|ok|\.{2,}|\?+)$")

(defn placeholder-witness-text?
  "True when `s` is blank or a non-evidential placeholder token (ADR 0227)."
  [s]
  (let [t (str/trim (str (or s "")))]
    (or (str/blank? t) (boolean (re-matches placeholder-witness-re t)))))

(defn valid-witness?
  "True when `witness` is a non-empty map containing at least one concrete
   (non-blank, non-placeholder) evidence value.

   This is the shape every witness had before typed claim kinds (bd-0b09): a map
   with at least one concrete value. It is deliberately NOT the whole gate - a
   well-shaped witness can still be refused by refuse-witness! below."
  [witness]
  (and (map? witness)
       (boolean (seq witness))
       (boolean (some (fn [[_ v]]
                        (cond
                          (string? v) (not (placeholder-witness-text? v))
                          (nil? v) false
                          :else true))
                      witness))))


(defn- non-blank-string? [v]
  (and (string? v) (not (str/blank? (str/trim v)))))

(defn concrete-exit?
  "True when the exit code is actually recorded. 0 counts; nil does not."
  [v]
  (cond
    (nil? v) false
    (number? v) true
    (string? v) (not (str/blank? (str/trim v)))
    :else true))

(defn citations
  "The claim's citations as {id receipt}. Accepts a map, or a vector of
   {:id :receipt} maps."
  [claim]
  (let [c (:citations claim)]
    (cond
      (map? c) (into {} (filter (fn [[k v]] (and (some? k) (some? v))) c))
      (sequential? c) (into {}
                            (keep (fn [e]
                                    (when (map? e)
                                      (let [id (or (:id e) (:citation e))]
                                        (when (some? id)
                                          [id (or (:receipt e) (:evidence e))]))))
                                  c))
      :else {})))

(defn ambiguous-citation?
  "True when two distinct citation ids resolve to the same receipt."
  [claim]
  (let [by-receipt (reduce (fn [acc [id receipt]]
                              (if (some? receipt)
                                (update acc (str receipt) (fnil conj []) id)
                                acc))
                            {}
                            (citations claim))]
    (boolean (some (fn [[_ ids]] (> (count ids) 1)) by-receipt))))

(defn claim-kind [claim]
  (when (map? claim) (:claim/kind claim)))

(defn claims
  "The claims carried by a witness. A witness with a :claims vector uses it
   verbatim; otherwise the witness itself is one claim."
  [witness]
  (if (and (map? witness) (sequential? (:claims witness)))
    (vec (:claims witness))
    [(or witness {})]))

(defn- observed-claim? [c] (= observed-kind (claim-kind c)))
(defn- inferred-claim? [c] (= inferred-kind (claim-kind c)))
(defn- legacy-claim? [c] (or (nil? (claim-kind c)) (= legacy-kind (claim-kind c))))

(defn legacy-prose?
  "True for a witness written before typed claims existed: no :claim/kind at
   all, or the explicit :legacy kind."
  [witness]
  (let [k (claim-kind witness)]
    (or (nil? k) (= legacy-kind k))))

(defn claim-refusal
  "nil when the claim is well formed, else {:reason :message}."
  [claim]
  (cond
    (ambiguous-citation? claim)
    {:reason :ambiguous-citation
     :message "citation is ambiguous: two ids resolve to the same receipt"}

    (observed-claim? claim)
    (cond
      (not (non-blank-string? (:command claim)))
      {:reason :observed-without-command
       :message "an :observed claim needs a non-blank :command"}
      (not (concrete-exit? (:exit claim)))
      {:reason :observed-without-exit
       :message "an :observed claim needs a concrete :exit"}
      :else nil)

    (inferred-claim? claim)
    (when-not (non-blank-string? (:basis claim))
      {:reason :inferred-without-basis
       :message "an :inferred claim needs a non-blank :basis"})

    (legacy-claim? claim) nil

    :else
    {:reason :unknown-claim-kind
     :message (str "unknown claim kind: " (pr-str (claim-kind claim))
                   " (known: " (pr-str known-kinds) ")")}))

(defn validate-witness
  "Decide whether `witness` may close a bead.

   Options:
     :legacy-grandfather?  true (default) lets a prose witness close a bead:
                           the migration path for the witnesses written before
                           this gate existed. Set false to refuse prose.

   Returns {:ok? true :status :verified :observed n :grandfathered bool} or
   {:ok? false :reason :message}."
  [witness {:keys [legacy-grandfather?] :or {legacy-grandfather? true}}]
  (let [cs (claims witness)]
    (if (empty? cs)
      {:ok? false :reason :empty-witness :message "witness carries no claim"}
      (let [refusals (keep claim-refusal cs)
            observed (filter observed-claim? cs)
            legacy (filter legacy-claim? cs)]
        (cond
          (seq refusals)
          {:ok? false :reason (:reason (first refusals)) :message (:message (first refusals))}

          (and (seq legacy) (not legacy-grandfather?))
          {:ok? false
           :reason :legacy-not-grandfathered
           :message "a prose witness may only close a bead under the migration flag"}

          (empty? observed)
          (if (seq legacy)
            {:ok? true :status :verified :observed 0 :grandfathered true}
            {:ok? false
             :reason :no-observed-claim
             :message "a witness needs at least one :observed claim: an :inferred claim alone cannot close a bead"})

          :else
          {:ok? true :status :verified :observed (count observed) :grandfathered false})))))

(defn refuse-witness!
  "Throw when `witness` may not close a bead.

   Prose is grandfathered through the migration path; an :inferred claim
   alone and an ambiguous citation are refused. The caller names the bead
   so the refusal says which one."
  [id witness]
  (let [r (validate-witness witness {:legacy-grandfather? true})]
    (when (and r (not (:ok? r)))
      (throw (ex-info (str "Bead " id " witness rejected: " (:message r))
                      {:id id :reason (:reason r) :witness witness})))))

(defn claim-kinds
  "The migration marker recorded on a closed bead: which claim kinds its
   witness actually carried. Prose shows up as :legacy-grandfathered, so the
   ledger says which witnesses were never typed."
  [witness]
  (let [r (validate-witness witness {:legacy-grandfather? true})]
    (cond-> []
      (pos? (or (:observed r) 0)) (conj :observed)
      (:grandfathered r) (conj :legacy-grandfathered))))

(defn observed-summary
  "The receipts the :observed claims of a witness carry."
  [witness]
  (into []
        (comp (filter observed-claim?)
              (map (fn [c] {:command (:command c) :exit (:exit c) :citations (citations c)})))
        (claims witness)))

(defn expired-lease?
  "True when a bead's in-progress lease has lapsed at `now-ms`."
  [b now-ms]
  (and (= :in-progress (:status b))
       (some? (:lease-until-ms b))
       (>= (long now-ms) (long (:lease-until-ms b)))))

(defn ready-eligible?
  "True when a bead may be worked right now: :open, or :in-progress whose
   lease expired. A lease-less :in-progress bead is claimable but NOT ready --
   it is an anomaly, not a queue entry."
  [b now-ms]
  (or (= :open (:status b)) (expired-lease? b now-ms)))

(defn claimable?
  "True when claim-bead! would let a worker take `b`: :open, or :in-progress
   whose lease is absent or lapsed."
  [b now-ms]
  (or (= :open (:status b))
      (and (= :in-progress (:status b))
           (or (nil? (:lease-until-ms b))
               (>= (long now-ms) (long (:lease-until-ms b)))))))
