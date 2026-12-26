(ns demo.math-test
  (:require [clojure.test :refer [deftest is]]
            [demo.math :as math]))

(deftest sum-range-test
  (is (= 15 (math/sum-range 1 5)))
  (is (= 10 (math/sum-range 1 4))))

(deftest clamp-test
  ;; below the lower bound
  (is (= 5 (math/clamp 1 5 10)))
  (is (= 5 (math/clamp 4 5 10)))
  ;; inside the band, including both edges
  (is (= 5 (math/clamp 5 5 10)))
  (is (= 7 (math/clamp 7 5 10)))
  (is (= 10 (math/clamp 10 5 10)))
  ;; above the upper bound
  (is (= 10 (math/clamp 99 5 10))))
