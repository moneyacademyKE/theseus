(ns bb-agent.loc-ceiling-exemption-test
  "The LOC-ceiling gate must grandfather deliberately, and only deliberately:
   an exemption freezes a file at its recorded size, so growth past it is red.
   As of bd-366c no module is exempted any more; every tracked module must sit
   under the 500 LOC ceiling on its own."
  (:require [bb-agent.certification :as cert]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(defn- temp-file-with-lines!
  "Write `n` lines into a temp file and return its path."
  [n]
  (let [f (java.io.File/createTempFile "loc-ceiling" ".clj")]
    (spit f (str (str/join "\n" (repeat n ";; filler")) "\n"))
    (.getPath f)))

(deftest an-unexempted-file-over-the-ceiling-is-a-violation
  (let [p (temp-file-with-lines! 501)
        res (cert/check-loc-ceiling [p] {})]
    (is (false? (:ok? res)))
    (is (= :not-exempted (:reason (first (:violations res)))))))

(deftest an-exempted-file-passes-while-it-stays-under-its-recorded-ceiling
  (let [p (temp-file-with-lines! 501)
        ex {p {:reason "test" :debt-bead "bd-test" :max-loc 600}}
        res (cert/check-loc-ceiling [p] ex)]
    (is (true? (:ok? res)) (pr-str (:violations res)))
    (is (= 1 (count (:exemptions res))))
    (is (= "bd-test" (:debt-bead (first (:exemptions res)))))))

(deftest an-exemption-that-grows-past-its-recorded-ceiling-goes-red-again
  (let [p (temp-file-with-lines! 501)
        ex {p {:reason "test" :debt-bead "bd-test" :max-loc 10}}
        res (cert/check-loc-ceiling [p] ex)]
    (is (false? (:ok? res)))
    (is (= :exemption-overgrown (:reason (first (:violations res)))))))

(deftest no-module-is-grandfathered-any-more
  (is (empty? cert/loc-ceiling-exemptions)))

(deftest every-monitored-module-sits-under-the-ceiling-without-an-exemption
  (let [res (cert/check-loc-ceiling cert/loc-ceiling-monitored)]
    (is (true? (:ok? res)) (pr-str (:violations res)))
    (is (empty? (:exemptions res)))))

(deftest the-repl-modules-are-under-the-ceiling
  (doseq [p ["src/bb_agent/repl.clj"
             "src/bb_agent/repl_batch.clj"
             "src/bb_agent/repl_inspect.clj"]]
    (let [res (cert/check-loc-ceiling [p] {})]
      (is (true? (:ok? res)) (str p " " (pr-str (:violations res)))))))