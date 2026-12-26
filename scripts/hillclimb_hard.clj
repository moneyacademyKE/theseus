(ns hillclimb-hard
  "Hard 12-file Karpathy Autoresearch benchmark for measuring real multi-file
   coding tool-call efficiency (cross-cutting refactors, new module creation +
   wiring, multi-bug hunts, multi-pattern audits, and end-to-end features)."
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [bb-agent.config :as config]
            [bb-agent.core :as core]
            [clojure.string :as str]))

(def ^:private fixture-files
  {"bb.edn" "{:paths [\"src\" \"test\"]}"
   "src/shop/config.clj"
   "(ns shop.config)\n\n;; FIXME: tax-rate should be 0.16 (16% VAT), not 0.10\n(def tax-rate 0.10)\n;; FIXME: free-shipping-cents should be 5000, not 10000\n(def free-shipping-cents 10000)\n(def currency \"USD\")\n"
   "src/shop/money.clj"
   "(ns shop.money)\n\n(defn format-money [cents]\n  (format \"$%.2f\" (/ (double cents) 100.0)))\n\n(defn pct-of [cents rate]\n  (Math/round (* (double cents) (double rate))))\n"
   "src/shop/discount.clj"
   "(ns shop.discount\n  (:require [shop.money :as money]))\n\n(defn apply-code [subtotal-cents code]\n  (case code\n    \"SAVE10\" (- subtotal-cents (money/pct-of subtotal-cents 0.10))\n    \"SAVE20\" (- subtotal-cents (money/pct-of subtotal-cents 0.20))\n    subtotal-cents))\n"
   "src/shop/tax.clj"
   "(ns shop.tax\n  (:require [shop.config :as cfg]\n            [shop.money :as money]))\n\n(defn calc-tax [cents]\n  (money/pct-of cents cfg/tax-rate))\n"
   "src/shop/shipping.clj"
   "(ns shop.shipping\n  (:require [shop.config :as cfg]))\n\n(defn shipping-fee [subtotal-cents]\n  ;; BUG: should be <= not < (orders at exact threshold get free shipping)\n  (if (> subtotal-cents cfg/free-shipping-cents) 0 700))\n"
   "src/shop/inventory.clj"
   "(ns shop.inventory)\n\n(def stock (atom {:book 10 :mug 5 :pen 0}))\n\n(defn in-stock? [sku qty]\n  ;; BUG: uses > instead of >=\n  (> (get @stock sku 0) qty))\n"
   "src/shop/validate.clj"
   "(ns shop.validate)\n\n(defn valid-item? [{:keys [sku qty price-cents]}]\n  (and (keyword? sku) (pos? (long (or qty 0))) (pos? (long (or price-cents 0)))))\n"
   "src/shop/order.clj"
   "(ns shop.order\n  (:require [shop.discount :as disc]\n            [shop.tax :as tax]\n            [shop.shipping :as ship]\n            [shop.money :as money]\n            [shop.validate :as val]))\n\n(defn line-total [{:keys [qty price-cents]}]\n  (* (long qty) (long price-cents)))\n\n(defn compute-order [{:keys [items coupon]}]\n  (when (every? val/valid-item? items)\n    (let [sub (reduce + 0 (map line-total items))\n          after-disc (disc/apply-code sub coupon)\n          t (tax/calc-tax after-disc)\n          s (ship/shipping-fee after-disc)\n          tot (+ after-disc t s)]\n      {:subtotal sub :discounted after-disc :tax t :shipping s :total tot\n       :display (money/format-money tot)})))\n"
   "src/shop/api.clj"
   "(ns shop.api\n  (:require [shop.order :as order]\n            [shop.inventory :as inv]\n            [shop.money :as money]))\n\n(defn quote-order [req]\n  (if-let [res (order/compute-order req)]\n    {:status 200 :body res :summary (str \"Total: \" (money/format-money (:total res)))}\n    {:status 400 :error \"invalid order\"}))\n\n(defn can-fulfill? [items]\n  (every? (fn [{:keys [sku qty]}] (inv/in-stock? sku qty)) items))\n"
   "test/shop/order_test.clj"
   "(ns shop.order-test\n  (:require [clojure.test :refer [deftest is]]\n            [shop.order :as order]\n            [shop.api :as api]\n            [shop.inventory :as inv]))\n\n(deftest basic-order-test\n  (let [res (order/compute-order {:items [{:sku :book :qty 2 :price-cents 2500}]})]\n    ;; subtotal=5000, tax(16%)=800, shipping(free at >=5000)=0, total=5800\n    (is (= 5000 (:subtotal res)))\n    (is (= 800 (:tax res)))\n    (is (= 0 (:shipping res)))\n    (is (= 5800 (:total res)))\n    (is (= \"$58.00\" (:display res)))))\n\n(deftest fulfill-exact-stock-test\n  (is (true? (api/can-fulfill? [{:sku :mug :qty 5}]))))\n"})

