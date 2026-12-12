(ns bb-agent.plan-forecast
  "Deadline feasibility as a pure function.

  Every input arrives in the map: `remaining-work`, `remaining-days`,
  `deadline`, `today`, `missed`. Nothing is read from the clock, the disk or a
  global, so the same map always yields the same answer. `today` and `deadline`
  only ever reach `compare`, which keeps the function honest about whatever
  comparable the caller already holds — LocalDate, epoch day, ISO string —
  instead of demanding one representation.")

(defn- pace
  "Work per remaining day, or 0 when no day is left to spend it in.

  Zero is the deliberate answer where a division would hand the caller an
  infinity or a NaN they would then have to guard against themselves."
  [work days]
  (if (pos? days) (/ work days) 0))

(defn- past-deadline?
  "Is `today` strictly after `deadline`? A missing date is not a verdict."
  [today deadline]
  (boolean (and today deadline (pos? (compare today deadline)))))

(defn forecast
  "How fast the remaining work has to move.

  :before    the pace the original plan implied — all the work spread over
             every remaining day, before any of them were missed
  :after     the pace now owed — missed days are spent, so the same work lands
             in fewer days
  :feasible? false when the deadline has passed or when no working day is
             left; true when nothing remains, even past the deadline"
  [{:keys [remaining-work remaining-days deadline today missed]}]
  (let [work      (or remaining-work 0)
        days      (or remaining-days 0)
        missed    (or missed 0)
        days-left (- days missed)
        owed?     (pos? work)]
    {:before    {:per-day (pace work days)}
     :after     {:per-day (pace work days-left)}
     :feasible? (boolean
                 (cond
                   (not owed?) true
                   (past-deadline? today deadline) false
                   :else (pos? days-left)))}))
