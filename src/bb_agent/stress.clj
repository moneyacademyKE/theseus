(ns bb-agent.stress
  "Morning macro stress check (owner directive 2026-12-01, topic 22).

   Three tripwires, evaluated once per weekday morning after the US close:
     - ICE BofA US High Yield OAS above 4.5%   (FRED BAMLH0A0HYM2)
     - VIX close above 30                      (CBOE ^VIX via Yahoo)
     - S&P 500 more than 15% below its record daily close (^GSPC, full history)

   Silence is the normal outcome: this ns prints a one-line status to stdout
   and enqueues a Telegram alert ONLY when a tripwire fires. A fetch failure is
   not silence — it exits non-zero so the schedule lane posts one line naming
   the broken series.

   VIX3M is fetched and reported as context (backward curve vs one-day spike)
   but is deliberately NOT a tripwire: the owner named three, not four."
  (:require [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str])
  (:import [java.time Instant LocalDate ZoneId ZonedDateTime]))

;; ---------------------------------------------------------------- thresholds

(def thresholds
  {:hy-oas-pct 4.5
   :vix-close 30.0
   :spx-drawdown-pct 15.0})

(def fred-url
  "https://fred.stlouisfed.org/graph/fredgraph.csv?id=BAMLH0A0HYM2")

(defn yahoo-url [symbol]
  (str "https://query1.finance.yahoo.com/v8/finance/chart/"
       symbol "?range=max&interval=1d"))

(def ua "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7)")

;; ------------------------------------------------------------------- parsing

(defn- parse-num [s]
  (try (parse-double s) (catch Exception _ nil)))

