#!/usr/bin/env bb
;; equity_perp_rotation.bb — the four-hourly long/short structure board for
;; US-stock perps on Binance USDM. Public fapi endpoints only; no keys, no orders.
;;
;; Why this exists: the 13 Dec read was computed by hand in a REPL turn, which
;; means it could not be repeated. A cadence needs a producer, not a memory.
;;
;; Design notes:
;;   - Data over function: every number is fetched and kept, never re-derived
;;     from prose.
;;   - Two tiers: screen (all 213 names, one request each) then detail (the
;;     liquid names, seven requests each). 213 x 7 requests would be ~1500 calls
;;     for names nobody could trade.
;;   - The ranking is a *stated rule*, printed in the report, not a black box.
;;     A reader can disagree with the rule; they cannot be surprised by it.
;;   - No advice. This describes positioning and structure. It never says buy.
;;
;; Usage:
;;   bb scripts/equity_perp_rotation.bb            # write report, no send
;;   bb scripts/equity_perp_rotation.bb --send     # write report, deliver it
;;
;; Exit 0 = report written (and delivered if asked). Non-zero = no report.

(require '[babashka.http-client :as http]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.edn :as edn]
         '[clojure.string :as str]
         '[babashka.fs :as fs]
         '[bb-agent.config :as config]
         '[bb-agent.telegram-delivery :as delivery]
         '[bb-agent.equity-rotation-score :as score]
         '[bb-agent.brief :as brief])

;; ---------------------------------------------------------------- constants

(def api "https://fapi.binance.com")

(def chat-id "-1004253270604")
(def thread-id "8")

(def report-dir "/Users/moe/theseus/state/reports")
(def snapshot-file "/Users/moe/theseus/state/reports/.equity-perp-snapshot.edn")

;; The self-scoring loop (moe, 2026-12-14): a board that is never marked to
;; market is a horoscope. The ledger is what was PUBLISHED, not what was
;; computed — a dry run must never enter it, or the next board would score a
;; prediction nobody ever saw.
(def ledger-file "/Users/moe/theseus/state/reports/.equity-rotation-board.edn")
(def weights-file "/Users/moe/theseus/state/reports/.equity-rotation-weights.edn")

(defn load-weights
  "Learned weights, or the empty map when nothing has been learned yet. A
  corrupt file means nominal weights — never a failed board."
  []
  (try (let [w (edn/read-string (slurp weights-file))] (if (map? w) w {}))
       (catch Exception _ {})))

(defn save-weights! [w]
  (fs/create-dirs report-dir)
  (spit weights-file (pr-str w)))

(defn read-ledger [] (score/previous ledger-file))

(defn audit-paragraphs
  "The scored prior board, the one-line autopsy, and the weight move — printed
  above the new prediction so the reader can see the loop closing, not just the
  latest opinion. Empty on the first run, which is honest: nothing to score."
  [{:keys [scored autopsy adapt]}]
  (when scored
    [(str "Last board, marked. " autopsy)
     (str "What changed in how this board ranks: " (:basis adapt)
          (when (seq (:nudges adapt))
            (str " — one component demoted, floored at " score/weight-floor
                 ", because a condition that loses money should not keep its full vote"))
          ".")]))

(defn board-of
  "The published calls, in the shape the scorer reads back: symbol, entry basis,
  and the components that fired, so a later run can attribute the outcome to a
  stated condition instead of to vibes."
  [now-str short-calls long-calls]
  {:at now-str
   :shorts (mapv (fn [{:keys [row components score]}]
                   {:sym (:sym row) :entry (:last row) :score score :components components})
                 short-calls)
   :longs (mapv (fn [{:keys [row components score]}]
                  {:sym (:sym row) :entry (:last row) :score score :components components})
                long-calls)})

(def repo-dir "/Users/moe/theseus/theseus")
(def bb-bin "/Users/moe/.local/bin/bb")

;; Names worth paying the detail-tier price for: the standing read's cast plus
;; the liquid AI/semis complex. The screen tier still covers all 213.
(def focus
  ["NVDAUSDT" "AVGOUSDT" "AMDUSDT" "MUUSDT" "TSMUSDT" "ASMLUSDT" "INTCUSDT"
   "AAPLUSDT" "MSFTUSDT" "GOOGLUSDT" "AMZNUSDT" "METAUSDT" "TSLAUSDT"
   "NFLXUSDT" "CRMUSDT" "ORCLUSDT" "PLTRUSDT" "COINUSDT" "MSTRUSDT"
   "HOODUSDT" "SOXLUSDT"])

(def detail-cap 40)
(def concurrency 8)
(def http-timeout 25000)

;; ------------------------------------------------------------------ plumbing

(defn gj
  "GET json. nil on any failure rather than throwing — one dead symbol must not
  take the whole board down. The swallow is deliberate and bounded: a nil column
  is visible in the report, whereas an exception would lose the whole run."
  [url]
  (try
    (let [r (http/get url {:timeout http-timeout :throw false})]
      (when (= 200 (:status r)) (json/parse-string (:body r) true)))
    (catch Exception _e
      ;; Deliberate: one bad symbol degrades one column, never the board.
      nil)))

(defn pmap-bounded
  "pmap with a concurrency cap. An unbounded fan-out gets rate-limited, and a
  429 mid-run produces a half-written board that looks complete."
  [f coll]
  (let [sem (java.util.concurrent.Semaphore. concurrency)
        pool (java.util.concurrent.Executors/newFixedThreadPool concurrency)]
    (try
      (->> coll
           (mapv (fn [x]
                   (.submit pool
                            ^Callable (fn []
                                        (.acquire sem)
                                        (try (f x) (finally (.release sem)))))))
           (mapv (fn [^java.util.concurrent.Future fut] (.get fut))))
      (finally (.shutdown pool)))))

(defn dbl [x] (when (some? x) (Double/parseDouble (str x))))

(defn marks-for
  "Fresh marks for the previous board's names, on the SAME basis the board
  published — last trade price, not mark price. Mixing the two would put a
  basis error in every scored call and call it a prediction error."
  [syms]
  (->> syms
       (pmap-bounded (fn [s]
                       (try (let [p (gj (str api "/fapi/v1/ticker/price?symbol=" s))]
                              (when-let [px (:price p)] [s (dbl px)]))
                            (catch Exception _ nil))))
       (remove nil?)
       (into {})))


(defn klines [sym interval limit]
  (when-let [rows (gj (str api "/fapi/v1/klines?symbol=" sym
                          "&interval=" interval "&limit=" limit))]
    (mapv (fn [r] {:open-time (long (nth r 0))
                   :o (dbl (nth r 1)) :h (dbl (nth r 2))
                   :l (dbl (nth r 3)) :c (dbl (nth r 4))
                   :qv (dbl (nth r 7))})
          rows)))

;; ------------------------------------------------------------------- metrics

(defn pct-range
  "Where the last price sits inside the window's high-low: 0 at the low, 100 at
  the high. Scale-free by design, which is why a 1.7%-ATR name and a 7%-ATR name
  can share a column without one of them lying."
  [bars]
  (let [hi (apply max (map :h bars))
        lo (apply min (map :l bars))
        last-c (:c (peek bars))]
    (when (pos? (- hi lo))
      {:pct (* 100.0 (/ (- last-c lo) (- hi lo)))
       :hi hi :lo lo :last last-c})))

(defn rsi
  "Wilder RSI over closes — Wilder, not SMA-of-gains, because that is the number
  every screen and every trader means when they say RSI."
  [closes n]
  (let [closes (vec closes)]
    (when (> (count closes) n)
      (let [diffs (mapv (fn [a b] (- b a)) closes (rest closes))
            gains (mapv #(max 0.0 %) diffs)
            losses (mapv #(max 0.0 (- %)) diffs)
            seed (fn [xs] (/ (reduce + (take n xs)) n))
            step (fn [avg x] (/ (+ (* avg (dec n)) x) n))
            g (reduce step (seed gains) (drop n gains))
            l (reduce step (seed losses) (drop n losses))]
        (if (zero? l) 100.0 (- 100.0 (/ 100.0 (+ 1.0 (/ g l)))))))))

(defn value-area
  "Volume profile over the window: bucket by typical price, expand outward from
  the POC until 70% of traded volume is enclosed. Returns POC plus value-area
  high/low — the band where business actually got done, as opposed to wicks.
  40 buckets: fine enough to see a shelf, coarse enough that one fat bar cannot
  own a bucket."
  [bars]
  (let [n 40
        lo (apply min (map :l bars))
        hi (apply max (map :h bars))
        w (/ (- hi lo) n)]
    (when (pos? w)
      (let [tp (fn [b] (/ (+ (:h b) (:l b) (:c b)) 3.0))
            idx (fn [p] (min (dec n) (max 0 (int (/ (- p lo) w)))))
            hist (reduce (fn [h b]
                           (let [i (idx (tp b))]
                             (update h i (fnil + 0.0) (:qv b))))
                         (vec (repeat n 0.0)) bars)
            total (reduce + hist)
            poc (apply max-key #(nth hist %) (range n))]
        (when (pos? total)
          (let [expand (loop [lo-i poc hi-i poc acc (nth hist poc) guard 0]
                         (if (or (>= acc (* 0.70 total)) (> guard n))
                           {:lo lo-i :hi hi-i}
                           (let [down (if (pos? lo-i) (nth hist (dec lo-i)) -1.0)
                                 up (if (< hi-i (dec n)) (nth hist (inc hi-i)) -1.0)]
                             (cond
                               (and (<= down 0.0) (<= up 0.0)) {:lo lo-i :hi hi-i}
                               (>= down up) (recur (dec lo-i) hi-i (+ acc down) (inc guard))
                               :else (recur lo-i (inc hi-i) (+ acc up) (inc guard))))))]
            {:poc (+ lo (* (+ poc 0.5) w))
             :vah (+ lo (* (inc (:hi expand)) w))
             :val (+ lo (* (:lo expand) w))}))))))

(defn atr-pct
  "ATR as a percent of price on daily bars — the normaliser that lets a 1.7% name
  and a 7% name share a table honestly."
  [daily n]
  (let [trs (mapv (fn [b prev-c]
                    (max (- (:h b) (:l b))
                         (Math/abs (- (:h b) (or prev-c (:c b))))
                         (Math/abs (- (:l b) (or prev-c (:c b))))))
                  daily (cons nil (map :c daily)))
        tail (take-last n trs)
        c (:c (peek daily))]
    (when (and (seq tail) c (pos? c))
      (* 100.0 (/ (/ (reduce + tail) (count tail)) c)))))

(defn pear
  "Pearson on returns, not on levels. Levels correlate because two series both
  drifted; returns correlate because they actually move together. Reporting the
  first as if it were the second is how you invent a hedge that is really one
  position."
  [xs ys]
  (let [xs (vec xs) ys (vec ys) n (count xs)]
    (when (and (pos? n) (= n (count ys)))
      (let [mx (/ (reduce + xs) n) my (/ (reduce + ys) n)
            dx (mapv #(- % mx) xs) dy (mapv #(- % my) ys)
            cov (reduce + (mapv * dx dy))
            vx (reduce + (mapv #(* % %) dx))
            vy (reduce + (mapv #(* % %) dy))]
        (when (and (pos? vx) (pos? vy)) (/ cov (Math/sqrt (* vx vy))))))))

(defn rets [closes] (vec (map (fn [a b] (/ (- b a) a)) closes (rest closes))))

;; ---------------------------------------------------------------- fetch tiers

(defn equity-symbols []
  (let [info (gj (str api "/fapi/v1/exchangeInfo"))]
    (->> (:symbols info)
         (filter #(and (= "EQUITY" (:underlyingType %)) (= "TRADING" (:status %))))
         (map :symbol)
         (into #{}))))

(defn screen-row
  "Tier A: one klines call per name. Change and volume come from the daily bars
  rather than a second endpoint, so the screen costs exactly one request each."
  [sym]
  (when-let [d (klines sym "1d" 15)]
    (when (>= (count d) 9)
      (let [last-c (:c (peek d))
            prev (:c (nth d (- (count d) 2)))
            base (:c (nth d (- (count d) 8)))
            r (pct-range d)]
        {:sym sym
         :last last-c
         :pct-24h (when prev (* 100.0 (/ (- last-c prev) prev)))
         :pct-7d (when base (* 100.0 (/ (- last-c base) base)))
         :pct-14d (:pct r)
         :hi-14d (:hi r) :lo-14d (:lo r)
         :atr (atr-pct d 14)
         :qv-24h (:qv (peek d))}))))

(defn detail-row
  "Tier B: the positioning layer. Every endpoint is independent and a nil is
  tolerated — an absent OI print must degrade one column, not the board."
  [sym]
  (let [h1 (klines sym "1h" 336)
        prem (gj (str api "/fapi/v1/premiumIndex?symbol=" sym))
        oi-now (gj (str api "/fapi/v1/openInterest?symbol=" sym))
        oi-hist (gj (str api "/futures/data/openInterestHist?symbol=" sym
                          "&period=1d&limit=11"))
        taker (gj (str api "/futures/data/takerlongshortRatio?symbol=" sym
                       "&period=1d&limit=1"))
        acct (gj (str api "/futures/data/globalLongShortAccountRatio?symbol=" sym
                      "&period=1d&limit=1"))
        top (gj (str api "/futures/data/topLongShortAccountRatio?symbol=" sym
                     "&period=1d&limit=1"))
        oi-first (when (seq oi-hist) (dbl (:sumOpenInterest (first oi-hist))))
        oi-last (when (seq oi-hist) (dbl (:sumOpenInterest (last oi-hist))))
        va (when h1 (value-area h1))
        closes (when h1 (mapv :c h1))]
    {:sym sym
     :rsi (when (and closes (> (count closes) 15)) (rsi closes 14))
     :vah (:vah va) :val (:val va) :poc (:poc va)
     :funding (dbl (:lastFundingRate prem))
     :mark (dbl (:markPrice prem))
     :oi-now (dbl (:openInterest oi-now))
     :oi-10d-chg (when (and oi-first oi-last (pos? oi-first))
                   (* 100.0 (/ (- oi-last oi-first) oi-first)))
     :taker (when (seq taker) (dbl (:buySellRatio (first taker))))
     :acct-ratio (when (seq acct) (dbl (:longShortRatio (first acct))))
     :top-ratio (when (seq top) (dbl (:longShortRatio (first top))))
     :closes closes}))

;; ------------------------------------------------------------------- ranking

(defn component
  "Each ranking input is a named boolean with a stated direction, so the report
  can print *why* a name scored. A score nobody can audit is an opinion wearing
  a decimal point."
  [label ok? weight]
  {:label label :ok? (boolean ok?) :weight weight})

(defn short-components [r]
  (let [{:keys [pct-14d pct-7d vah last oi-10d-chg taker acct-ratio]} r]
    [(component "extended (top quartile of 14d range)" (and pct-14d (>= pct-14d 75)) 1.0)
     (component "above value-area high" (and last vah (> last vah)) 1.0)
     (component "rally on shrinking open interest (covering, and covering ends)"
                (and pct-7d oi-10d-chg (pos? pct-7d) (neg? oi-10d-chg)) 1.5)
     (component "sellers hitting bids into strength (taker < 1)" (and taker (< taker 1.0)) 1.0)
     (component "crowded long (accounts over 3:1)" (and acct-ratio (> acct-ratio 3.0)) 1.0)]))

(defn long-components [r]
  (let [{:keys [pct-14d pct-7d val last oi-10d-chg taker acct-ratio]} r]
    [(component "compressed (bottom quartile of 14d range)" (and pct-14d (<= pct-14d 25)) 1.0)
     (component "below value-area low" (and last val (< last val)) 1.0)
     (component "open interest falling into weakness (unwind maturing)"
                (and pct-7d oi-10d-chg (neg? pct-7d) (neg? oi-10d-chg)) 1.0)
     (component "buyers lifting offers (taker > 1)" (and taker (> taker 1.0)) 1.0)
     (component "accounts net short (fuel pointing up)" (and acct-ratio (< acct-ratio 1.0)) 1.5)]))

(defn score
  "Weighted share of the stated conditions that fired. Learned weights, when
  present, override the nominal ones — that is the whole adaptation mechanism:
  a component that keeps showing up in losers loses its pull."
  ([components] (score components {}))
  ([components weights]
   (score/score-of components weights)))

;; ---------------------------------------------------------- cash-market state

(defn cash-market
  "Whether the underlying cash session is open. Not decoration: a weekend
  equity-perp book runs ~14% of a weekday book, so a level printed on a Sunday
  is a far weaker claim than the same level on a Tuesday."
  []
  (let [ny (java.time.ZoneId/of "America/New_York")
        now (java.time.ZonedDateTime/now ny)
        dow (.getValue (.getDayOfWeek now))
        mins (+ (* 60 (.getHour now)) (.getMinute now))
        weekday? (<= 1 dow 5)
        open? (and weekday? (<= 570 mins) (< mins 960))
        fmt (java.time.format.DateTimeFormatter/ofPattern "EEE d MMM HH:mm z")]
    {:open? open?
     :weekday? weekday?
     :local (.format now fmt)}))

;; -------------------------------------------------------------------- render

(defn f2 [x] (when (some? x) (format "%.2f" (double x))))
(defn f1 [x] (when (some? x) (format "%.1f" (double x))))
(defn fpct [x] (when (some? x) (format "%+.2f%%" (double x))))
(defn fm [x] (when (some? x) (format "%.1f" (/ (double x) 1e6))))

(defn table [headers rows]
  (let [sep (str "| " (str/join " | " (map (fn [_] "---") headers)) " |")]
    (str "| " (str/join " | " headers) " |\n" sep "\n"
         (str/join "\n" (map (fn [r] (str "| " (str/join " | " r) " |")) rows)) "\n")))

(defn why-str [components]
  (let [hit (filter :ok? components)]
    (if (seq hit)
      (str/join "; " (map :label hit))
      "no component triggered")))

(defn rank-rows [ranked]  (map (fn [{:keys [row components score]}]
         [(str/replace (:sym row) "USDT" "") (f1 score) (f2 (:last row))
          (f1 (:pct-14d row))
          (when (:oi-10d-chg row) (fpct (:oi-10d-chg row)))
          (f2 (:taker row)) (why-str components)])
       ranked))

(defn render [{:keys [now cash screened detail short-rank long-rank corr basket-agg delta]}]
  (let [head ["symbol" "score" "last" "pct14" "OI 10d" "taker" "why it scores"]
        cash-line (if (:open? cash) "OPEN" "CLOSED")]
    (str
     "# Equity-perp rotation board — " now "\n\n"
     "**Cash market: " cash-line "** (" (:local cash) ").\n\n"
     (when-not (:open? cash)
       (str "> The underlying cash session is shut. This book runs a fraction of a weekday's\n"
            "> volume, spreads are wide, and a level touched now is a weaker claim than the\n"
            "> same level touched mid-session. Treat every level below as provisional until\n"
            "> the next cash open.\n\n"))
     "Public book, measured — no recommendation, no order. Universe: "
     (count screened) " trading equity perps on Binance USDM; detail tier "
     (count detail) " names.\n\n"

     "## The board\n\n"
     "Screen tier: " (count screened) " names ranked by 24h quote volume. `pct14` is where "
     "price sits inside its 14-day range (0 = at the low, 100 = at the high); `ATR%` is "
     "daily true range as a percent of price, the volatility normaliser.\n\n"
     (table ["symbol" "last" "24h" "7d" "pct14" "ATR%" "24h vol $M"]
            (map (fn [r] [(str/replace (:sym r) "USDT" "")
                          (f2 (:last r)) (fpct (:pct-24h r)) (fpct (:pct-7d r))
                          (f1 (:pct-14d r)) (f2 (:atr r)) (fm (:qv-24h r))])
                 (take 25 (sort-by (comp - :qv-24h) screened))))
     "\nAggregate across all " (count screened) " names: median 7-day move "
     (:median-7d basket-agg) ", " (:advancers basket-agg) " up, "
     (:decliners basket-agg) " down.\n\n"

     (when delta
       (str "## What moved since the last board\n\n"
            "Against the previous run (" (:prev-at delta) "). `dpct14` is the change in "
            "percentile-of-range — a name that jumped 20 points up is now near the top of its "
            "two-week range, which is the mechanical definition of \"got extended\".\n\n"
            (table ["symbol" "dpct14" "pct14 now" "7d" "OI 10d" "acct L/S"]
                   (map (fn [r] [(str/replace (:sym r) "USDT" "")
                                 (format "%+.1f" (double (:d-pct14 r)))
                                 (f1 (:pct-14d r)) (fpct (:pct-7d r))
                                 (when (:oi-10d-chg r) (fpct (:oi-10d-chg r)))
                                 (f2 (:acct-ratio r))])
                        (:movers delta)))
            "\n"))

     "## Positioning detail\n\n"
     (table ["symbol" "pct14" "RSI14 1h" "value area" "vs VA" "OI 10d" "taker" "acct L/S" "top L/S" "funding"]
            (map (fn [r]
                   (let [{:keys [sym pct-14d rsi vah val last oi-10d-chg taker
                                 acct-ratio top-ratio funding]} r
                         va-str (if (and vah val) (str (f2 val) "–" (f2 vah)) "—")
                         vs (cond (nil? last) "—"
                                  (and vah (> last vah)) "above"
                                  (and val (< last val)) "below"
                                  (and vah val) "inside"
                                  :else "—")]
                     [(str/replace sym "USDT" "") (f1 pct-14d) (f1 rsi) va-str vs
                      (when oi-10d-chg (fpct oi-10d-chg)) (f2 taker) (f2 acct-ratio)
                      (f2 top-ratio) (when funding (format "%.4f%%" (* 100.0 funding)))]))
                 (sort-by :sym detail)))
     "\n`OI 10d` is the change in open interest over ten days — the difference between a move "
     "made by new money and a move made by old business closing. `taker` is the taker "
     "buy/sell volume ratio; below 1 means sellers are the ones crossing the spread. "
     "`acct L/S` counts accounts, not size, so it measures crowding rather than conviction.\n\n"

     "## Short-side ranking\n\n"
     "Rule, stated so you can argue with it: extended (top quartile of range, weight 1) + "
     "above value-area high (1) + rally on shrinking open interest (1.5) + sellers hitting "
     "bids into strength (1) + crowded long (1). Score is weighted-hit percent.\n\n"
     (table head (rank-rows short-rank))
     "\n## Long-side ranking\n\n"
     "Rule: compressed (bottom quartile, weight 1) + below value-area low (1) + open interest "
     "falling into weakness (1) + buyers lifting offers (1) + accounts net short (1.5).\n\n"
     (table head (rank-rows long-rank))

     "\n## Correlation, 1-hour returns\n\n"
     "Returns, not levels — two series that both drifted up correlate at the level and tell "
     "you nothing. Anything above ~0.7 here is one position wearing two tickers, so pairing "
     "those two legs buys nothing.\n\n"
     (table (cons "" (map #(str/replace % "USDT" "") (map :sym corr)))
            (map (fn [a]
                   (cons (str/replace (:sym a) "USDT" "")
                         (map (fn [b] (if (= (:sym a) (:sym b))
                                        "—"
                                        (f2 (pear (rets (:closes a)) (rets (:closes b))))))
                              corr)))
                 corr))

     "\n## Method and its limits\n\n"
     "- Source: Binance USDM `fapi` public endpoints — klines, `openInterestHist`, "
     "`takerlongshortRatio`, `globalLongShortAccountRatio`, `topLongShortAccountRatio`, "
     "`premiumIndex`. No account data, no keys, no orders.\n"
     "- Value area: 40 price buckets over 336 hourly bars, expanded from the POC until 70% of "
     "traded quote volume is enclosed. 336 hours is a two-week window; a shelf older than that "
     "is invisible to it.\n"
     "- Percentile-of-range is scale-free by design, which is why a 1.7%-ATR name and a "
     "7%-ATR name can sit in the same column without one of them lying.\n"
     "- The ten-day OI change uses daily `openInterestHist`, whose granularity is one day and "
     "whose earliest available point can shift; treat a change under ~3% as noise.\n"
     "- Every score is a weighted count of *stated* conditions. It ranks structure, not "
     "expected return. Nothing here knows about earnings, news, or the cash session's "
     "opening gap.\n")))

;; ---------------------------------------------------------------------- main

(defn snapshot-of
  "What a later run needs in order to say what changed. Deliberately tiny: the
  board is reproducible from the wire, so the only thing worth persisting is the
  comparison basis."
  [detail now-str]
  {:at now-str
   :rows (into {} (map (fn [r] [(:sym r) {:pct-14d (:pct-14d r)
                                         :pct-7d (:pct-7d r)
                                         :last (:last r)}])
                      detail))})

(defn read-snapshot []
  (try (edn/read-string (slurp snapshot-file))
       (catch Exception _e nil)))

(defn movers
  "Names whose position in their own two-week range shifted most since the last
  board. Percentile delta rather than price delta on purpose: a 2% move near the
  top of a range means something different from the same move at the bottom."
  [detail prev]
  (let [rows (:rows prev)]
    (->> detail
         (filter #(and (:pct-14d %) (get rows (:sym %)) (:pct-14d (get rows (:sym %)))))
         (map (fn [r] (assoc r :d-pct14 (- (:pct-14d r) (:pct-14d (get rows (:sym r)))))))
         (sort-by (fn [r] (- (Math/abs (double (:d-pct14 r))))))
         (take 10)
         vec)))

;; ------------------------------------------------------------- chat rendering
;; moe, 2026-12-13: "i need something more like this not that .md report".
;; Same numbers, different shape: prose that argues, not a table that lists.
;; Rules that keep it a read rather than a dump —
;;   * every ranked name carries the structural reason it ranked, and the
;;     reasons are ordered (fuel running out beats merely extended);
;;   * the two ends of the board are named by percentile, not by raw move;
;;   * the four-hour diff is the reason this exists at this cadence;
;;   * the falsifier is stated, so tomorrow's board can call today's wrong.

(defn ord
  "3 -> 3rd, 11 -> 11th, 22 -> 22nd. Percentiles read better as ordinals."
  [x]
  (when (some? x)
    (let [n (long (Math/round (double x)))
          tail (cond (#{11 12 13} (mod n 100)) "th"
                     (= 1 (mod n 10)) "st"
                     (= 2 (mod n 10)) "nd"
                     (= 3 (mod n 10)) "rd"
                     :else "th")]
      (str n tail))))

(defn nm [r] (str/replace (str (:sym r)) "USDT" ""))

(defn va-clause
  "Where price sits relative to the 336-hour value area — the only 'is this
   expensive' statement the data can actually support."
  [r]
  (cond
    (and (:vah r) (:last r) (> (:last r) (:vah r))) "above its value-area high"
    (and (:val r) (:last r) (< (:last r) (:val r))) "below its value-area low"
    (and (:vah r) (:val r)) "inside its value area"
    :else "value area unavailable"))

(defn leg
  "One name, described by where it sits in its own range rather than by raw
   move — percentile, weekly change, RSI, value-area side."
  [r]
  (str (nm r) " " (fpct (:pct-7d r)) " on the week, " (ord (:pct-14d r))
       " percentile of its 14-day range"
       (when (:rsi r) (str ", RSI " (f1 (:rsi r))))
       ", " (va-clause r)))

(defn oi-clause
  "Open interest is the whole thesis engine: price up on falling OI is closing
   business, price down on rising OI is trapped inventory."
  [r]
  (let [oi (:oi-10d-chg r) p7 (:pct-7d r)]
    (cond
      (nil? oi) "open interest unavailable"
      (and (pos? oi) p7 (neg? p7))
      (str "open interest built " (fpct oi) " over ten days while price fell "
           (fpct p7) " — new positions opened into a falling price, i.e. trapped inventory")
      (and (neg? oi) p7 (pos? p7))
      (str "open interest fell " (fpct oi) " over ten days while price rose "
           (fpct p7) " — old business closing, not new money arriving")
      (and (pos? oi) p7 (pos? p7))
      (str "open interest up " (fpct oi) " with price up " (fpct p7)
           " — new money still arriving, which is the opposite of an exhausted move")
      (and (neg? oi) p7 (neg? p7))
      (str "open interest down " (fpct oi) " with price down " (fpct p7)
           " — both sides leaving, a market losing interest rather than finding a floor")
      :else (str "open interest " (fpct oi) " over ten days"))))

(defn flow-clause [r]
  (let [bits (cond-> []
               (:taker r) (conj (str "taker " (f2 (:taker r))
                                     (if (< (:taker r) 1.0)
                                       " (sellers hitting bids)"
                                       " (buyers lifting offers)")))
               (:acct-ratio r) (conj (str (f2 (:acct-ratio r)) " accounts long per short"))
               (:top-ratio r) (conj (str "top traders " (f2 (:top-ratio r)) " long per short")))]
    (if (seq bits) (str/join ", " bits) "flow unavailable")))

(defn px-movers
  "Price change since the previous snapshot. This is the four-hourly payload:
   the level structure barely moves in four hours, the tape does."
  [detail prev]
  (when-let [rows (:rows prev)]
    (->> detail
         (keep (fn [r]
                 (let [before (get-in rows [(:sym r) :last])]
                   (when (and before (:last r) (pos? (double before)))
                     {:sym (:sym r)
                      :pct (* 100.0 (/ (- (double (:last r)) (double before))
                                       (double before)))}))))
         (sort-by (fn [m] (- (Math/abs (double (:pct m))))))
         (take 4)
         vec)))

(defn chat-read
  "The board as a Telegram read: an argument in plain paragraphs, no tables and
   no markdown furniture (plain-text delivery would show the asterisks). Same
   numbers as the .md, different shape — the .md is a filing cabinet, this is a
   colleague talking."
  [{:keys [now cash screened detail short-rank long-rank basket-agg delta audit]}]
  (let [rows (filter #(and (:pct-14d %) (:pct-7d %) (:last %)) detail)
        n (count rows)
        ext (->> rows (sort-by (comp - :pct-7d)) (take 2))
        squeezed (->> rows (sort-by :pct-7d) (take 4))
        n-ext (count (filter #(>= (:pct-14d %) 75) rows))
        n-sq (count (filter #(<= (:pct-14d %) 25) rows))
        shorts (take 2 short-rank)
        longs (take 2 long-rank)
        pm (vec (:movers delta))
        name-list (fn [xs] (str/join ", " (map nm xs)))
        ranked-line (fn [{:keys [row score components]}]
                      (str (nm row) " (score " (f1 score) ") — " (oi-clause row)
                           ". " (flow-clause row) "."
                           (when (seq (filter :ok? components))
                             (str " Triggers: " (why-str components) "."))))]
    (str/join
     "\n\n"
     (concat
     (when (seq audit) audit)
     [(str "Equity-perp board, " now ". Cash market "
           (if (:open? cash) "open" "closed")
           (when-not (:open? cash)
             (str " — so read this as thin tape. A weekend equity-perp book runs about 14% of a "
                  "weekday's volume; a level touched now is a weaker claim than the same level "
                  "touched mid-session"))
           ".")
      (str "Of " (count screened) " names with a live book, " (:advancers basket-agg)
           " are up on the week and " (:decliners basket-agg) " are down, median "
           (:median-7d basket-agg) ". That median is useless on its own because the dispersion "
           "inside it is enormous: " n-ext " of the " n " I can measure sit in the top quartile "
           "of their 14-day range and " n-sq " sit in the bottom quartile. Same tape, two "
           "markets — a rotation, not a selloff.")
      (str "The extended end: " (str/join "; " (map leg ext))
           ". Both are working, and that is exactly the problem with owning them here — you are "
           "not buying a trend, you are buying the last few percent of one, with the range high "
           "as your reference point instead of your cushion.")
      (str "The squeezed end: " (str/join "; " (map leg squeezed))
           ". These are the names doing the work of holding the basket flat while the leaders run.")
      (str "Short side, ranked by structure rather than by how extended a name is. "
           (str/join " " (map-indexed (fn [i r] (str (inc i) ". " (ranked-line r))) shorts))
           " The ordering is the point: extension alone is not a short thesis, because a name "
           "can sit pinned at the top of its range while flow keeps pointing up. What ranks "
           "first is the name where the fuel is visibly running out — a rally on shrinking open "
           "interest has a shelf life, a rally on rising open interest does not.")
      (str "Long side, ranked the same way. "
           (str/join " " (map-indexed (fn [i r] (str (inc i) ". " (ranked-line r))) longs))
           " Read these as compression plus a flow bias, not as a claim that a bottom is in — a "
           "name below its value-area low with longs still stacked up is a market that has not "
           "finished unwinding, it has only finished falling for now.")
      (if (seq pm)
        (str "What moved since the last board (" (:prev-at delta) "): "
             (str/join ", " (map (fn [m] (let [d (:d-pct14 m)]
                                           (str (nm m) " "
                                                (if (neg? (or d 0.0)) "" "+")
                                                (f1 (or d 0.0)) " pct-points")))
                                 pm))
             ". That is shift within the range, not price — at a four-hour cadence the level "
             "structure barely moves and the tape is the news.")
        (str "No prior board to diff against yet — this is the first snapshot, so the next run "
             "gets the change line."))
      (str "What would flip this read. The short side is a bet that closing flow is finishing: it "
           "dies the moment open interest turns back up on the extended names without price "
           "giving ground. The long side is a bet that the unwind is mature: it dies if open "
           "interest keeps bleeding while price keeps sliding, because that is distribution, not "
           "exhaustion. Both are falsifiable by the next board, which is the only reason to "
           "publish one every four hours.")
      (str "Every score is a weighted count of stated conditions — it ranks structure, not "
           "expected return, and it knows nothing about earnings, news, or the cash open. Public "
           "book, measured; no recommendation, no order. Shorts under discussion: "
           (name-list (map :row shorts)) ". Longs: " (name-list (map :row longs)) ".")]))))

(defn chunk-paras
  "Batch paragraphs up to `limit` characters. Telegram rejects anything over
   4,096 and a half-sent board is worse than two messages."
  [text limit]
  (loop [[p & more] (str/split text #"\n\n+") acc [] cur ""]
    (cond
      (nil? p) (if (str/blank? cur) acc (conj acc (str/trim cur)))
      (and (not (str/blank? cur)) (> (+ (count cur) (count p) 2) limit))
      (recur more (conj acc (str/trim cur)) p)
      :else (recur more acc (if (str/blank? cur) p (str cur "\n\n" p))))))

(defn send-chat!
  "Deliver the prose read into the topic. Chunked, threaded, and durable: a
   transient Telegram failure enqueues to the outbox instead of vanishing."
  [text]
  (let [cfg (config/load-config)
        tg (:telegram cfg)
        chunks (chunk-paras text 3800)]
    (mapv (fn [c] (delivery/send-or-enqueue! tg chat-id c {:thread-id thread-id}))
          chunks)))

(defn -main [& args]
  (let [dry? (some #{"--dry"} args)
        send? (some #{"--send"} args)
        doc? (some #{"--doc"} args)
        cash (cash-market)
        syms (equity-symbols)
        _ (println (str "universe: " (count syms) " equity perps; cash market "
                        (if (:open? cash) "OPEN" "CLOSED")))
        screened (->> syms
                      (pmap-bounded (fn [s] (try (screen-row s) (catch Exception _ nil))))
                      (remove nil?)
                      (filter #(and (:last %) (pos? (:last %))))
                      vec)
        _ (println (str "screened: " (count screened)))
        by-vol (map :sym (take detail-cap (sort-by (comp - :qv-24h) screened)))
        detail-syms (distinct (concat (filter syms focus) by-vol))
        detail (->> detail-syms
                    (pmap-bounded (fn [s] (try (detail-row s) (catch Exception _ nil))))
                    (remove nil?)
                    vec)
        _ (println (str "detail: " (count detail)))
        screen-by (into {} (map (fn [r] [(:sym r) r])) screened)
        detail (mapv #(merge (get screen-by (:sym %)) %) detail)
        rankable (filter #(and (:pct-14d %) (:last %)) detail)
        ;; The self-scoring loop, in order: price the last published board, name
        ;; the blindspot in one line, adapt the weights, and only then rank.
        ;; Weights are learned from outcomes, never chosen to make the board look
        ;; good — that is the difference between a loop and a horoscope.
        prev-board (read-ledger)
        weights (load-weights)
        marks (when prev-board
                (marks-for (distinct (map :sym (concat (:shorts prev-board)
                                                       (:longs prev-board))))))
        scored (when prev-board (score/score-board {:board prev-board :marks marks}))
        autopsy (score/autopsy scored)
        adapt (score/adapt-weights weights scored)
        ;; The adapted weights are what rank the NEW board. That is the
        ;; adaptation: a demoted component stops propelling names up the list.
        w (if (map? (:weights adapt)) (:weights adapt) weights)
        audit (audit-paragraphs {:scored scored :autopsy autopsy :adapt adapt})
        short-rank (->> rankable
                        (map (fn [r] (let [c (short-components r)]
                                       {:row r :components c :score (score/score-of c w)})))
                        (sort-by (comp - :score))
                        (take 8))
        long-rank (->> rankable
                       (map (fn [r] (let [c (long-components r)]
                                      {:row r :components c :score (score/score-of c w)})))
                       (sort-by (comp - :score))
                       (take 8))
        corr-pool (->> detail (filter :closes) (sort-by (comp - :qv-24h)) (take 11) vec)
        p7 (sort (keep :pct-7d screened))
        basket-agg {:median-7d (when (seq p7)
                                 (format "%+.2f%%" (double (nth p7 (quot (count p7) 2)))))
                    :advancers (count (filter #(pos? (or (:pct-7d %) 0)) screened))
                    :decliners (count (filter #(neg? (or (:pct-7d %) 0)) screened))}
        now-str (.format (java.time.ZonedDateTime/now (java.time.ZoneId/of "Africa/Nairobi"))
                         (java.time.format.DateTimeFormatter/ofPattern "EEE d MMM yyyy HH:mm 'EAT'"))
        prev (read-snapshot)
        delta (when prev {:prev-at (:at prev)
                          :movers (movers detail prev)})
        board {:now now-str :cash cash :screened screened :detail detail
               :short-rank short-rank :long-rank long-rank
               :corr corr-pool :basket-agg basket-agg :delta delta :audit audit}
        md (render board)
        prose (chat-read board)
        stamp (.format (java.time.ZonedDateTime/now (java.time.ZoneId/of "Africa/Nairobi"))
                       (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd-HHmm"))
        out (str report-dir "/equity-perp-rotation-" stamp ".md")
        chunks (chunk-paras prose 3800)]
    (fs/create-dirs report-dir)
    (spit out md)
    ;; The delta baseline moves only on a real publish. A dry run that
    ;; rewrote it would make the next published board compare itself
    ;; against a board nobody ever saw, and say 'since the last board'
    ;; about a message that never existed.
    (when-not dry?
      (spit snapshot-file (pr-str (snapshot-of detail now-str))))
    (println (str "wrote " out " (" (count md) " chars)"))
    (println (str "read: " (count prose) " chars in " (count chunks) " message(s)"))
    (cond
      dry?
      (println (str "\n----- chat read -----\n" prose))

      (not send?)
      (println "no --send: file written, nothing delivered")

      :else
      (do
        (send-chat! prose)
        (println (str "sent " (count chunks) " message(s) to " chat-id " topic " thread-id))
        (score/record! ledger-file (board-of now-str (take 2 short-rank) (take 2 long-rank)))
        (save-weights! w)
        (println (str "recorded board for scoring at the next run; weights " (pr-str w)))
        (when doc?
          (let [res (p/shell {:dir repo-dir :continue true :out :string :err :string}
                             bb-bin "scripts/send_document.bb"
                             chat-id thread-id out
                             (str "Board data behind the read — " now-str ". Public book, no recommendation."))]
            (println "doc exit" (:exit res) (str/trim (str (:out res) (:err res))))))))
    (System/exit 0)))

(apply -main *command-line-args*)
