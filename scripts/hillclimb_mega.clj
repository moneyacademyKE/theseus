(ns hillclimb-mega
  "Mega 180-file Karpathy Autoresearch benchmark (~12,000 LOC across 12 packages
   with deep 5-hop dependency graphs and 140+ decoy modules) to hillclimb real
   large-repo tool-call efficiency toward 10-20x reduction."
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [bb-agent.config :as config]
            [bb-agent.core :as core]
            [clojure.string :as str]))

(defn- decoy-module [pkg idx]
  (let [ns-name (str "mega." pkg ".mod-" idx)]
    [(str "src/mega/" pkg "/mod_" idx ".clj")
     (str "(ns " ns-name ")\n\n"
          ";; NOTE: internal helper module " idx " for " pkg "\n"
          "(def module-id \"" ns-name "\")\n\n"
          "(defn compute-" idx " [x]\n  (+ (long (or x 0)) " idx "))\n\n"
          "(defn describe-" idx " [m]\n  (assoc m :source module-id :tag :" pkg "-" idx "))\n"
          ";; DOC: stable contract — do not alter without RFC\n")]))

(def ^:private core-files
  {"bb.edn" "{:paths [\"src\" \"test\"]}"

   ;; --- M1 + M5: 5-hop dependency chain with 3 interacting bugs ---
   "src/mega/util/rounding.clj"
   "(ns mega.util.rounding)\n\n(defn round-half-up\n  \"Round double x to nearest long (half up).\"\n  [x]\n  ;; BUG: truncates via long instead of Math/round\n  (long x))\n"

   "src/mega/domain/currency.clj"
   "(ns mega.domain.currency\n  (:require [mega.util.rounding :as rnd]))\n\n(defn convert-cents [cents rate]\n  (rnd/round-half-up (* (double cents) (double rate))))\n"

   "src/mega/domain/pricing.clj"
   "(ns mega.domain.pricing\n  (:require [mega.domain.currency :as cur]))\n\n(defn net-price [cents fx-rate discount-pct]\n  (let [converted (cur/convert-cents cents fx-rate)\n        disc (cur/convert-cents converted discount-pct)]\n    (- converted disc)))\n"

   "src/mega/domain/tax.clj"
   "(ns mega.domain.tax\n  (:require [mega.util.rounding :as rnd]))\n\n(defn vat-amount [cents]\n  ;; BUG: uses 0.08 instead of 0.16 VAT\n  (rnd/round-half-up (* (double cents) 0.08)))\n"

   "src/mega/infra/cache.clj"
   "(ns mega.infra.cache)\n\n(def store (atom {}))\n\n(defn cache-key [tenant-id sku]\n  ;; BUG: ignores tenant-id causing cross-tenant collision\n  (str \"item:\" (name sku)))\n\n(defn put-val! [tenant-id sku v]\n  (swap! store assoc (cache-key tenant-id sku) v))\n\n(defn get-val [tenant-id sku]\n  (get @store (cache-key tenant-id sku)))\n"

   "src/mega/service/checkout.clj"
   "(ns mega.service.checkout\n  (:require [mega.domain.pricing :as pricing]\n            [mega.domain.tax :as tax]\n            [mega.infra.cache :as cache]))\n\n(defn total-cents [{:keys [cents fx-rate discount-pct]}]\n  (let [net (pricing/net-price cents fx-rate discount-pct)\n        vat (tax/vat-amount net)]\n    {:net net :vat vat :total (+ net vat)}))\n\n(defn cached-quote [tenant-id sku req]\n  (or (cache/get-val tenant-id sku)\n      (let [q (total-cents req)]\n        (cache/put-val! tenant-id sku q)\n        q)))\n"

   "src/mega/api/orders.clj"
   "(ns mega.api.orders\n  (:require [mega.service.checkout :as checkout]))\n\n(defn handle-quote [tenant-id sku req]\n  {:status 200 :data (checkout/cached-quote tenant-id sku req)})\n"

   ;; --- M2: 8-file cross-cutting rename target (util.money/to-cents -> parse-minor-units [dollars currency-kw]) ---
   "src/mega/util/money.clj"
   "(ns mega.util.money)\n\n(defn to-cents [dollars]\n  (Math/round (* (double dollars) 100.0)))\n"

   "src/mega/domain/invoice.clj"
   "(ns mega.domain.invoice\n  (:require [mega.util.money :as money]))\n\n(defn line-cents [dollars]\n  (money/to-cents dollars))\n"

   "src/mega/domain/payout.clj"
   "(ns mega.domain.payout\n  (:require [mega.util.money :as money]))\n\n(defn payout-cents [dollars]\n  (money/to-cents dollars))\n"

   "src/mega/service/billing.clj"
   "(ns mega.service.billing\n  (:require [mega.util.money :as money]\n            [mega.domain.invoice :as inv]))\n\n(defn charge-cents [dollars]\n  (+ (inv/line-cents dollars) (money/to-cents 1.50)))\n"

   "src/mega/service/refund.clj"
   "(ns mega.service.refund\n  (:require [mega.util.money :as money]))\n\n(defn refund-cents [dollars]\n  (money/to-cents dollars))\n"

   "src/mega/service/inventory.clj"
   "(ns mega.service.inventory)\n\n(def stock (atom {:book 10}))\n\n(defn reserve! [sku qty]\n  (swap! stock update sku (fnil - 0) qty))\n"

   "src/mega/api/billing_api.clj"
   "(ns mega.api.billing-api\n  (:require [mega.util.money :as money]\n            [mega.service.billing :as billing]))\n\n(defn post-charge [dollars]\n  {:charged (billing/charge-cents dollars)\n   :fee (money/to-cents 0.50)})\n"

   "src/mega/api/payout_api.clj"
   "(ns mega.api.payout-api\n  (:require [mega.util.money :as money]\n            [mega.domain.payout :as payout]))\n\n(defn post-payout [dollars]\n  {:payout (payout/payout-cents dollars)\n   :min-fee (money/to-cents 0.25)})\n"

   ;; --- M4: 6 SEC-TODO / PERF-TODO markers scattered in 6 packages ---
   "src/mega/auth/token.clj"
   "(ns mega.auth.token)\n\n;; SEC-TODO: raise min-token-len from 8 to 32\n(def min-token-len 8)\n"

   "src/mega/auth/session.clj"
   "(ns mega.auth.session)\n\n;; SEC-TODO: set cookie-secure? to true\n(def cookie-secure? false)\n"

   "src/mega/net/client.clj"
   "(ns mega.net.client)\n\n;; PERF-TODO: raise pool-size from 2 to 16\n(def pool-size 2)\n"

   "src/mega/net/retry.clj"
   "(ns mega.net.retry)\n\n;; PERF-TODO: lower base-backoff-ms from 5000 to 250\n(def base-backoff-ms 5000)\n"

   "src/mega/storage/writer.clj"
   "(ns mega.storage.writer)\n\n;; SEC-TODO: set file-mode to \"rw-------\"\n(def file-mode \"rw-r--r--\")\n"

   "src/mega/queue/worker.clj"
   "(ns mega.queue.worker)\n\n;; PERF-TODO: raise batch-size from 1 to 50\n(def batch-size 1)\n"

   ;; --- Test suites ---
   "test/mega/suite_checkout_test.clj"
   "(ns mega.suite-checkout-test\n  (:require [clojure.test :refer [deftest is]]\n            [mega.api.orders :as orders]\n            [mega.infra.cache :as cache]))\n\n(deftest checkout-and-tenant-isolation-test\n  (reset! cache/store {})\n  ;; 1000 * 1.005 = 1005.0 -> round-half-up = 1005; 10% disc = 101; net = 904; 16% vat = 145; total = 1049\n  (let [r1 (:data (orders/handle-quote :t1 :book {:cents 1000 :fx-rate 1.005 :discount-pct 0.10}))\n        r2 (:data (orders/handle-quote :t2 :book {:cents 2000 :fx-rate 1.0 :discount-pct 0.0}))]\n    (is (= 904 (:net r1)))\n    (is (= 145 (:vat r1)))\n    (is (= 1049 (:total r1)))\n    (is (= 2000 (:net r2)) \"tenant t2 must not get tenant t1 cached quote\")))\n"

   "test/mega/suite_money_test.clj"
   "(ns mega.suite-money-test\n  (:require [clojure.test :refer [deftest is]]\n            [mega.util.money :as money]\n            [mega.api.billing-api :as bapi]\n            [mega.api.payout-api :as papi]\n            [mega.service.refund :as ref]))\n\n(deftest money-contract-test\n  (is (= 1250 (money/to-cents 12.50)))\n  (is (= {:charged 1150 :fee 50} (bapi/post-charge 10.00)))\n  (is (= {:payout 500 :min-fee 25} (papi/post-payout 5.00)))\n  (is (= 300 (ref/refund-cents 3.00))))\n"

   "test/mega/suite_security_test.clj"
   "(ns mega.suite-security-test\n  (:require [clojure.test :refer [deftest is]]\n            [mega.auth.token :as tok]\n            [mega.auth.session :as sess]\n            [mega.net.client :as cli]\n            [mega.net.retry :as ret]\n            [mega.storage.writer :as wr]\n            [mega.queue.worker :as wk]))\n\n(deftest security-and-perf-hardening-test\n  (is (= 32 tok/min-token-len))\n  (is (true? sess/cookie-secure?))\n  (is (= 16 cli/pool-size))\n  (is (= 250 ret/base-backoff-ms))\n  (is (= \"rw-------\" wr/file-mode))\n  (is (= 50 wk/batch-size)))\n"})

