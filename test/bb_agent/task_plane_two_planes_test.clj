(ns bb-agent.task-plane-two-planes-test
  "Guard: the task-plane text the harness injects on every turn must name BOTH
   planes — the `beads` tool and the `plan` tool with its live Telegram
   checklist card. Owner directive 2026-12-29: sessions were not invoking plan
   cards because the injected block advertised beads alone, so nothing in a
   turn's guaranteed-visibility path ever pointed at `plan`. Absence-gated:
   drop the lines naming the plan tool and a test here goes red."
  (:require [babashka.fs :as fs]
            [bb-agent.beads-context :as beads-ctx]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private nl (char 10))

(defn- names-both-planes?
  "True only when the text names both tools AND what each one gives the owner:
   a witness for beads, a checklist card for plan."
  [s]
  (let [s (str s)]
    (every? #(str/includes? s %) ["`beads`" "witness" "`plan`" "checklist card"])))

(defn- without-plan
  "Absence-gate scalpel: drop every line that names the `plan` tool."
  [s]
  (->> (str/split-lines (str s))
       (remove #(str/includes? % "`plan`"))
       (str/join nl)))

(deftest plane-rule-names-both-planes
  (testing "the injected clause names beads and plan, not beads alone"
    (is (names-both-planes? beads-ctx/plane-rule))
    (is (not (names-both-planes? (without-plan beads-ctx/plane-rule)))
        "absence gate: dropping the plan clause breaks the predicate")))

(deftest task-plane-block-carries-the-rule-verbatim
  (testing "the harness block embeds the whole clause rather than a paraphrase"
    (let [root (fs/create-temp-dir {:prefix "task-plane-guard-"})]
      (try
        (fs/create-dirs (fs/path root ".beads"))
        (spit (str (fs/path root ".beads" "tasks.edn")) "{:beads {}}")
        (let [blk (beads-ctx/task-plane-block (str root))]
          (is (string? blk) "a repo holding a beads store gets a block")
          (is (str/starts-with? (str blk) "## TASK PLANE (harness)"))
          (is (str/includes? (str blk) beads-ctx/plane-rule))
          (is (names-both-planes? blk))
          (is (not (names-both-planes? (without-plan blk)))
              "absence gate: the block minus plan lines names one plane only"))
        (finally (fs/delete-tree root))))))

(deftest task-plane-block-stays-silent-without-a-store
  (testing "no store and no cwd means no block and no added prompt cost"
    (is (nil? (beads-ctx/task-plane-block nil)))
    (is (nil? (beads-ctx/task-plane-block "")))
    (let [root (fs/create-temp-dir {:prefix "task-plane-empty-"})]
      (try (is (nil? (beads-ctx/task-plane-block (str root))))
           (finally (fs/delete-tree root))))))

(deftest owner-brain-rule-names-both-planes-and-the-mechanism
  (testing "20-owner.md TASK PLANE names both planes and points at the seam"
    (let [p (fs/path (System/getenv "HOME") "theseus" "brain" "20-owner.md")]
      (when (fs/exists? p)
        (let [lines (str/split-lines (slurp (str p)))
              a (first (keep-indexed (fn [i l] (when (str/starts-with? l "## TASK PLANE") i))
                                     lines))
              body (when (some? a)
                     (->> (drop (inc a) lines)
                          (take-while #(not (str/starts-with? % "## ")))
                          (str/join nl)))]
          (is (string? body) "20-owner.md carries a TASK PLANE section")
          (is (names-both-planes? body))
          (is (str/includes? (str body) "bb-agent.beads-context/plane-rule")
              "the rule must name the mechanism, not only itself")
          (is (not (names-both-planes? (without-plan body)))
              "absence gate: the owner rule minus plan lines is one-plane"))))))
