(ns bb-agent.flow-orb-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [bb-agent.flow-orb :as orb]))

(deftest every-state-is-fully-wired
  "Absence gate: a state that gains a glyph but loses its beats or its ring
   renders a blank row, or throws, on a live card. Catch it here, not there."
  (doseq [s orb/states]
    (testing (str "state " s)
      (is (seq (orb/beats-for s)) "has a beat pool")
      (is (string? (orb/sprite-line s 0)) "has a sprite line")
      (is (string? (orb/sprite-block s 0)) "has a sprite block"))))

(deftest tool-names-map-to-a-declared-state
  (doseq [t (orb/mapped-tools)]
    (is (orb/states (orb/phase-of t)) (str t " -> a declared state"))))

(deftest reactions-stay-coarse-by-design
  "react-phase! calls Telegram on every glyph CHANGE, so the reaction alphabet
   must not widen past the original set. The nine-state vocabulary is allowed
   to enrich the CARD, not the traffic."
  (is (every? #(contains? #{nil "👀" "⚡" "🧪" "🎨" "🔥" "💥"}
                          (orb/reaction-glyph % :running))
              (orb/mapped-tools)))
  (is (= "🔥" (orb/reaction-glyph "read_file" :settled-ok)))
  (is (= "💥" (orb/reaction-glyph "read_file" :failed))))

(deftest unknown-tools-degrade-loudly-not-silently
  (is (nil? (orb/phase-of "totally_new_tool")))
  (is (re-find #"totally_new_tool" (first (orb/beats-for :nonexistent "totally_new_tool"))))
  (is (= "⚙️" (orb/row-glyph "totally_new_tool" :running))))

(deftest sprite-block-is-compact-and-monospace
  "Four single-char glyphs per ring keeps a block 2/3/2 wide — nine chars plus
   two newlines, well inside the card's char budget."
  (let [b (orb/sprite-block :searching 0)]
    (is (= [2 3 2] (map count (str/split-lines b))))
    (is (= 9 (count b)))))

(deftest sprite-frames-loop-rather-than-drift
  "A four-glyph ring means frame 0 and frame 4 must agree, and every non-idle
   state must actually move between frames."
  (doseq [s orb/states]
    (is (= (orb/sprite-line s 0) (orb/sprite-line s 4)) (str s " loops"))
    (when (not= :idle s)
      (is (not= (orb/sprite-line s 0) (orb/sprite-line s 1)) (str s " animates")))))

(deftest row-glyphs-are-never-blank
  (doseq [t (orb/mapped-tools)]
    (is (seq (orb/row-glyph t :running)) (str t " running row has a glyph"))))
