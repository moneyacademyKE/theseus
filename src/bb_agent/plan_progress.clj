(ns bb-agent.plan-progress
  "Pure projections of a persisted plan for completion, resumption and display."
  (:require [bb-agent.plan-manifest :as manifest]
            [clojure.string :as str]))

(defn terminal-step? [{:keys [status]}]
  (contains? #{:done :skipped} status))

(defn all-steps-terminal? [plan]
  (and (seq (:steps plan)) (every? terminal-step? (:steps plan))))

(defn awaiting-verification? [plan]
  (and (= :active (:status plan)) (:verify-all-cmd plan) (all-steps-terminal? plan)))

(defn unfinished-steps [plan]
  (when (= :active (:status plan))
    (seq (remove terminal-step? (:steps plan)))))

(def verification-next-action
  "All steps are terminal, but whole-plan verification has not passed. After addressing any failure, retry via `plan {action: \"verify_all\"}`.")

(defn remaining-work [plan]
  (or (unfinished-steps plan)
      (when (awaiting-verification? plan)
        [{:kind :verify-all :prompt verification-next-action}])))

(defn- esc-html [s]
  (-> (str (or s ""))
      (str/replace "&" "&amp;")
      (str/replace "<" "&lt;")
      (str/replace ">" "&gt;")))

(defn- fmt-ms [ms]
  (when (and (number? ms) (>= (long ms) 100))
    (let [secs (/ (double ms) 1000.0)]
      (if (< secs 60.0)
        (format "%.1fs" secs)
        (format "%dm%02ds" (long (quot secs 60)) (long (mod secs 60)))))))

(defn render-plan-card-html
  "Render a clean, live Telegram HTML checklist card for `plan` (ADRs 0136–0137)."
  [plan]
  (when (map? plan)
    (let [steps (vec (or (:steps plan) []))
          total (count steps)
          finished-count (count (filter terminal-step? steps))
          archived? (= :completed (:status plan))
          header (str "<b>" (if archived? "✅ " "📋 ") (esc-html (:title plan)) "</b>")
          lines (map (fn [{:keys [title status duration-ms]}]
                       (let [dur (when-let [d (fmt-ms duration-ms)] (str " (" d ")"))]
                         (case status
                           :done (str "☑️ " (esc-html title) dur)
                           :skipped (str "⏭️ " (esc-html title))
                           :in-progress (str "⏳ <b>" (esc-html title) "</b>")
                           (str "⬜ " (esc-html title)))))
                     steps)
          total-ms (when (and archived? (:created-at plan) (:completed-at plan))
                     (max 0 (- (long (:completed-at plan)) (long (:created-at plan)))))
          footer (if archived?
                   (if-let [d (fmt-ms total-ms)]
                     (str "<i>Plan completed and archived in " d ".</i>")
                     "<i>Plan completed and archived.</i>")
                   (str "<i>" finished-count "/" total " steps completed"
                        (when (awaiting-verification? plan) " — awaiting whole-plan verification")
                        "</i>"))]
      (str header "\n" (str/join "\n" lines) "\n" footer))))

(defn state-block [plan]
  (when (and (= :active (:status plan)) (seq (:steps plan)))
    (str "## PLAN STATE (harness)\n"
         "Title: " (:title plan) "\n"
         (when (awaiting-verification? plan) (str verification-next-action "\n"))
         (when (seq (:may-touch plan))
           (str "May-touch: " (str/join ", " (:may-touch plan)) "\n"))
         (str/join "\n"
                   (map (fn [{:keys [index title status depends-on fail-history]}]
                          (str "[" (name (or status :pending)) "] " index ". " title
                               (when (seq depends-on) (str " (after " (str/join "," depends-on) ")"))
                               (manifest/format-fail-history fail-history)))
                        (:steps plan))))))