(defn- setup-workspace! []
  (let [dir (str (fs/create-temp-dir {:prefix "theseus-hard-"}))]
    (doseq [[rel content] fixture-files]
      (let [p (fs/path dir rel)]
        (fs/create-dirs (fs/parent p))
        (spit (str p) content)))
    dir))

(defn- run-bb-eval [dir code]
  (let [r (proc/shell {:dir dir :out :string :err :string :continue true}
                      "bb" "-cp" "src:test" "-e" code)]
    (zero? (:exit r))))

(def hard-tasks
  [{:id "H1-3bug-hunt"
    :prompt "The test suite test/shop/order_test.clj is failing due to 3 bugs across the codebase. Find and fix all 3 bugs so shop.order-test passes completely."
    :verify (fn [dir _]
              (run-bb-eval dir "(require '[clojure.test :as t] '[shop.order-test]) (let [r (t/run-tests 'shop.order-test)] (when (or (pos? (:fail r)) (pos? (:error r))) (System/exit 1)))"))}
   {:id "H2-4file-rename"
    :prompt "Rename shop.money/format-money to shop.money/cents->usd across EVERY file in src/ and test/ (keep exact behavior), and verify shop.order-test loads and runs cleanly (you don't need to fix unrelated bugs)."
    :verify (fn [dir _]
              (and (run-bb-eval dir "(require '[shop.money :as m] '[shop.order] '[shop.api]) (assert (= \"$12.50\" (m/cents->usd 1250)))")
                   (every? #(not (str/includes? (slurp (str %)) "format-money"))
                           (fs/glob dir "{src,test}/**/*.clj"))))}
   {:id "H3-new-module"
    :prompt "Create a new module src/shop/receipt.clj with (defn render-receipt [order-map] ...) returning a multi-line string containing Subtotal, Tax, Shipping, and Total formatted with shop.money/format-money. Wire it into src/shop/api.clj as (defn receipt-text [req] ...), add test/shop/receipt_test.clj testing both functions, and verify shop.receipt-test passes."
    :verify (fn [dir _]
              (and (fs/regular-file? (fs/path dir "src/shop/receipt.clj"))
                   (fs/regular-file? (fs/path dir "test/shop/receipt_test.clj"))
                   (run-bb-eval dir "(require '[clojure.test :as t] '[shop.receipt-test] '[shop.api :as api]) (let [r (t/run-tests 'shop.receipt-test)] (assert (and (zero? (:fail r)) (zero? (:error r)) (string? (api/receipt-text {:items [{:sku :book :qty 1 :price-cents 1000}]})))))")))}
   {:id "H4-multi-fixme"
    :prompt "Find all FIXME and BUG comments across src/, fix every one of them, remove the FIXME/BUG comments, and verify shop.order-test passes."
    :verify (fn [dir _]
              (and (run-bb-eval dir "(require '[clojure.test :as t] '[shop.order-test]) (let [r (t/run-tests 'shop.order-test)] (when (or (pos? (:fail r)) (pos? (:error r))) (System/exit 1)))")
                   (every? #(let [s (slurp (str %))] (and (not (str/includes? s "FIXME")) (not (str/includes? s "BUG:"))))
                           (fs/glob dir "src/**/*.clj"))))}
   {:id "H5-arch-audit"
    :prompt "Audit all files in src/shop/ without editing anything. List every namespace, its dependencies within shop.*, and every FIXME or BUG comment with exact file path."
    :verify (fn [_ res]
              (let [txt (str/lower-case (str (:assistant/final res)))]
                (and (str/includes? txt "shop.config")
                     (str/includes? txt "shop.shipping")
                     (str/includes? txt "shop.inventory")
                     (str/includes? txt "shop.order")
                     (str/includes? txt "shop.api"))))}])

(defn run-one [base-cfg {:keys [id prompt verify]}]
  (let [dir (setup-workspace!)
        t0 (System/currentTimeMillis)
        cfg (assoc base-cfg
                   :cwd dir
                   :session/id (str "hard-" id "-" t0)
                   :session/shared? true
                   :max-tool-rounds 20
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
        results (mapv deref (mapv #(future (run-one base-cfg %)) hard-tasks))
        total-ms (- (System/currentTimeMillis) t0)
        passed (count (filter :pass? results))
        total-tc (reduce + 0 (map :tool-calls results))
        total-errs (reduce + 0 (map :errors results))]
    (println (format "=== HARD 12-FILE BENCHMARK (mode=%s, model=%s/%s) ==="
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
