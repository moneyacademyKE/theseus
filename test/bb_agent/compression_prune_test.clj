(ns bb-agent.compression-prune-test
  "Guards how much of an old tool argument survives pruning.

   Regression: `pruned-arg-cap` was 400 chars with an 80-char preview, so on a
   long-horizon task every earlier `write_file` body collapsed to an unreadable
   stub and the model could no longer see what it had actually written."
  (:require [clojure.test :refer [deftest is testing]]
            [bb-agent.compression :as compression]))

(defn- pruned-old-arg
  "Prune with keep-recent 1 so the older round's arguments are in scope."
  [body]
  (let [msgs [{:role :assistant
               :tool/requests [{:tool/name "write_file"
                                :tool/args {:path "a.md" :content body}}]}
              {:role :tool :content "ok"}
              {:role :tool :content "ok"}]
        out (compression/prune-old-tool-results msgs 1)]
    (-> out first :tool/requests first :tool/args :content)))

(deftest moderate-old-arguments-survive-intact
  (testing "a 1500-char body sits below the cap and passes through verbatim"
    (let [body (apply str (repeat 1500 "x"))]
      (is (= body (pruned-old-arg body))))))

(deftest oversized-old-arguments-stay-bounded
  (testing "a 6000-char body is pruned and the breadcrumb reports the real size"
    (let [body (apply str (repeat 6000 "y"))
          pruned (pruned-old-arg body)]
      (is (re-find #"arg pruned: 6000 chars" pruned))
      (is (< (count pruned) 400)))))
