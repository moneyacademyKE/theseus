(ns bb-agent.pass-veto-test
  "Fresh-context PASS/VETO briefs that can actually refuse (bd-a1d3, third gate).
   The deterministic half is the contract and the parsing: the brief must carry
   explicit veto_conditions, and a verdict that arrives without evidence, or in
   no parseable shape at all, must block rather than wave the commit through."
  (:require [bb-agent.commit-gate :as cg]
            [bb-agent.pass-veto :as pv]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest brief-carries-explicit-veto-conditions
  (let [b (pv/brief {:task "review the eval seam"})]
    (is (seq (:veto-conditions b)))
    (is (= pv/default-veto-conditions (:veto-conditions b)))
    (is (str/includes? (:prompt b) "VETO CONDITIONS"))
    (is (str/includes? (:prompt b) "review the eval seam"))
    (is (str/includes? (:prompt b) "VERDICT: PASS | VERDICT: VETO"))
    (is (str/includes? (:prompt b) "not a verdict"))
    (testing "the reviewer never sees the author's reasoning"
      (is (str/includes? (:prompt b) "withheld on purpose")))))

(deftest brief-honours-caller-supplied-conditions-and-checks
  (let [b (pv/brief {:task "t"
                     :veto-conditions ["no red receipt"]
                     :checks ["bb lint" "bb test-roster"]
                     :evidence-required 3})]
    (is (= ["no red receipt"] (:veto-conditions b)))
    (is (= ["bb lint" "bb test-roster"] (:checks b)))
    (is (= 3 (:evidence-minimum b)))
    (is (str/includes? (:prompt b) "CHECKS TO RUN YOURSELF"))
    (is (str/includes? (:prompt b) "At least 3 evidence"))))

(deftest parse-verdict-reads-the-token-only-on-its-own-line
  (is (= :pass (:verdict (pv/parse-verdict "VERDICT: PASS\n"))))
  (is (= :veto (:verdict (pv/parse-verdict "verdict: veto\n"))))
  (is (= :unreadable (:verdict (pv/parse-verdict "looks fine to me, ship it"))))
  (testing "a verdict buried in prose on the same line is not a verdict"
    (is (= :unreadable (:verdict (pv/parse-verdict "I think VERDICT: PASS but whatever"))))))

(deftest evidence-lines-carry-file-line-and-command
  (let [p (pv/parse-verdict (str/join "\n"
                                ["VERDICT: VETO"
                                 "EVIDENCE: src/bb_agent/repl.clj:203 -> no load gate"
                                 "$ bb test-roster -> never-run: 1"]))]
    (is (= :veto (:verdict p)))
    (is (= 2 (count (:evidence p))))
    (is (= "src/bb_agent/repl.clj" (:file (first (:evidence p)))))
    (is (= 203 (:line (first (:evidence p)))))
    (is (str/starts-with? (:command (second (:evidence p))) "bb test-roster"))))

(deftest veto-gate-blocks-on-veto-and-on-silence
  (is (= :veto (:verdict (pv/veto-gate (pv/parse-verdict "VERDICT: VETO\nsrc/x.clj:3 -> wrong")))))
  (is (= :veto (:verdict (pv/veto-gate {:verdict :unreadable :evidence [] :detail "no token"}))))
  (testing "a PASS with no evidence is a shrug, and a shrug does not clear a gate"
    (let [g (pv/veto-gate (pv/parse-verdict "VERDICT: PASS\n"))]
      (is (= :veto (:verdict g)))
      (is (str/includes? (:detail g) "unevidenced PASS"))))
  (let [g (pv/veto-gate (pv/parse-verdict "VERDICT: PASS\nsrc/x.clj:1 -> checked"))]
    (is (= :pass (:verdict g)))
    (is (= :review (:gate g)))))

(deftest review-verdict-participates-in-the-commit-gate
  (let [review (pv/parse-verdict "VERDICT: PASS\ntest/bb_agent/commit_gate_test.clj:12 -> red first")
      v (cg/verdict {:message "memo: describe the veto seam"
                       :beads {}
                       :roster {:status :read :root "/r" :never-run [] :ghost []
                                 :run-but-not-required []}
                       :runner-text "(ns a)"
                       :review review})]
    (is (= :PASS (:verdict v))))
  (let [review (pv/parse-verdict "VERDICT: VETO\nsrc/bb_agent/commit_gate.clj:9 -> no red proof")
      v (cg/verdict {:message "memo: describe the veto seam"
                       :beads {}
                       :roster {:status :read :root "/r" :never-run [] :ghost []
                                 :run-but-not-required []}
                       :runner-text "(ns a)"
                       :review review})]
    (is (= :VETO (:verdict v)))
    (is (= "src/bb_agent/commit_gate.clj" (:file (first (:evidence v)))))))
