(ns bb-agent.flow-orb-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [bb-agent.flow-orb :as orb]
            [bb-agent.telegram-delight :as delight]
            [bb-agent.tools :as tools]))

(defn- tool-name [d] (or (:name d) (get-in d [:function :name])))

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

(deftest every-registered-tool-wears-an-orb
  "Absence gate for the gap that made the card go grey: `definitions` advertises
   46 tools, the orb table had rows for 30, so git_*, blood_*, telegram_*,
   spawn_subagent and the rest rendered as the generic ⚙️ `Tinkering with X…`.
   A newly advertised tool must be given a state, not fall through."
  (let [names (remove nil? (distinct (map tool-name tools/definitions)))
        unmapped (remove #(orb/phase-of %) names)]
    (is (seq names) "the registry actually loaded (a silent empty list passes this gate for free)")
    (is (empty? unmapped) (str "advertised tools with no orb row: " (pr-str (sort unmapped))))))

(deftest every-declared-state-has-a-producer
  "A state nothing can reach is a dead row: `:listening` had a glyph, a ring and
   three beats but no tool mapped to it, so the card could never wear it.
   `:idle` and `:tripped` are the two states `orb-phase` produces structurally
   (no entries yet / newest entry failed) rather than from a tool name."
  (doseq [s orb/states]
    (if (contains? #{:idle :tripped} s)
      (is (= s (delight/orb-phase (case s :idle []
                                             :tripped [{:name "unmapped_tool" :status :failed}])))
          (str s " is produced by orb-phase structurally"))
      (is (some #(= s (orb/phase-of %)) (orb/mapped-tools))
          (str s " has at least one tool that reaches it")))))

(deftest orb-phase-is-derived-once-for-card-and-log
  "The header state used to be an inline `cond` inside `phase-line`, so the log
   seam could only have re-derived it -- the three-hand-rolled-`cond` shape this
   namespace was created to remove. One derivation, read by both."
  (is (= :idle (delight/orb-phase [])) "no entries is idle")
  (is (= :tripped (delight/orb-phase [{:name "shell" :status :failed}])) "a failed newest entry trips")
  (is (= :searching (delight/orb-phase [{:name "read_file" :status :ok}])) "a mapped tool reads its row")
  (is (nil? (delight/orb-phase [{:name "brand_new_tool" :status :ok}]))
      "unmapped is nil here, so each reader degrades it the way it always did:
       `phase-line` for the ring, `note-orb-transition!` for the log"))

(deftest card-header-carries-the-orb
  "The sprite existed for a full release without a single production caller:
   render a real header and require the ring to be in it."
  (let [hdr (delight/narrative-beat {:entries [{:name "shell" :status :ok}]})]
    (is (str/starts-with? hdr "(") (str "header leads with the orb: " hdr))
    (is (re-find #"\(\S \S \S \S\)" hdr) "orb is the four-glyph ring")
    (is (some #(str/includes? hdr %) (orb/beats-for :working))
        (str "and still says the beat: " hdr))))

(deftest unmapped-tools-frame-as-working-not-idle
  "An unknown tool must not look like a stopped card: it degrades to the moving
   `:working` ring, the same way `row-glyph` degrades to ⚙️."
  (let [hdr (delight/narrative-beat {:entries [{:name "brand_new_tool" :status :ok}]})]
    (is (str/starts-with? hdr (orb/sprite-line :working 1)))
    (is (str/includes? hdr "brand_new_tool"))))

(deftest orb-frame-rides-entry-count-never-a-clock
  "The card is edited in place and `do-upsert!` skips the call when the HTML
   equals what was last sent. So the frame must be a pure function of data that
   only moves when real work happened: same entries render identically, the
   four-glyph ring loops at 4, and consecutive calls still visibly move."
  (let [e {:name "shell" :status :ok}
        beat (fn [n] (delight/narrative-beat {:entries (repeat n e)}))
        h1 (beat 1)]
    (is (= h1 (beat 1)) "same entries render byte-identically (no clock in the frame)")
    (is (= (beat 1) (beat 5)) "the ring loops with its period")
    (is (not= (beat 1) (beat 2)) "and the orb visibly rotates between tool calls")))
