(ns demo.math)

(defn sum-range
  "Sum integers from a to b inclusive."
  [a b]
  (reduce + 0 (range a (inc b))))

(defn clamp
  "Constrain x to the inclusive range [lo, hi]."
  [x lo hi]
  (max lo (min x hi)))
