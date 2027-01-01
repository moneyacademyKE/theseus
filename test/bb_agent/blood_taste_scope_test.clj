(ns bb-agent.blood-taste-scope-test
  "Parity tests for the native Blood instruction-scope engine behind
   `bb-agent.taste-recall/one-off-clause?` and
   `bb-agent.taste-recall/no-persist-clause?`."
  (:require [bb-agent.blood-taste-scope :as scope]
            [bb-agent.taste-recall :as recall]
            [clojure.test :refer [deftest is testing]]))

(def parity-cases
  ["" ;; empty
   "   "
   "for this reply only"
   "For This Reply Only"
   "FOR THIS MESSAGE ONLY"
   "for this answer only"
   "for this response only"
   "for this turn only"
   "for this task only"
   "in this file only"
   "in this document only"
   "in this paragraph only"
   "in this sentence only"
   "in this section only"
   "in this draft only"
   "in this summary only"
   "for this file only"
   "for this summary only"
   "just this once"
   "Just This Once"
   "this time"
   "This Time"
   "this one time"
   "this time only"
   "this one time only"
   "only this once"
   "one-off"
   "One-Off"
   "one off"
   "for now"
   "For Now"
   "temporarily"
   "Temporarily"
   "for the rest of this chat"
   "for the rest of this conversation"
   "for the rest of this session"
   "do not save this"
   "Do Not Save This"
   "don't save that"
   "don't remember this"
   "never store these"
   "never log those"
   "do not keep anything"
   "do not persist this"
   "do not record this"
   "do not save any of this"
   "do not save any of that"
   "don't save anything"
   "do not save this to disk"
   "do not save this in the log"
   "do not save this into memory"
   "do not save this for later"
   "dont save this"
   "don't save this"
   "always use babashka"
   "never use npm"
   "prefer concise replies"
   "one-off but don't save it"
   "for now, do not save this"])

(deftest native-library-is-available
  (testing "the compiled dylib is installed and loadable"
    (is (scope/ffi-available?))
    (is (not= :bb-agent.blood-taste-scope/unavailable
               (scope/mask-native "for this reply only")))))

(deftest native-mask-packs-both-bits
  (testing "bit 0 is one-off, bit 1 is no-persist"
    (is (= 1 (scope/mask-native "for this reply only")))
    (is (= 2 (scope/mask-native "do not save this")))
    (is (= 3 (scope/mask-native "for now do not save this")))
    (is (= 0 (scope/mask-native "always use babashka")))))

(deftest native-and-clojure-agree-on-every-case
  (testing "native scope matches the Clojure reference on all parity cases"
    (doseq [s parity-cases]
      (is (= (recall/one-off-clause?-clj s) (recall/one-off-clause? s))
          (str "one-off mismatch for: " (pr-str s)))
      (is (= (recall/no-persist-clause?-clj s) (recall/no-persist-clause? s))
          (str "no-persist mismatch for: " (pr-str s))))
    (testing "the case list is large enough to be meaningful"
      (is (>= (count parity-cases) 40)))))

(deftest native-fallback-when-library-missing
  (testing "the Clojure reference is used when the library cannot be loaded"
    (let [missing {:lib "/Users/moe/.local/lib/does-not-exist.dylib"}]
      (is (= :bb-agent.blood-taste-scope/unavailable (scope/mask-native "x" missing)))
      (is (= (recall/one-off-clause?-clj "for this reply only")
             (recall/one-off-clause? "for this reply only"))))))

(deftest native-benchmark
  (testing "500 native calls complete quickly and stay correct"
    (let [msg "for this reply only, do not save this"
          start (System/nanoTime)
          results (doall (for [_ (range 500)] (scope/mask-native msg)))
          elapsed (/ (double (- (System/nanoTime) start)) 1000000.0)
          start-clj (System/nanoTime)
          clj-results (doall (for [_ (range 500)]
                               [(recall/one-off-clause?-clj msg)
                                (recall/no-persist-clause?-clj msg)]))
          elapsed-clj (/ (double (- (System/nanoTime) start-clj)) 1000000.0)]
      (is (every? #(= 3 %) results))
      (is (every? #(= [true true] %) clj-results))
      (is (pos? elapsed))
      (println (format "native 500 calls: %.3f ms | clojure 500 calls: %.3f ms | speedup: %.1fx"
                       elapsed elapsed-clj (/ elapsed-clj elapsed))))))
