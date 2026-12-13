(ns bb-agent.equity-rotation-score
  "Marking the board to market.

  A four-hourly prediction nobody scores is a horoscope with better typography.
  This namespace is the accounting: price the previous board's published calls
  against current marks, derive a one-line autopsy from stored facts, and move
  at most one weight — bounded, floored, and only when the sample earns it.

  Two rules keep it honest:

  - Absence is data. A component that fired in every call has no contrast, so
    it cannot be blamed for the outcome; neither can one that fired once. When
    nothing discriminates, the autopsy says the side was the error instead of
    inventing a culprit.
  - The prior board is never edited. The ledger is append-only and the autopsy
    cites the board it scored by timestamp, so a call cannot be retro-fitted
    into looking better than it was."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [babashka.fs :as fs]))

;; ------------------------------------------------------------------- policy

(def min-sample
  "Priced calls needed before any weight may move. Eight is arbitrary but fixed
  in advance, which is the point: the threshold must not be discovered after a
  bad run."
  8)

(def min-fired
  "A condition seen once is a coincidence wearing a label."
  2)

(def weight-floor
  "A component may be demoted, never deleted — deleting it removes the next
  board's ability to test whether the demotion was right."
  0.5)

(def max-step
  "One nudge per run, at most 10%. Aggressive reweighting on a handful of
  four-hourly calls is how a ranking learns to fit noise."
  0.10)

(def ledger-cap 500)

;; ------------------------------------------------------------------- pricing

(defn call-pnl
  "Percent earned by the call if held to the mark. Shorts invert.
  Returns nil — never zero — when there is nothing to price, because a missing
  mark reported as 0.0% is a lie that averages cleanly."
  [{:keys [side entry]} mark]
  (when (and (some? mark) (some? entry) (not (zero? (double entry))))
    (let [move (* 100.0 (/ (- (double mark) (double entry)) (double entry)))]
      (if (= :short side) (- move) move))))

;; ------------------------------------------------------------------- scoring

(defn- mean [xs]
  (when (seq xs) (/ (reduce + 0.0 (map double xs)) (count xs))))

(defn- side-calls [board]
  (concat (map #(assoc % :side :short) (:shorts board))
          (map #(assoc % :side :long) (:longs board))))

(defn score-board
  "Price every call on the previous board against current marks.
  Returns nil when there is no board or nothing priceable — the first run has
  no history, and inventing one would be the exact dishonesty this loop exists
  to prevent."
  [{:keys [board marks]}]
  (when board
    (let [calls (side-calls board)
          priced (vec (keep (fn [c]
                              (when-let [m (get marks (:sym c))]
                                (when-let [p (call-pnl c m)]
                                  (assoc c :mark m :pnl p))))
                            calls))
          missing (->> calls
                       (remove #(contains? marks (:sym %)))
                       (map :sym)
                       vec)]
      (when (seq priced)
        {:at (:at board)
         :rows priced
         :by-side (into {}
                        (for [s [:short :long]]
                          (let [ps (map :pnl (filter #(= s (:side %)) priced))]
                            [s {:n (count ps) :mean (mean ps)}])))
         :n (count priced)
         :net (mean (map :pnl priced))
         :mean-abs (mean (map #(Math/abs (double (:pnl %))) priced))
         :max-abs (reduce max 0.0 (map #(Math/abs (double (:pnl %))) priced))
         :missing missing}))))

;; ----------------------------------------------------------------- blindspot

(defn- fired-components [row]
  (->> (:components row) (filter :ok?) (map :label)))

(defn blindspot
  "Which stated condition keeps appearing in losing calls, and by how much those
  calls underperformed the calls without it. Needs contrast: a component that
  fired in every call cannot be blamed, because there is nothing to compare it
  against — and a condition that fired once is not a pattern."
  [scored]
  (when (and scored (>= (:n scored) min-sample))
    (let [rows (:rows scored)
          stats (for [l (distinct (mapcat fired-components rows))
                      :let [with (filter #(some #{l} (fired-components %)) rows)
                            without (remove #(some #{l} (fired-components %)) rows)
                            fw (mean (map :pnl with))
                            aw (mean (map :pnl without))]
                      :when (and (>= (count with) min-fired)
                                 (seq without)
                                 (< (double fw) (double aw)))]
                  {:label l
                   :n-fired (count with)
                   :fired-mean fw
                   :absent-mean aw})]
      (first (sort-by (fn [{:keys [fired-mean absent-mean]}]
                        (- (double absent-mean) (double fired-mean)))
                      stats)))))

;; ------------------------------------------------------------------- autopsy

(defn- pct1 [x]
  (if (some? x) (format "%+.2f%%" (double x)) "n/a"))

(defn- mag
  "A magnitude carries no sign. 'mean absolute +0.13%' reads like a claim
  about direction that was never made."
  [x] (if (some? x) (format "%.2f%%" (double x)) "n/a"))

(defn- names [rows]
  (str/join ", " (map (fn [r] (str (str/replace (:sym r) "USDT" "") " " (pct1 (:pnl r))))
                      rows)))

(defn- losing-side
  "A side whose every call lost. Naming a component in that case would be false
  precision — the error was the direction, not the ingredients."
  [rows]
  (first (for [s [:short :long]
               :let [ps (map :pnl (filter #(= s (:side %)) rows))]
               :when (and (seq ps) (every? neg? ps))]
           {:side s :n (count ps) :mean (mean ps)})))

(defn autopsy
  "One line. What was called, what it paid, and — only if the sample earns it —
  the component or the side actually responsible."
  [scored]
  (when scored
    (let [rows (:rows scored)
          shorts (filter #(= :short (:side %)) rows)
          longs (filter #(= :long (:side %)) rows)
          sides (cond-> []
                  (seq shorts) (conj (str "shorts " (names shorts)))
                  (seq longs) (conj (str "longs " (names longs))))
          base (str "Prior board (" (:at scored) ") marked: " (str/join "; " sides)
                    " — net " (pct1 (:net scored)) " across " (:n scored)
                    " call" (when (not= 1 (:n scored)) "s"))
          bs (blindspot scored)
          ls (losing-side rows)]
      (cond
        (< (:n scored) min-sample)
        ;; Below the floor no single component can be blamed, but the
        ;; MAGNITUDE is still a fact and often the real finding: if the
        ;; calls moved less than the board's own ranking resolution, the
        ;; horizon is the blindspot, not the weights.
        (str base ". Too few calls to blame a component — but the size "
             "of the move is a finding: mean absolute " (mag (:mean-abs scored))
             ", largest " (mag (:max-abs scored)) ". At a four-hour horizon "
             "that is inside the noise, so the honest reading is that the "
             "horizon is the weak part, not the weights.")

        bs
        (str base ". Blindspot: '" (:label bs) "' fired in " (:n-fired bs)
             " calls averaging " (pct1 (:fired-mean bs)) " against "
             (pct1 (:absent-mean bs)) " when absent — that component is not the "
             "edge it was scored as.")

        ls
        (str base ". Every " (name (:side ls)) " call lost (mean "
             (pct1 (:mean ls)) ") — the direction was the error, not the "
             "ingredients.")

        :else
        (str base ". No component discriminated winners from losers.")))))

;; ---------------------------------------------------------------- adaptation

(defn adapt-weights
  "Demote at most one component by at most max-step, floored at weight-floor.
  Returns the new weights plus the basis, so a future reader can see exactly
  what moved and why instead of finding an unexplained ranking."
  [weights scored]
  (let [bs (blindspot scored)]
    (if-not bs
      {:weights weights
       :nudges []
       :basis (if (< (or (:n scored) 0) min-sample)
                (str "held — " (or (:n scored) 0) " priced calls is under the "
                     min-sample "-call floor")
                "held — no component discriminated winners from losers")}
      (let [label (:label bs)
            from (double (get weights label 1.0))
            to (max weight-floor (- from (* from max-step)))]
        (if (>= (- from to) 1e-9)
          {:weights (assoc weights label to)
           :nudges [{:label label :from from :to to
                     :fired-mean (:fired-mean bs)
                     :absent-mean (:absent-mean bs)
                     :n-fired (:n-fired bs)}]
           :basis (str "'" label "' fired in " (:n-fired bs) " calls averaging "
                       (pct1 (:fired-mean bs)) " vs " (pct1 (:absent-mean bs))
                       " when absent; weight " (format "%.2f" from) " -> "
                       (format "%.2f" to))}
          {:weights weights
           :nudges []
           :basis (str "'" label "' is already at the " weight-floor " floor")})))))

(defn score-of
  "Weighted share of satisfied components, 0–100. A zero weight also leaves the
  denominator, so demoting a component does not silently rescale the ranking."
  [components weights]
  (let [ws (->> components
                (map (fn [c] [c (double (get weights (:label c) (:weight c 1.0)))]))
                (remove (fn [[_ w]] (zero? w))))
        total (reduce + 0.0 (map second ws))]
    (when (pos? total)
      (* 100.0 (/ (reduce + 0.0 (map (fn [[c w]] (if (:ok? c) w 0.0)) ws))
                  total)))))

;; -------------------------------------------------------------------- ledger

(defn read-ledger
  "Append-only history of published boards. A corrupt file reads as empty — the
  board must still publish rather than dying on its own memory."
  [path]
  (if (and (fs/exists? path) (pos? (fs/size path)))
    (try
      (let [v (edn/read-string (slurp (fs/file path)))]
        (if (vector? v) v []))
      (catch Exception _ []))
    []))

(defn previous
  "The last board actually published — the one this run must score.
  Tolerates both shapes the file has legitimately held: a vector of boards
  (what record! writes) and a single bare board (what a hand-seed writes).
  peek on a map returns an entry, which would silently score nothing."
  [path]
  (let [led (read-ledger path)]
    (cond (vector? led) (peek led)
          (map? led) led
          :else nil)))

(defn record!
  "Append a board, trimmed to the newest `cap` entries: an unbounded ledger
  eventually costs more to parse than the loop is worth."
  ([path board] (record! path board ledger-cap))
  ([path board cap]
   (let [led (conj (vec (read-ledger path)) board)
         led (if (> (count led) cap) (vec (take-last cap led)) led)]
     (fs/create-dirs (fs/parent path))
     (spit (fs/file path) (pr-str led))
     board)))