(defn fred-rows
  "FRED CSV -> [{:date \"yyyy-mm-dd\" :value n}]. '.' is a gap, never a zero."
  [csv]
  (->> (str/split-lines csv)
       (map str/trim)
       (remove str/blank?)
       (remove #(str/starts-with? % "observation_date"))
       (keep (fn [line]
               (let [[d v] (str/split line #",")]
                 (when-let [n (and v (not= "." v) (parse-num v))]
                   {:date (str/replace d "\uFEFF" "") :value n}))))
       vec))

(defn yahoo-closes
  "Yahoo chart JSON -> [{:date :close}], dropping sessions with a null close.
   `date` is the session date in the chart's own exchange zone. A UTC label is
   wrong here: a 15:00 America/Chicago bar is already the next day in UTC, and
   the morning check would then report a session that has not closed."
  [body]
  (let [parsed (if (map? body) body (json/parse-string body true))
        result (-> parsed :chart :result first)]
    (when-not result
      (throw (ex-info "yahoo returned no result" {:body (subs (str body) 0 (min 200 (count (str body))))})))
    (let [zone (ZoneId/of (or (-> result :meta :exchangeTimezoneName) "America/New_York"))
          stamps (:timestamp result)
          closes (-> result :indicators :quote first :close)]
      (->> (map-indexed (fn [i c]
                          (when c
                            {:date (str (.toLocalDate
                                         (ZonedDateTime/ofInstant
                                          (Instant/ofEpochSecond (long (nth stamps i))) zone)))
                             :close (double c)}))
                        closes)
           (remove nil?)
           vec))))

(defn closes-by-day [rows]
  (mapv (fn [{:keys [date close]}] {:date (subs date 0 10) :close close}) rows))

(defn completed-close
  "The latest close whose session is actually over. Yahoo's last daily bar is
   the session still forming until the cash close, and a forming bar is not a
   close — reading it as one reports an intraday print as if it were settled.
   `today` is the exchange-local date the bars are stamped in."
  [rows today session-complete?]
  (->> rows
       (remove (fn [{:keys [date]}]
                 (and (not session-complete?)
                      (not (.isBefore (LocalDate/parse date) today)))))
       last))

;; ---------------------------------------------------------------- assessment

(defn spx-drawdown
  "Record close over the whole series vs the latest close, in percent."
  [closes]
  (when (empty? closes) (throw (ex-info "no S&P closes" {})))
  (let [high (apply max-key :close closes)
        last-bar (last closes)
        pct (-> (- (:close high) (:close last-bar))
                (/ (:close high))
                (* 100.0))]
    {:high-date (:date high) :high (:close high)
     :last-date (:date last-bar) :last (:close last-bar)
     :pct-below (-> pct (* 100) Math/round (/ 100.0))}))

(defn tripped
  "Which wires fired. Data in, data out — no printing, no I/O."
  [{:keys [hy vix spx]}]
  (let [{:keys [hy-oas-pct vix-close spx-drawdown-pct]} thresholds
        hy? (boolean (and hy (> (:value hy) hy-oas-pct)))
        vix? (boolean (and vix (> (:close vix) vix-close)))
        spx? (boolean (and spx (> (:pct-below spx) spx-drawdown-pct)))]
    {:hy? hy? :vix? vix? :spx? spx? :any? (or hy? vix? spx?)}))

(defn- fmt [n] (format "%.2f" (double n)))

(defn- mark [fired?] (if fired? "TRIPPED" "ok"))

(defn alert-text
  "Nil when nothing fired. Otherwise the full three-line picture, so a single
   tripwire is never read out of context."
  [{:keys [hy vix vix3m spx] :as snapshot}]
  (let [{:keys [hy? vix? spx? any?]} (tripped snapshot)]
    (when any?
      (str/join
       "\n"
       (cond-> ["⚠️ Macro stress check — tripwire fired"]
         hy? (conj (format "High-yield OAS %s%% (%s, FRED BAMLH0A0HYM2) — above 4.5%%"
                           (fmt (:value hy)) (:date hy)))
         vix? (conj (format "VIX close %s (%s) — above 30%s"
                            (fmt (:close vix)) (:date vix)
                            (when vix3m
                              (format "; VIX3M %s, %s"
                                      (fmt (:close vix3m))
                                      (if (>= (:close vix3m) (:close vix))
                                        "contango — not a one-day spike"
                                        "BACKWARDATED — stress is not fading")))))
         spx? (conj (format "S&P 500 %s (%s) — %.2f%% below its %s record close of %s"
                            (fmt (:last spx)) (:last-date spx) (:pct-below spx)
                            (:high-date spx) (fmt (:high spx))))
         true (conj (str/join " · "
                              [(format "HY OAS %s%% [%s]" (fmt (:value hy)) (mark hy?))
                               (format "VIX %s [%s]" (fmt (:close vix)) (mark vix?))
                               (when vix3m (format "VIX3M %s" (fmt (:close vix3m))))
                               (format "SPX -%.2f%% from high [%s]"
                                       (:pct-below spx) (mark spx?))])))))))

(defn failure-text
  "One line naming what could not be fetched."
  [missing]
  (let [label {:hy "US high-yield OAS (FRED BAMLH0A0HYM2)"
               :vix "VIX (Yahoo ^VIX)"
               :vix3m "VIX3M (Yahoo ^VIX3M)"
               :spx "S&P 500 (Yahoo ^GSPC)"}]
    (str "Macro stress check: could not fetch "
         (str/join ", " (map #(get label % (name %)) missing))
         " — no verdict this morning.")))

(defn status-line
  "The quiet-day receipt: what was read, and that nothing fired. VIX3M is
   context, so a morning where only it is missing still has a receipt."
  [{:keys [hy vix vix3m spx]}]
  (format "all clear — HY OAS %s%% (%s), VIX %s / %s (%s), SPX %s %.2f%% below %s high"
          (fmt (:value hy)) (:date hy)
          (fmt (:close vix))
          (if vix3m (str "VIX3M " (fmt (:close vix3m))) "VIX3M unavailable")
          (:date vix)
          (fmt (:last spx)) (:pct-below spx) (:high-date spx)))

;; ------------------------------------------------------------------------ io

(defn- curl
  ([url] (curl url nil))
  ([url user-agent]
   (let [args (cond-> ["curl" "-sS" "--max-time" "45"]
                user-agent (conj "-H" (str "User-Agent: " user-agent))
                true (conj url))
         {:keys [exit out err]} (apply p/shell {:out :string :err :string :continue true} args)]
     (when-not (zero? exit)
       (throw (ex-info (str "curl failed for " url ": " (str/trim (str err))) {:url url})))
     out)))

(defn- quote-meta!
  "The live regular-market quote. The chart endpoint's daily bars stop at 1984
   for ^GSPC and its meta reports a 52-week high below the actual record, so
   neither can answer 'distance from the record close'."
  [symbol]
  (let [body (curl (str "https://query1.finance.yahoo.com/v7/finance/quote?symbols=" symbol) ua)
        q (-> (json/parse-string body true) :quoteResponse :result first)]
    (when-not q (throw (ex-info "yahoo returned no quote" {:symbol symbol})))
    q))

(defn- session-complete?
  "The settled close exists only after the cash session leaves REGULAR. PRE is
   the next morning; POST and CLOSED are the settled print. REGULAR during the
   session is not, unless the last regular print is an earlier date."
  [quote today]
  (let [state (some-> (:marketState quote) str/upper-case)
        regular-date (some-> (:regularMarketTime quote)
                             (Instant/ofEpochSecond)
                             (.atZone (ZoneId/of (or (:exchangeTimezoneName quote) "America/New_York")))
                             (.toLocalDate))]
    (boolean (or (contains? #{"POST" "POSTPOST" "CLOSED"} state)
                 (and regular-date (.isBefore regular-date today))))))

(defn- quote-close [quote today session-complete?]
  (when session-complete?
    {:date (str today)
     :close (double (:regularMarketPrice quote))}))

(defn snapshot!
  "Fetch all four series. Returns [snapshot missing-keys]; never throws for a
   single dead series — a partial read is reported, not silently swallowed.

   The volatility close is the settled one: today's session is excluded until
   the cash market leaves REGULAR. The S&P record is the full daily history
   back to 1970, and the latest close comes from the quote endpoint because the
   chart endpoint's last bar is the session still forming."
  []
  (let [attempt (fn [k f]
                  (try [k (f)] (catch Exception _ [k nil])))
        vix-quote (attempt :vix-quote #(quote-meta! "%5EVIX"))
        spx-quote (attempt :spx-quote #(quote-meta! "%5EGSPC"))
        today (some-> (or (second spx-quote) (second vix-quote))
                      :exchangeTimezoneName
                      (ZoneId/of)
                      (LocalDate/now)
                      (str)
                      (LocalDate/parse))
        settled (fn [rows quote]
                  (when (and rows quote today)
                    (completed-close rows today (session-complete? quote today))))
        spx-history (attempt :spx-history
                             #(-> (curl (str (yahoo-url "%5EGSPC") "&period1=0") ua)
                                  yahoo-closes closes-by-day))
        results (into {}
                      [vix-quote spx-quote
                       (attempt :hy #(-> (curl fred-url) fred-rows last))
                       (attempt :vix #(settled (-> (curl (yahoo-url "%5EVIX") ua) yahoo-closes closes-by-day)
                                               (second vix-quote)))
                       (attempt :vix3m #(settled (-> (curl (yahoo-url "%5EVIX3M") ua) yahoo-closes closes-by-day)
                                                 (second vix-quote)))
                       (attempt :spx (fn []
                                       (let [history (second spx-history)
                                             quote (second spx-quote)
                                             done? (and quote today (session-complete? quote today))
                                             last-close (or (when done?
                                                              (quote-close quote today done?))
                                                            (when (and history today)
                                                              (completed-close history today done?)))]
                                         (when last-close
                                           (spx-drawdown
                                            (conj (vec (remove #(= (:date %) (:date last-close)) history))
                                                  last-close))))))])
        missing (->> [:hy :vix :vix3m :spx] (remove #(get results %)) vec)]
    [(into {} (map (fn [[k v]] [k (when (map? v) v)])) results)
     missing]))

(defn report
  "Pure decision: what to print and which exit code to use.

   Silence is the product. An all-clear prints NOTHING, so the schedule
   lane's blank-output rule suppresses delivery and the topic stays quiet.
   A tripped line prints the alert. A dead series prints its own line and
   exits non-zero, because a failed fetch is not a calm market."
  [snap missing dry-run?]
  (let [dead (vec (remove #{:vix3m} missing))]
    (cond
      (seq dead) {:exit 1 :out (failure-text dead)}
      (:any? (tripped snap)) {:exit 0 :out (alert-text snap)}
      dry-run? {:exit 0 :out (status-line snap)}
      :else {:exit 0 :out ""})))

(defn -main [& args]
  (let [dry-run? (some #{"--dry-run" "--check"} args)
        [snap missing] (snapshot!)
        {:keys [exit out]} (report snap missing dry-run?)]
    (when-not (str/blank? out) (println out))
    (System/exit exit)))
