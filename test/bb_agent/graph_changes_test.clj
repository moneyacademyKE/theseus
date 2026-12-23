(ns bb-agent.graph-changes-test
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.graph-changes :as changes]
            [clojure.test :refer [deftest is]]))

(deftest deleted-contract-retains-old-callers-and-test-evidence
  (let [before (changes/snapshot {"src/a.clj" "(ns a) (defn gone [] (inc 1)) (def stay 1)"
                                  "src/b.clj" "(ns b (:require [a])) (defn use-a [] (a/gone))"
                                  "test/b_test.clj" "(ns b-test (:require [b]))"})
        after (changes/snapshot {"src/moved.clj" "(ns a) (defn fresh [] (inc 1)) (def stay 1)"})
        result (changes/change-capsule before after)]
    (is (= ["b/use-a"] (:affected-callers (changes/planning-capsule before ["a/gone"]))))
    (is (= ["test/b_test.clj"] (:affected-tests result)))
    (is (= ["a/stay"] (:moved result)))
    (is (= ["a/fresh"] (:added result)))
    (is (= ["a/gone" "b/use-a"] (:removed result)))
    (is (= [["a/gone" "a/fresh"]] (:possible-renames result)))
    (is (some #{["a/fresh" "clojure.core/inc"]} (:new-dependencies result)))
    (is (some #{["b/use-a" "a/gone"]} (:removed-dependencies result)))
    (is (= ["b/use-a"] (:affected-callers result)))))

(deftest index-versus-disk-ignores-display-cut-and-adjacent-form
  (fs/with-temp-dir [root {}]
    (let [git #(p/shell {:dir (str root) :out :string :err :string} %)
          file (str (fs/path root "src/a.clj"))]
      (git "git init -q")
      (fs/create-dirs (fs/parent file))
      (spit file "(ns a) (def left :λ) (def right 2)")
      (git "git add src")
      (spit file "(ns a) (def left :λ) (def right 3)")
      (let [result (changes/analyze {:root root :mode :unstaged :truncated? true})]
        (is (= :index (:baseline result)))
        (is (:display-truncated? result))
        (is (get-in result [:coverage :complete?]))
        (is (= ["a/right"] (:modified result))))
      (spit file "(ns a")
      (is (false? (get-in (changes/analyze {:root root :mode :unstaged}) [:coverage :complete?]))))))

(deftest certification-never-invents-a-release-baseline
  (is (= :baseline-required (get-in (changes/release-advice {}) [:coverage :reason])))
  (is (false? (get-in (changes/release-advice {:baseline "not-a-real-ref-bd463b"}) [:coverage :complete?]))))
