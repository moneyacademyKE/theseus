(ns bb-agent.stress
  "Morning macro stress check (owner directive 2026-12-01, topic 22).

   Three tripwires, evaluated once per weekday morning after the US close:
     - ICE BofA US High Yield OAS above 4.5%   (FRED BAMLH0A0HYM2)
     - VIX close above 30                      (FRED VIXCLS; CNBC .VIX if newer)
     - S&P 500 more than 15% below the high of the published window
       (FRED SP500 from 2016; CNBC .SPX if it prints a newer close)

   VIX3M is fetched and named in the alert so a backward curve is visible,
   but is deliberately NOT a tripwire: the owner named three, not four."
  (:require [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]))

;; ---------------------------------------------------------------- thresholds

(def thresholds
  {:hy-oas-pct 4.5
   :vix-close 30.0
   :spx-drawdown-pct 15.0})

(def fred-base
  "https://fred.stlouisfed.org/graph/fredgraph.csv?id=")

;; FRED's graph endpoint silently caps SP500 at ~10 years unless asked.
(def fred-ids
  {:hy "BAMLH0A0HYM2"
   :vix "VIXCLS"
   :spx "SP500&cosd=1900-01-01"})

(def cnbc-url
  "https://quote.cnbc.com/quote-html-webservice/restQuote/symbolType/symbol")

(def ua
  "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36")

;; Named in the test so a future edit cannot quietly put Yahoo back under
;; the fetch that already failed once in production.
(def source-plan
  "hy=FRED:BAMLH0A0HYM2 vix=FRED:VIXCLS|CNBC:.VIX vix3m=CNBC:.VIX3M spx=FRED:SP500|CNBC:.SPX")

;; ------------------------------------------------------------------- parsing

(defn- parse-num [s]
  (when (string? s) (parse-double (str/trim s))))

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

;; ---------------------------------------------------------------- assessment

(defn spx-drawdown
  "High close inside the supplied series vs the latest close, in percent.
   The series is whatever the public source actually publishes — FRED's SP500
   CSV starts 2016-12-05, not 1927 — so this is a window high, not a claim of
   the all-time record."
  ([closes]
   (when (empty? closes) (throw (ex-info "no S&P closes" {})))
   (let [norm (mapv (fn [r] {:date (:date r) :close (double (or (:close r) (:value r)))}) closes)
         high (apply max-key :close norm)
         last-bar (last norm)
         pct (-> (- (:close high) (:close last-bar))
                 (/ (:close high))
                 (* 100.0))]
     {:high-date (:date high) :high (:close high)
      :last-date (:date last-bar) :date (:date last-bar) :last (:close last-bar)
      :pct-below (-> pct (* 100) Math/round (/ 100.0))}))
  ([rows live-quote]
   (let [base (mapv (fn [r] {:date (:date r) :close (double (or (:close r) (:value r)))}) rows)
         last-date (:date (last base))
         series (if (and live-quote (:date live-quote) (or (:last live-quote) (:close live-quote))
                         (or (nil? last-date) (pos? (compare (:date live-quote) last-date))))
                  (conj base {:date (:date live-quote)
                              :close (double (or (:last live-quote) (:close live-quote)))})
                  base)]
     (spx-drawdown series))))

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
               :vix "VIX (FRED VIXCLS / CNBC .VIX)"
               :vix3m "VIX3M (CNBC .VIX3M)"
               :spx "S&P 500 (FRED SP500 / CNBC .SPX)"}]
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

(defn parse-cnbc-number
  "CNBC prints US quotes with thousands separators. A bare Double parse of
   \"7,405.98\" is nil, which would drop a live S&P print on the floor."
  [s]
  (when s (parse-num (str/replace (str s) "," ""))))

(defn cnbc-quotes
  "CNBC quote JSON -> {symbol {:date :close :last :previous-close}}.
   last_time is either a bare session date or an ISO timestamp with offset;
   the session date is the leading YYYY-MM-DD either way."
  [body]
  (let [parsed (if (map? body) body (json/parse-string body true))
        quotes (-> parsed :FormattedQuoteResult :FormattedQuote)]
    (when-not (seq quotes)
      (throw (ex-info "cnbc returned no quotes" {:body (subs (str body) 0 (min 180 (count (str body))))})))
    (into {}
          (keep (fn [q]
                  (let [close (parse-cnbc-number (:last q))
                        prev (parse-cnbc-number (:previous_day_closing q))
                        date (second (re-find #"^(\d{4}-\d{2}-\d{2})" (str (:last_time q))))]
                    (when (and close date)
                      [(:symbol q) (cond-> {:date date :close close :last close}
                                     prev (assoc :previous-close prev))]))))
          quotes)))

(defn cnbc-quote
  "Convenience single-quote parser returning the first parsed quote map."
  [body]
  (val (first (cnbc-quotes body))))

(defn- cnbc!
  [symbols]
  (-> (curl (str cnbc-url "?symbols=" symbols
                 "&requestMethod=itv&noform=1&partnerId=2&fund=1&exthrs=1&output=json")
            ua)
      cnbc-quotes))

(defn- fred-series!
  "Every real observation, oldest first. HTML means FRED blocked the series
   (VIX3MCLS does this) and must not be parsed as an empty calm."
  [id]
  (let [body (curl (str fred-base id))
        rows (fred-rows body)]
    (when (str/includes? body "<html")
      (throw (ex-info "fred returned html, not csv" {:id id})))
    (when (empty? rows) (throw (ex-info "fred returned no rows" {:id id})))
    rows))

(defn- fred-last! [id]
  (last (fred-series! id)))

(defn snapshot!
  "Fetch the three wires plus VIX3M context. Returns [snapshot missing-keys];
   a single dead series is reported, not swallowed.

   FRED is the settled close (one business day behind, no key). CNBC's last
   print is used only when it is a newer session than FRED, so a holiday or a
   live session cannot invent a close FRED has not published. The S&P high is
   the max of FRED's published window (2016-12-05 onward on the public CSV)
   and that newer CNBC close."
  []
  (let [attempt (fn [k f]
                  (try [k (f)] (catch Exception _ [k nil])))
        hy (second (attempt :hy #(fred-last! (:hy fred-ids))))
        vix-fred (second (attempt :vix-fred #(fred-last! (:vix fred-ids))))
        spx-rows (second (attempt :spx-fred #(fred-series! (:spx fred-ids))))
        spx-fred (last spx-rows)
        quotes (second (attempt :quotes #(cnbc! ".VIX|.VIX3M|.SPX")))
        newer (fn [fred-row quote]
                (when (and quote fred-row
                           (pos? (compare (:date quote) (:date fred-row))))
                  quote))
        vix (or (newer vix-fred (get quotes ".VIX"))
                (when vix-fred {:date (:date vix-fred) :close (:value vix-fred)}))
        vix3m (get quotes ".VIX3M")
        spx-close (or (newer spx-fred (get quotes ".SPX"))
                      (when spx-fred {:date (:date spx-fred) :close (:value spx-fred)}))
        spx (when (and (seq spx-rows) spx-close)
              (spx-drawdown
               (conj (mapv (fn [{:keys [date value]}] {:date date :close value})
                           spx-rows)
                     spx-close)))
        snap {:hy hy :vix vix :vix3m vix3m :spx spx}
        missing (->> [:hy :vix :vix3m :spx] (remove #(get snap %)) vec)]
    [snap missing]))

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
