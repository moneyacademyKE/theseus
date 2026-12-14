(ns bb-agent.equity-rotation-score
  "Paper accounting for published boards. The 4h publishing clock and 24h
  outcome clock are independent. Original calls and reviews live in the same
  ledger, and only complete, comparable reviews can train the next board."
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
(def minute-ms 60000)
(def horizon-ms (* 24 60 minute-ms))
(def max-exit-age-ms (* 5 minute-ms))

;; ------------------------------------------------------------------- pricing

(defn- valid-price? [x]
  (and (number? x) (Double/isFinite (double x)) (pos? x)))

(defn entry-quote
  "Validate the timestamped Binance last trade against the board snapshot."
  [as-of-ms {:keys [price time]}]
  (let [px (parse-double (str price))]
    (when (and (integer? time) (<= (- as-of-ms max-exit-age-ms) time as-of-ms)
               (valid-price? px))
      {:entry px :entry-ms time})))

(defn call-pnl
  "Gross, unlevered directional percent change. A missing/invalid price is not zero."
  [{:keys [side entry]} mark]
  (when (and (#{:short :long} side) (valid-price? entry) (valid-price? mark))
    (let [move (* 100.0 (/ (- (double mark) (double entry)) (double entry)))]
      (if (= :short side) (- move) move))))

(defn cutoff-price
  "Latest actual trade close from a completed Binance 1m bar strictly before
  the cutoff. Do not use an empty bar's carried close or backfill with stale tape."
  [cutoff bars]
  (some (fn [bar]
          (let [p (parse-double (str (nth bar 4 nil)))] (when (valid-price? p) p)))
        (->> bars
             (filter (fn [bar]
                       (let [end (nth bar 6 nil) trades (nth bar 8 nil)]
                         (and (integer? end) (integer? trades) (pos? trades)
                              (<= (- cutoff max-exit-age-ms) end (dec cutoff))))))
             (sort-by #(nth % 6) >))))

;; ------------------------------------------------------------------- scoring

(defn- mean [xs]
  (when (seq xs) (/ (reduce + 0.0 (map double xs)) (count xs))))

(defn- side-calls [board]
  (concat (map #(assoc % :side :short) (:shorts board))
          (map #(assoc % :side :long) (:longs board))))

(defn score-board
  "Price a board against supplied exit prices. Nil when no call can be priced."
  [{:keys [board marks]}]
  (when board
    (let [calls (side-calls board)
          priced (vec (keep (fn [c]
                              (when-let [m (get marks (:sym c))]
                                (when-let [p (call-pnl c m)]
                                  (assoc c :mark m :pnl p))))
                            calls))
          missing (mapv :sym (remove #(call-pnl % (get marks (:sym %))) calls))]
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

(defn blindspot
  "Compare a losing trigger with explicitly false instances of that trigger on
  the same side. Unavailable inputs and the other side are not controls."
  [{:keys [n rows missing]}]
  (when (and (>= (or n 0) min-sample) (empty? missing))
    (let [groups (group-by (juxt :side :label)
                           (for [{:keys [side pnl components]} rows
                                 {:keys [ok?] :as c} components
                                 :when (boolean? ok?)]
                             (assoc c :side side :pnl pnl)))
          stats (for [[[side label] observations] groups
                      :let [{fired true absent false} (group-by :ok? observations)]
                      :when (and (>= (count fired) min-fired)
                                 (>= (count absent) min-fired))
                      :let [fw (mean (map :pnl fired)) aw (mean (map :pnl absent))]
                      :when (< fw (min aw 0.0))]
                  {:side side :label label :nominal (:weight (first fired) 1.0)
                   :n-fired (count fired) :fired-mean fw :absent-mean aw})]
      (first (sort-by (juxt #(- (:fired-mean %) (:absent-mean %)) :label :side) stats)))))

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
  "A side whose every priced call lost. Descriptive, not a causal diagnosis."
  [rows]
  (first (for [s [:short :long]
               :let [ps (map :pnl (filter #(= s (:side %)) rows))]
               :when (and (seq ps) (every? neg? ps))]
           {:side s :n (count ps) :mean (mean ps)})))

(defn autopsy
  "One line of paper results. Partial boards have no whole-board verdict."
  [scored]
  (when scored
    (let [rows (:rows scored)
          shorts (filter #(= :short (:side %)) rows)
          longs (filter #(= :long (:side %)) rows)
          sides (cond-> []
                  (seq shorts) (conj (str "shorts " (names shorts)))
                  (seq longs) (conj (str "longs " (names longs))))
          base (str (when (:24h? scored) "24h ") "Autopsy (" (:at scored) "): "
                    (str/join "; " sides))
          ls (losing-side rows)]
      (if (seq (:missing scored))
        (str base " (gross); no board verdict — no usable price for "
             (str/join ", " (:missing scored)) ".")
        (str base " — equal-weight gross paper " (pct1 (:net scored))
             " before fees, spread and funding."
             (when ls (str " Every " (name (:side ls)) " call lost (mean "
                           (pct1 (:mean ls)) ")."))
             (when-not (:24h? scored)
               (cond
                 (< (:n scored) min-sample)
                 (str " Too few calls to blame a component (mean absolute "
                      (mag (:mean-abs scored)) ").")
                 :else
                 (when-let [bs (blindspot scored)]
                   (str " '" (:label bs) "' underperformed its same-side comparison.")))))))))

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
            from (double (get weights label (:nominal bs)))
            to (max weight-floor (- from (* from max-step)))]
        (if (>= (- from to) 1e-9)
          {:weights (assoc weights label to)
           :nudges [{:label label :from from :to to
                     :fired-mean (:fired-mean bs)
                     :absent-mean (:absent-mean bs)
                     :n-fired (:n-fired bs)}]
           :basis (str "'" label "' averaged " (pct1 (:fired-mean bs)) " vs "
                       (pct1 (:absent-mean bs)) " in same-side calls without it; weight "
                       (format "%.2f" from) " → " (format "%.2f" to))}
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

;; ------------------------------------------------------------------- review

(defn due-boards
  "Only forecasts published on the 24h policy; present before maturity and
  already-settled predictions cannot be judged again."
  [ledger now-ms]
  (let [settled (into #{} (map :as-of-ms) (mapcat :reviews ledger))]
    (->> ledger
         (filter #(and (integer? (:as-of-ms %)) (seq (side-calls %))
                       (<= (+ (:as-of-ms %) horizon-ms) now-ms)
                       (not (contains? settled (:as-of-ms %)))))
         (sort-by :as-of-ms)
         vec)))

(defn settle-board
  "Call the historical price function at the original cutoff, not this run's
  time. Even an unpriceable board gets a review, never a synthetic return."
  [{:keys [as-of-ms at weights] :as board} price-at]
  (let [due (+ as-of-ms horizon-ms)
        syms (distinct (map :sym (side-calls board)))
        marks (into {} (map (fn [sym] [sym (price-at sym due)])) syms)]
    {:as-of-ms as-of-ms :at at :due-ms due :weights weights
     :scored (some-> (score-board {:board board :marks marks}) (assoc :24h? true))}))

(defn learning-sample
  "Pool complete, nonoverlapping 24h windows under the current weights. Once
  weights move, no observation from the old policy can push them down again."
  [reviews weights]
  (let [eligible (filter #(and (= weights (:weights %)) (:scored %)
                               (empty? (get-in % [:scored :missing]))) reviews)
        boards (reduce (fn [acc review]
                         (if (or (empty? acc) (<= (:due-ms (peek acc)) (:as-of-ms review)))
                           (conj acc review) acc))
                       [] (sort-by :as-of-ms eligible))
        rows (vec (mapcat #(get-in % [:scored :rows]) boards))]
    {:n (count rows) :rows rows :board-count (count boards)}))

(defn- review-line [{:keys [at scored]}]
  (or (autopsy scored) (str "24h Autopsy (" at "): no usable exit prices; no verdict.")))

(defn review-cycle
  "Produces the audit and proposed weights, without writing anything. The
  caller records them with the next board only on confirmed publication."
  [ledger weights now-ms settle]
  (let [prior (mapcat :reviews ledger)
        reviews (mapv settle (due-boards ledger now-ms))
        sample (learning-sample (concat prior reviews) weights)
        new-sample? (> (:board-count sample) (:board-count (learning-sample prior weights)))
        adapt (cond
                (< (:board-count sample) 2)
                {:weights weights :basis "held — need two nonoverlapping, fully priced 24h boards under these weights"}
                (not new-sample?)
                {:weights weights :basis "held — no new comparable outcome"}
                :else (adapt-weights weights sample))]
    {:reviews reviews :weights (:weights adapt)
     :audit (conj (if (seq reviews)
                    (mapv review-line reviews)
                    ["24h Autopsy: no new board has reached its exit time yet."])
                  (str "Next board's weights: " (:basis adapt) "."))}))

;; -------------------------------------------------------------------- ledger

(defn read-ledger
  "Append-only history of published boards. A corrupt file reads as empty — the
  board must still publish rather than dying on its own memory."
  [path]
  (if (and (fs/exists? path) (pos? (fs/size path)))
    (try
      (let [v (edn/read-string (slurp (fs/file path)))]
        (cond (vector? v) v (and (map? v) (:at v)) [v] :else []))
      (catch Exception _ []))
    []))

(defn previous
  "The last board recorded as published, including the legacy map form."
  [path]
  (peek (read-ledger path)))

(defn write-edn! [path data]
  (let [dir (fs/parent (fs/absolutize path))]
    (fs/create-dirs dir)
    (let [tmp (fs/create-temp-file {:dir dir :prefix ".equity-rotation-"})]
      (try
        (spit (str tmp) (pr-str data))
        (fs/move tmp path {:replace-existing true :atomic-move true})
        (finally (fs/delete-if-exists tmp))))))

(defn record!
  "Append a board, trimmed to the newest `cap` entries: an unbounded ledger
  eventually costs more to parse than the loop is worth."
  ([path board] (record! path board ledger-cap))
  ([path board cap]
   (let [led (conj (vec (read-ledger path)) board)
         led (if (> (count led) cap) (vec (take-last cap led)) led)]
     (write-edn! path led)
     board)))

(defn record-published!
  "Record the board, review set, weights and comparison snapshot together.
  A queued or partial send cannot advance any of them."
  [path board receipts]
  (let [ids (mapv :message-id receipts)]
    (when-not (and (seq ids) (every? pos-int? ids) (apply distinct? ids)
                   (not-any? :queued? receipts))
      (throw (ex-info "Board has no complete Telegram delivery receipt"
                      {:confirmed-message-ids (filterv pos-int? ids)})))
    (record! path (assoc board :message-ids ids))))