(def ^:private decoy-packages
  ["alpha" "beta" "gamma" "delta" "epsilon" "zeta" "eta" "theta" "iota" "kappa" "lambda" "mu"])

(defn- setup-mega-workspace! []
  (let [dir (str (fs/create-temp-dir {:prefix "theseus-mega-"}))
        decoys (for [pkg decoy-packages i (range 1 14)] (decoy-module pkg i))
        all-files (into core-files decoys)]
    (doseq [[rel content] all-files]
      (let [p (fs/path dir rel)]
        (fs/create-dirs (fs/parent p))
        (spit (str p) content)))
    dir))

(defn- run-bb-eval [dir code]
  (let [r (proc/shell {:dir dir :out :string :err :string :continue true}
                      "bb" "-cp" "src:test" "-e" code)]
    (zero? (:exit r))))

(def mega-tasks
  [{:id "M1-5hop-bugs"
    :prompt "The test suite test/mega/suite_checkout_test.clj is failing due to 3 bugs buried across the 180-file repo (pricing/rounding, tax, and cache). Find and fix all 3 bugs so mega.suite-checkout-test passes."
    :verify (fn [dir _]
              (run-bb-eval dir "(require '[clojure.test :as t] '[mega.suite-checkout-test]) (let [r (t/run-tests 'mega.suite-checkout-test)] (when (or (pos? (:fail r)) (pos? (:error r))) (System/exit 1)))"))}
   {:id "M2-8file-rename"
    :prompt "Rename mega.util.money/to-cents to mega.util.money/parse-minor-units taking [dollars currency-kw] (returning minor units; for :jpy return (Math/round (double dollars)), otherwise (Math/round (* (double dollars) 100.0))). Update ALL callers across src/ and test/ (passing :usd), and verify mega.suite-money-test passes."
    :verify (fn [dir _]
              (and (run-bb-eval dir "(require '[clojure.test :as t] '[mega.suite-money-test] '[mega.util.money :as m]) (let [r (t/run-tests 'mega.suite-money-test)] (assert (and (zero? (:fail r)) (zero? (:error r)) (= 1250 (m/parse-minor-units 12.50 :usd)) (= 500 (m/parse-minor-units 500 :jpy)))))")
                   (every? #(not (str/includes? (slurp (str %)) "to-cents"))
                           (fs/glob dir "{src,test}/**/*.clj"))))}
   {:id "M3-new-subsys"
    :prompt "Create two new modules: src/mega/domain/audit_event.clj with (defn make-event [action payload] {:action action :payload payload :ts (System/currentTimeMillis)}) and src/mega/service/audit.clj with (def events (atom [])) and (defn record! [action payload] (swap! events conj (audit-event/make-event action payload))). Wire audit/record! into src/mega/service/checkout.clj (in total-cents), src/mega/service/refund.clj (in refund-cents), and src/mega/service/inventory.clj (in reserve!). Add test/mega/suite_audit_test.clj verifying all 3 emit audit events, and run mega.suite-audit-test."
    :verify (fn [dir _]
              (and (fs/regular-file? (fs/path dir "src/mega/domain/audit_event.clj"))
                   (fs/regular-file? (fs/path dir "src/mega/service/audit.clj"))
                   (fs/regular-file? (fs/path dir "test/mega/suite_audit_test.clj"))
                   (run-bb-eval dir "(require '[clojure.test :as t] '[mega.suite-audit-test] '[mega.service.audit :as a] '[mega.service.checkout :as c] '[mega.service.refund :as r] '[mega.service.inventory :as i]) (reset! a/events []) (c/total-cents {:cents 100 :fx-rate 1.0 :discount-pct 0.0}) (r/refund-cents 2.0) (i/reserve! :book 1) (let [tr (t/run-tests 'mega.suite-audit-test)] (assert (and (>= (count @a/events) 3) (zero? (:fail tr)) (zero? (:error tr)))))")))}
   {:id "M4-6todo-sweep"
    :prompt "Across the entire 180-file repo, find all SEC-TODO and PERF-TODO comments in src/, apply every requested fix, remove the SEC-TODO/PERF-TODO comments, and verify mega.suite-security-test passes."
    :verify (fn [dir _]
              (and (run-bb-eval dir "(require '[clojure.test :as t] '[mega.suite-security-test]) (let [r (t/run-tests 'mega.suite-security-test)] (when (or (pos? (:fail r)) (pos? (:error r))) (System/exit 1)))")
                   (every? #(let [s (slurp (str %))] (and (not (str/includes? s "SEC-TODO")) (not (str/includes? s "PERF-TODO"))))
                           (fs/glob dir "src/**/*.clj"))))}
   {:id "M5-impact-audit"
    :prompt "Without editing any files, trace every direct and transitive caller of mega.util.rounding/round-half-up across the 180-file repo, list the exact call chains up to the API layer, and name the test suite that exercises it."
    :verify (fn [_ res]
              (let [txt (str/lower-case (str (:assistant/final res)))]
                (and (str/includes? txt "currency")
                     (str/includes? txt "pricing")
                     (str/includes? txt "tax")
                     (str/includes? txt "checkout")
                     (str/includes? txt "orders")
                     (str/includes? txt "suite-checkout-test"))))}])

