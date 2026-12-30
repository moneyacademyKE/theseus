(ns bb-agent.flow-orb
  "The one canonical table behind the Telegram Flow Card's live state.

   Before this namespace three call sites (`status-icon`, `phase-emoji`,
   `phase-line`) hand-rolled the same tool-name `cond`, so adding a state
   meant three coordinated edits and every drift was silent. One map, read by
   all three. Named for the nine in-flight `thinking-orbs` states
   (libraries.dev/orbs), whose *vocabulary* we adopt -- the React component
   cannot render in Telegram message HTML and nothing here depends on it.

   Two deliberate asymmetries:
   - `reaction-glyph` collapses nine states back to the old coarse alphabet.
     `react-phase!` calls Telegram on every glyph CHANGE, so a wider reaction
     set buys API traffic, not signal.
   - `row-glyph` uses all nine, because a card row costs nothing to vary.

   `sprite-*` is the ASCII port: a ring of four glyphs per state, with a
   rotating window producing frames. Every glyph is a single BMP char, so a
   block stays rectangular in a monospace run. Pure data and pure functions:
   no IO, no clock, no Telegram.

   The frame IS WIRED: `telegram-delight/phase-line` leads the live card header
   with `sprite-line`, framed by ENTRY COUNT. Deliberately not built: a
   wall-clock or edit-count frame (either one makes the payload differ on its
   own, which defeats the `:last-sent-html` dedup gate in `telegram-flow` and
   converts one quiet turn into an edit flood), and a per-state frame table
   (nine 4-glyph rings plus `mod` is the same information)."
  (:require [clojure.string :as str]))

(def states
  "The nine in-flight states plus the two the card wears when idle or tripped."
  #{:listening :searching :connecting :working :weaving :solving
    :composing :shaping :breathing :idle :tripped})

(def ^:private tool->phase
  {"read_file"       :searching
   "list_files"      :searching
   "search"          :searching
   "web_search"      :searching
   "browser_read"    :searching
   "discover_tools"  :searching
   "memory"          :searching
   "session_search"  :searching
   "episodic_memory" :searching
   "repo_map"        :connecting
   "query_graph"     :connecting
   "shell"           :working
   "bb_eval"         :working
   "run_workflow"    :weaving
   "codemode"        :weaving
   "workflow"        :weaving
   "repl_eval"       :solving
   "self-heal"       :solving
   "fallback"        :solving
   "progress-guard"  :solving
   "pacing"          :breathing
   "write_file"      :composing
   "edit_file"       :composing
   "clj_edit"        :composing
   "hashline_edit"   :composing
   "patch_file"      :composing
   "plan"            :shaping
   "beads_task"      :shaping
   "escalate"        :shaping
   "generate_image"  :shaping

   ;; Measured against `bb-agent.tools/definitions` (46 advertised tools): the
   ;; table above stopped at 30 rows, so every tool added after it rendered as
   ;; the generic ⚙️ "Tinkering with X…" and the card went grey for whole turns.
   ;; A new tool must be given a row -- `every-registered-tool-wears-an-orb`
   ;; fails the build when one is advertised without one.
   ;; reading / inspecting
   "git_status"         :searching
   "git_log"            :searching
   "git_diff"           :searching
   "read_session_turns" :searching
   "blood_file_search"  :searching
   "blood_brain_search" :searching
   "blood_session_scan" :searching
   "blood_usage_stats"  :searching
   "blood_coords"       :searching
   ;; wiring to something else: a peer agent, a job that has to be read back
   "a2a_task"      :connecting
   "blood_unison"  :working
   "job_output"    :working
   "blood_shell_lexer" :working
   ;; process control: something is being stopped or worked out
   "job_kill"           :solving
   "blood_unison_repl"  :solving
   ;; batch and delegation: many hops in one call
   "run_recipe"     :weaving
   "spawn_subagent" :weaving
   ;; producing an artefact that leaves the machine
   "telegram_media"   :composing
   "telegram_send_file" :composing
   "web_send_file"      :composing
   "tg_userbot"         :composing
   "blackboard_ops"     :composing
   ;; shaping the plan, the capability set, or the look
   "beads"         :shaping
   "blood_bankai"  :shaping
   "skill_manage"  :shaping
   "taste_profile" :shaping
   ;; holding the wire open for the next message: the poll loop is the one thing
   ;; that genuinely IS the listening state, which the table previously had no
   ;; way to reach
   "telegram_poll" :listening})

(defn phase-of
  "Tool name -> orb state, or nil for an unmapped tool. Callers fall through to
   `beats-for`'s arity-2 form so an unknown tool still names itself on the card
   instead of rendering as a generic shrug."
  [tool-name]
  (get tool->phase tool-name))

(defn mapped-tools
  "Every tool name the canonical table knows. Public so tests and callers can
   enumerate the alphabet without dereferencing a private var, which Babashka
   will not do."
  []
  (keys tool->phase))

