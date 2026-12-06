(ns bb-agent.retry
  "Retry/backoff executor: the caller that makes the circuit breaker
  and error classifier true. Ported shape from hermes-beam's retry
  loop around provider calls, decomplected:

    - pure function of opts + thunk, never throws
    - clock, sleep, and rand arrive as arguments, so every path is
      deterministically testable
    - the breaker is a value in (`:breaker`) and a value out (result
      `:breaker`); callers own any atom they want for shared state

  Failure policy: classify, then retry only what the classifier calls
  retryable (rate limits, infra). Auth/logic errors fail fast and do
  not count toward tripping the breaker; only retryable failures do.

  Liveness: `:emit` announces each retry before its backoff sleep. A
  retrying provider is ALIVE, and a caller that judges liveness by
  silence (goal authoring's idle clock) must not read backoff as a
  wedge — 2026-09-11 lost a 10-minute authoring run to exactly that
  misreading. The guard lives here, not at the call site: never-throws
  is this module's contract, and a broken status surface must not
  break it."
  (:require [bb-agent.circuit-breaker :as cb]
            [bb-agent.error-classifier :as ec]
            [clojure.string :as str])
  (:import [java.time ZonedDateTime]
           [java.time.format DateTimeFormatter]))

(defn defaults
  "Sane production defaults. `:max-attempts` caps TOTAL calls (3 = one
  original + two retries). Override anything per call; config.edn may
  merge over this via a `:retry` map."
  []
  {:max-attempts 3
   :base-ms 750
   :max-ms 15000
   :jitter 0.5
   :breaker nil
   :breaker-key :provider
   :emit nil
   :clock (fn [] (System/currentTimeMillis))
   :sleep (fn [ms] (Thread/sleep (long ms)))
   :rand rand})

(def ^:private max-retry-after-ms 30000)

(defn parse-retry-after-ms
  "Parse an RFC 7231 Retry-After value (numeric delta-seconds or RFC 1123
   HTTP-date string) relative to `now-ms`, clamped to [1, 30000] ms.
   Returns nil when missing, non-positive, in the past, or unparseable."
  ([val] (parse-retry-after-ms val (System/currentTimeMillis)))
  ([val now-ms]
   (when (some? val)
     (let [s (str/trim (str val))]
       (when-not (str/blank? s)
         (if-let [secs (cond
                         (number? val) (double val)
                         (re-matches #"^-?\d+(?:\.\d+)?$" s) (parse-double s)
                         :else nil)]
           (when (pos? secs)
             (long (min max-retry-after-ms (Math/round (* 1000.0 secs)))))
           (try
             (let [target-ms (.toEpochMilli (.toInstant (ZonedDateTime/parse s DateTimeFormatter/RFC_1123_DATE_TIME)))
                   delta (- target-ms (long now-ms))]
               (when (pos? delta)
                 (long (min max-retry-after-ms delta))))
             (catch Exception _e
               nil))))))))

(defn- header-retry-after [headers]
  (when (map? headers)
    (some (fn [[k v]]
            (when (= "retry-after" (str/lower-case (name k)))
              v))
          headers)))

(defn- retry-after-delay-ms [err now-ms]
  (when-let [d (ex-data err)]
    (or (when-let [ra (:retry-after-ms d)]
          (when (and (number? ra) (pos? ra))
            (long (min max-retry-after-ms (max 0 ra)))))
        (parse-retry-after-ms (or (:retry-after d)
                                  (header-retry-after (:headers d)))
                              now-ms))))

(defn backoff-ms
  "Delay to sleep after failure on `attempt` (1-based), before the next:
  base * 2^(attempt-1), clamped to :max-ms, scaled by jitter factor
  (1 + j*(2r-1)) for r in [0,1), finally clamped to [0, :max-ms]."
  [opts attempt]
  (let [{:keys [base-ms max-ms jitter rand]} (merge (defaults) opts)
        safe-base (max 0 (long (or base-ms 100)))
        safe-max (max 0 (long (or max-ms 5000)))
        exp (min 30 (max 0 (dec (long (or attempt 1)))))
        raw (min (* safe-base (long (Math/pow 2 exp))) safe-max)
        j (max 0.0 (double (or jitter 0.0)))
        r (double ((or rand clojure.core/rand)))
        factor (+ 1.0 (* j (- (* 2.0 r) 1.0)))]
    (long (max 0 (min safe-max (Math/round (* raw factor)))))))

(defn- announce-retry!
  "One `:retry/attempt` event before the backoff sleep: which attempt just
  failed, how it was classified, and what it said. Swallows emitter
  faults — see the ns docstring."
  [opts attempt result]
  (when-let [emit (:emit opts)]
    (try
      (emit {:status :retry/attempt
             :attempt attempt
             :kind (:kind result)
             :reason (ex-message (:error result))})
      (catch Exception _))))

(defn with-retries
  "Execute `(thunk)` with capped attempts and exponential backoff.
  Never throws. Returns a map with `:outcome`, `:attempts`, and the
  final `:breaker` value (nil when none was supplied):

    {:outcome :success       :value v}
    {:outcome :non-retryable :error e :kind k}
    {:outcome :exhausted     :error e :kind k}
    {:outcome :breaker-open               }

  `:attempts` counts calls actually made; breaker-open short-circuits
  before the first call, so it reports 0."
  [opts thunk]
  (let [{:keys [breaker breaker-key max-attempts] :as opts} (merge (defaults) opts)
        safe-attempts (max 1 (long (or max-attempts 1)))
        sleep-fn (or (:sleep opts) (fn [ms] (Thread/sleep (long ms))))]
    (letfn [(now-secs [] (quot (long ((:clock opts))) 1000))]
    (loop [attempt 1 br breaker]
      (let [[allowed? br'] (if br
                             (cb/check br breaker-key (now-secs))
                             [true br])]
        (if-not allowed?
          {:outcome :breaker-open :attempts (dec attempt) :breaker br'}
          (let [result (try {:ok? true :value (thunk)}
                            (catch Exception e
                              (merge {:ok? false :error e}
                                     (ec/classify (ex-message e)))))]
            (if (:ok? result)
              {:outcome :success
               :value (:value result)
               :attempts attempt
               :breaker (if br (cb/record-success br' breaker-key) br)}
              (if-not (ec/retryable? result)
                {:outcome :non-retryable
                 :error (:error result)
                 :kind (:kind result)
                 :attempts attempt
                 :breaker br'}
                (let [br'' (if br
                             (cb/record-failure br' breaker-key (now-secs))
                             br')]
                  (if (>= attempt safe-attempts)
                    {:outcome :exhausted
                     :error (:error result)
                     :kind (:kind result)
                     :attempts attempt
                     :breaker br''}
                    (do (announce-retry! opts attempt result)
                        (sleep-fn (or (retry-after-delay-ms (:error result) ((:clock opts)))
                                      (backoff-ms opts attempt)))
                        (recur (inc attempt) br'')))))))))))))
