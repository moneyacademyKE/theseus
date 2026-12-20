(ns bb-agent.class-of-defect-rule-test
  "Owner directive 2026-12-13: the unit of repair is the class, not the instance.

   This is a PRESENCE guard, and presence guards are usually decoration. So each
   check is written as a predicate over *text*, then exercised twice: true on the
   live file, false on the same text with the clause deleted. Without that second
   assertion the test would pass on a brain file that had quietly lost the rule —
   which is exactly the failure mode it exists to catch.

   Why a guard at all: the `(name nil)` defect was fixed three times (a5c98fa,
   f49d9df, eca9112) because each pass treated the sighting as the unit. The
   rule lives in prose, so the only mechanical thing available is 'the prose is
   still there, and still says the load-bearing parts'."
  (:require [babashka.fs :as fs]
            [bb-agent.brain-verify :as bv]
            [bb-agent.config :as config]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- nws [s] (str/replace s #"\s+" " "))

(defn- repo-root
  "Walk up from the process cwd until a dir holds src/bb_agent and scripts.
   Not *file*: bb rebinds it to a temp form-init path once tests run."
  []
  (let [start (fs/path (System/getProperty "user.dir"))
        chain (take-while some? (iterate #(when % (fs/parent %)) start))]
    (some-> (first (filter #(and (fs/directory? (fs/path % "src/bb_agent"))
                                 (fs/directory? (fs/path % "scripts")))
                           chain))
            str)))

(defn- brain-file [rel] (str (fs/path (config/home) "brain" rel)))

;; --- the predicates, one per surface -------------------------------------

(def ^:private soul-obligations
  ["name the shape mechanically"
   "enumerate every sibling site"
   "fix once at the seam"
   "replay + absence-gate the guard"
   "ship the whole class in one commit"
   "name the door still open"
   "knowledge/class-of-defect-repair.md"])

(defn soul-carries-rule? [text]
  (when-let [section (re-find #"(?ms)^## Class-of-defect rule\b.*?(?=^## |\z)" text)]
    (let [t (nws section)]
      (every? #(str/includes? t %) soul-obligations))))

(defn agents-carries-rule? [text]
  (let [t (nws text)]
    (and (str/includes? t "Fix the class of defect, not the instance")
         (str/includes? t "absence-gate the new guard")
         (str/includes? t "name the door still open"))))

(defn standards-scope-exception? [text]
  (when-let [section (re-find #"(?ms)^## 5\. Change discipline\b.*?(?=^## |\z)" text)]
    (let [t (nws section)]
      (and (str/includes? t "sibling instance of the same defect is part of the request")
           (str/includes? t "nearby wart is reported rather than silently repaired")))))

(defn page-names-the-incident? [text]
  (let [t (nws text)]
    (and (str/includes? t "Owns: class-of-defect repair")
         (str/includes? t "(name nil)")
         (str/includes? t "a5c98fa")
         (str/includes? t "eca9112"))))

;; --- live files ----------------------------------------------------------
;; Live brain/ checks follow (config/home) and only run when the host brain
;; exists (isolated CI runners use an empty temp THESEUS_HOME without brain/).

(deftest soul-is-mandatory-and-complete
  (let [p (brain-file "00-soul.md")]
    (when (fs/exists? p)
      (testing "the injected soul file carries the rule with all five obligations"
        (let [text (slurp p)]
          (is (soul-carries-rule? text))
          (testing "absence gate: deleting any obligation turns the check red"
            (doseq [clause soul-obligations]
              (is (not (soul-carries-rule? (str/replace text clause "removed"))) clause))))))))

(deftest knowledge-page-owns-the-doctrine
  (let [p (brain-file "knowledge/class-of-defect-repair.md")]
    (when (fs/exists? p)
      (testing "the procedure page exists, passes the brain gate, and cites the incident"
        (let [text (slurp p)]
          (is (:ok? (bv/check-brain-write p text)) "brain-verify: H1 + Owns line")
          (is (page-names-the-incident? text))
          (testing "absence gate: dropping the Owns line fails both checks"
            (let [stripped (str/replace text #"(?m)^Owns:.*$" "")]
              (is (not (:ok? (bv/check-brain-write p stripped))))
              (is (not (page-names-the-incident? stripped))))))))))

(deftest code-standards-no-longer-contradicts-the-directive
  (let [p (brain-file "knowledge/code-standards.md")]
    (when (fs/exists? p)
      (testing "§5 keeps 'match the request' but exempts sibling instances of the same defect"
        (let [text (slurp p)]
          (is (standards-scope-exception? text))
          (testing "absence gate: removing the exception restores the contradiction"
            (is (not (standards-scope-exception?
                      (str/replace text "sibling instance of the same defect" "unrelated thing"))))))))))

(deftest repo-agents-md-carries-the-rule
  (testing "AGENTS.md is read by agents that never load brain/, so the rule must be there too"
    (let [root (repo-root)
          p (str (fs/path root "AGENTS.md"))
          text (slurp p)]
      (is (string? root) "repo root located from cwd")
      (is (fs/exists? p))
      (is (agents-carries-rule? text))
      (testing "absence gate: a file without the rule reads false"
        (is (not (agents-carries-rule?
                  (str/replace text #"Fix the class of defect, not the instance" "Fix the bug"))))))))