(defn run-one [base-cfg {:keys [id prompt verify]}]
  (let [dir (setup-mega-workspace!)
        t0 (System/currentTimeMillis)
        cfg (assoc base-cfg
                   :cwd dir
                   :session/id (str "mega-" id "-" t0)
                   :session/shared? true
                   :max-tool-rounds 30
                   :repl/enforce false
                   :approval/mode :auto-all)]
    (try
      (let [res (core/run-turn! cfg prompt)
            ms (- (System/currentTimeMillis) t0)
            tcalls (vec (or (:tool/results res) []))
            errs (count (filter #(= :error (:status %)) tcalls))
            err-msgs (vec (take 2 (keep #(when (= :error (:status %))
                                           (str (:tool/name %) ": "
                                                (let [m (str (or (:error/message %) (:stderr %) ""))]
                                                  (subs m 0 (min 90 (count m))))))
                                        tcalls)))
            ok? (boolean (try (verify dir res) (catch Exception _ false)))]
        {:id id :pass? ok? :tool-calls (count tcalls) :errors errs :err-msgs err-msgs :ms ms
         :tools (mapv :tool/name tcalls)})
      (catch Exception e
        {:id id :pass? false :tool-calls 0 :errors 1 :ms (- (System/currentTimeMillis) t0)
         :error (.getMessage e) :tools []})
      (finally
        (try (fs/delete-tree dir) (catch Exception _ nil))))))

(defn -main [& args]
  (let [mode-arg (first args)
        base-cfg (cond-> (config/load-config)
                   mode-arg (assoc :tools/mode (keyword mode-arg)))
        t0 (System/currentTimeMillis)
        results (mapv deref (mapv #(future (run-one base-cfg %)) mega-tasks))
        total-ms (- (System/currentTimeMillis) t0)
        passed (count (filter :pass? results))
        total-tc (reduce + 0 (map :tool-calls results))
        total-errs (reduce + 0 (map :errors results))]
    (println (format "=== MEGA 180-FILE BENCHMARK (mode=%s, model=%s/%s) ==="
                     (name (or (:tools/mode base-cfg) :classic))
                     (name (or (:provider base-cfg) :default))
                     (:model base-cfg)))
    (doseq [{:keys [id pass? tool-calls errors err-msgs ms tools error]} results]
      (println (format "  %-16s | %s | tools=%2d | errs=%d | %6dms | %s%s%s"
                       id (if pass? "PASS" "FAIL") tool-calls errors ms
                       (pr-str tools)
                       (if (seq err-msgs) (str " ERRS:" (pr-str err-msgs)) "")
                       (if error (str " ERR:" error) ""))))
    (println (format "TOTAL: pass=%d/%d | total_tools=%d (mean=%.2f) | errs=%d | wall=%dms"
                     passed (count results) total-tc (/ (double total-tc) (count results))
                     total-errs total-ms))
    (when (< passed (count results)) (System/exit 1))))

(apply -main *command-line-args*)