(def ^:private beats
  {:idle       ["Lighting the boiler…"]
   :listening  ["All ears — waiting on the wire…"
                "Holding the line open…"
                "Tuned to the input dial…"]
   :searching  ["Dusting for prints"
                "Flipping through the floorboards"
                "Holding the magnifying glass steady"
                "Tracing the paper trail"
                "Rummaging through the archives…"]
   :connecting ["Tracing the wiring diagram…"
                "Mapping the blast radius…"
                "Following the call-graph breadcrumbs…"]
   :working    ["Kicking the tires — watching for sparks…"
                "Spinning up the test bench…"
                "Poking the live wire for receipts…"
                "Checking if the bolts hold…"]
   :weaving    ["Spinning the batch loom…"
                "Folding a dozen hops into one…"
                "Running the compound jig…"]
   :solving    ["Turning the problem over twice…"
                "Trying the other key in the lock…"
                "Taping the wing back on mid-flight…"
                "Pulling the handbrake — wrapping up cleanly…"]
   :composing  ["Scalpel out — rewiring the innards…"
                "Soldering the clean seam…"
                "Trimming the dead weight…"
                "Threading the new wire through…"]
   :shaping    ["Redrawing the heist map…"
                "Checking the heist board…"
                "Calling in the heavier brain…"
                "Brewing pixels in the darkroom…"]
   :breathing  ["Steady breath, waiting out the meter…"
                "Idling warm, ready to pick up…"
                "Checking the compass — pacing to finish…"]
   :tripped    ["Tripped a wire — sniffing the smoke…"
                "Hit a snag — checking the scorch marks…"
                "Sparks flew — lining up the fix…"]})

(defn beats-for
  "Beat pool for a state. Arity 2 keeps the tool name in the fallback pool."
  ([phase] (beats-for phase nil))
  ([phase tool-name]
   (or (get beats phase)
       [(str "Tinkering with " (or tool-name "the unknown") "…")])))

(def ^:private row-glyphs
  {:listening  "🎧"
   :searching  "🔍"
   :connecting "🔗"
   :working    "⚙️"
   :weaving    "🧵"
   :solving    "🧩"
   :composing  "✍️"
   :shaping    "🗺️"
   :breathing  "🌬️"
   :idle       "🌑"
   :tripped    "💥"})

(defn row-glyph
  "Marker for a card row: a settled row states the verdict, a running row wears
   its orb state. Arity 1 is the old status-only contract."
  ([status] (row-glyph nil status))
  ([tool-name status]
   (case status
     :ok "✅"
     :failed "❌"
     (get row-glyphs (or (phase-of tool-name) :working) "⚙️"))))

(def ^:private phase-reactions
  {:searching  "👀"
   :connecting "👀"
   :composing  "⚡"
   :working    "🧪"
   :weaving    "🧪"})

(def ^:private tool-reactions
  "Tools whose reaction glyph was bespoke before this namespace existed."
  {"generate_image" "🎨"})

(defn reaction-glyph
  "Tool name + status -> the coarse glyph `react-phase!` posts. nil means
   `react-phase!` sends nothing at all, which is the old behaviour."
  [tool-name status]
  (case status
    :settled-ok "🔥"
    :settled-fail "💥"
    :failed "💥"
    (or (get tool-reactions tool-name)
        (get phase-reactions (phase-of tool-name)))))

(def composing-tools
  "Set form, so `(some orb/composing-tools tools)` stays valid as a predicate."
  #{"write_file" "edit_file" "clj_edit" "hashline_edit" "patch_file"})

(def ^:private ring
  "One ring of four glyphs per state, ordered N E S W. A rotating 4-window over
   the ring yields frames, so nine states cost nine 4-glyph vectors rather than
   a frame table. All single BMP chars: no variation selectors, so a block keeps
   rectangular width in a monospace run."
  {:idle       ["·" "·" "·" "·"]
   :listening  ["◦" "○" "●" "○"]
   :searching  ["·" "◦" "●" "◦"]
   :connecting ["·" "∴" "∵" "◦"]
   :working    ["◦" "●" "◦" "·"]
   :weaving    ["╱" "╲" "╱" "╳"]
   :solving    ["▚" "▞" "▚" "▞"]
   :composing  ["─" "═" "─" "╌"]
   :shaping    ["○" "△" "□" "◇"]
   :breathing  ["·" "○" "◌" "○"]
   :tripped    ["✳" "·" "✳" "·"]})

(defn- ring-for [phase] (get ring phase (:idle ring)))

(defn- glyph-at [r idx k]
  (nth r (mod (+ (long idx) k) (count r))))

(defn sprite-line
  "One text line of the orb, rotated by frame index. Nine chars — light enough
   to ride an existing card edit with no <pre> block and no budget problem."
  [phase idx]
  (let [r (ring-for phase)]
    (str "(" (glyph-at r idx 0) " " (glyph-at r idx 1) " "
         (glyph-at r idx 2) " " (glyph-at r idx 3) ")")))

(defn sprite-block
  "Three-line orb, ring around a fixed core, no wrapper tag. 3x3 cells minus
   corners; whether <pre> nests inside <blockquote expandable> is untested, so
   the caller decides."
  [phase idx]
  (let [r (ring-for phase)]
    (str " " (glyph-at r idx 0) "\n"
         (glyph-at r idx 3) "•" (glyph-at r idx 1) "\n"
         " " (glyph-at r idx 2))))

(defn sprite-strip
  "Frames side by side, for eyeballing cadence inside one message."
  [phase n]
  (str/join "  " (map #(sprite-line phase %) (range n))))

(defn contact-sheet
  "Every state, one strip each."
  ([] (contact-sheet 4))
  ([n]
   (str/join "\n"
             (for [p (sort-by name states)]
               (format "%-10s %s" (name p) (sprite-strip p n))))))

(comment
  ;; Frame source, as wired: ENTRY COUNT, passed by `telegram-delight/phase-line`
  ;;   (orb/sprite-line phase (count entries))
  ;; NEVER wall-clock, and NEVER :edit-count. A frame that changes the payload on
  ;; its own defeats the :last-sent-html dedup gate, which forces an edit, which
  ;; bumps the counter, forever. That loop is a flood generator -- and a
  ;; wall-clock frame has the same effect without the counter: every tick renders
  ;; differently, so every tick edits. Entry count only moves when a real tool
  ;; call happened, and that already forced the edit: the orb animates for free.
  (contact-sheet 4))
