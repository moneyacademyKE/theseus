(ns bb-agent.blood-oracle-test
  "The differential parity gate (bd-1731): three live kernels must agree with
   their Clojure twins across >=20 recorded inputs, and a deliberately
   diverged fixture must make the gate RED with a named divergence class."
  (:require [bb-agent.blood-oracle :as oracle]
            [bb-agent.test-support :as sup]
            [clojure.test :refer [deftest is]]))

(deftest oracle-passes-on-the-three-live-kernels
  (sup/live (oracle/live-kernels?)
    (doseq [k [:sig_norm :hashline :repo_symbols]]
      (let [r (oracle/oracle! k {})]
        (is (:ok? r)
            (str "kernel " k " reported a divergence: " (pr-str (:first-divergence r))))
        (is (>= (:inputs r) 20)
            (str "kernel " k " must run at least 20 recorded inputs"))
        (is (zero? (:mismatch-count r))
            (str "kernel " k " reported " (:mismatch-count r) " mismatches"))))))

(deftest diverged-fixture-makes-it-red
  (let [r (oracle/oracle! :sig_norm {:native-override (fn [_input] [:send :file :bogus])})]
    (is (not (:ok? r)) "a diverged native fixture must make the gate RED")
    (is (pos? (:mismatch-count r)))
    (is (= :value-mismatch (get-in r [:first-divergence :class])))))

(deftest divergence-class-is-named-and-preview-bounded
  (let [r (oracle/oracle! :hashline {:native-override (fn [_input] "nope")})]
    (is (contains? oracle/divergence-classes
                   (get-in r [:first-divergence :class]))
        "the failure must name a known divergence class")
    (is (some? (get-in r [:first-divergence :detail])))
    (is (<= (count (get-in r [:first-divergence :native-preview])) 244))
    (is (number? (:clj-ms-mean r)))
    (is (number? (:native-ms-mean r)))))

(deftest report-names-the-kernel-and-the-counts
  (let [r (oracle/oracle! :sig_norm {:native-override (fn [_input] [:send :file :bogus])})
        text (oracle/format-report r)]
    (is (re-find #"FAIL kernel=sig_norm" text))
    (is (re-find #"first divergence: class=value-mismatch" text))
    (is (re-find #"mismatches=" text))))
