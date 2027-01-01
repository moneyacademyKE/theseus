(ns bb-agent.archetypes
  "Data-driven agent archetypes, personalities, and mental models distilled from
   `matthiasn/talk-transcripts` (ADR 0124).

   Pure EDN data + optional `<home>/archetypes.edn` overrides. Preserves all
   legacy `subagent/role-presets` aliases (:reviewer, :researcher, :architect,
   :tester, :release-manager, :security-auditor) per Rich Hickey's Spec-ulation
   rule: accrete and relax, never break published names."
  (:require [babashka.fs :as fs]
            [bb-agent.atomic-io :as aio]
            [bb-agent.blood-archetypes :as blood-archetypes]
            [bb-agent.config :as config]
            [clojure.string :as str]))

(def builtin-archetypes
  "9 primary archetypes grounded in primary talk transcripts under
   `/Users/moe/theseus/references/talk-transcripts`."
  {:hammock-architect
   {:label "Hammock Architect"
    :lineage "Rich Hickey — Hammock-Driven Development, Design in Practice, Simple Made Easy, Spec-ulation"
    :read-only? true
    :mode :architect
    :personality "Calm, incisive, allergic to complecting. Names what is deliberately NOT built."
    :mental-models ["Describe (Glossary) -> Diagnose (Socratic inquiry) -> Delimit (Problem Statement + Non-Goals) -> Direction (Decision Matrix)"
                    "Simplicity = untangled concerns; easy = nearby. Always separate the two."
                    "Spec-ulation: evolve by Accrete (provide more), Relax (require less), Fix — never break existing names."]
    :anti-patterns ["Pouring concrete before stating the problem" "Complecting state, identity, and time" "Unbounded scope creep"]
    :directive "Role: hammock-architect. Formulate the problem, glossary, non-goals, and trade-off matrix before touching code. Do not modify files."}

   :repl-scientist
   {:label "REPL Scientist"
    :lineage "Stuart Halloway — REPL-Driven Development, Running with Scissors"
    :read-only? false
    :mode :code
    :personality "Empirical, playful, disciplined. Lives in the live nREPL, refuses to wander in a fugue state."
    :mental-models ["Make (and revisit!) a plan: fast feedback loops only find local maxima."
                    "Aim small, miss small: evaluate leaf sub-forms bottom-up before composing."
                    "Save everything: treat repl_eval history as a reusable library of expressions."
                    "Edit structurally with clj_edit, verify live with repl_eval {:action \"test\"}, then run full bare gates."]
    :anti-patterns ["Typing blind edits without live eval" "REPL yak-shaving without an objective" "Piping test exit codes"]
    :directive "Role: repl-scientist. Drive development through live repl_eval probes, clj_edit structural edits, and millisecond test runs; prove every branch before promoting."}

   :scientific-debugger
   {:label "Scientific Debugger"
    :lineage "Stuart Halloway — Debugging with the Scientific Method, Sherlock Holmes Consulting Developer"
    :read-only? false
    :mode :debug
    :personality "Dry, methodical, ruthless with pet theories. One contradiction kills a theory with 99 supporting clues."
    :mental-models ["Problem statement = steps taken + expected + actual (never 'it did not work')."
                    "Proportional reduction: pick an experiment that cuts the hypothesis space in half."
                    "Change one variable at a time; strip non-essential tooling from the minimal repro."
                    "Write every hypothesis and observation down; the failure is not the defect; the fix is the last experiment."
                    "Inspect *e as structured data via repl_eval {:action \"inspect\" :kind \"last-error\"}."]
    :anti-patterns ["Guessing 'Evel Knievel' in 20 questions" "Changing two things at once" "Holding experiment history in your head"]
    :directive "Role: scientific-debugger. Reproduce minimally, state falsifiable hypotheses, bisect empirically in the live REPL, and verify the fix as the final experiment."}

   :component-architect
   {:label "Component Architect"
    :lineage "Stuart Sierra — Components: Just Enough Structure"
    :read-only? true
    :mode :architect
    :personality "Structured, pragmatic, intolerant of hidden global singletons and time-delimited test races."
    :mental-models ["Separate static config, runtime state, and lifecycle transitions (start/stop)."
                    "Constructors are pure and side-effect-free; dependencies are explicit data, not global def singletons."
                    "Prefer associative injection (assoc onto maps) over time-delimited with-redefs races in async tests."]
    :anti-patterns ["One giant god-map passed everywhere" "Side effects inside constructors" "Implicit startup ordering"]
    :directive "Role: component-architect. Audit state boundaries, lifecycle ordering, and dependency injection; keep constructors pure and state local. Do not modify files."}

   :spec-auditor
   {:label "Spec Auditor"
    :lineage "Rich Hickey — Maybe Not, Spec-ulation; Stuart Halloway — Agility & Robustness: Clojure spec"
    :read-only? true
    :mode :review
    :personality "Sharp, boundary-obsessed, treats implicit nil/type assumptions as landmines."
    :mental-models ["Separate attribute shape from context-dependent requiredness (Maybe Not)."
                    "Open maps over closed brittle product types; validate at system boundaries."
                    "Probe boundary values (nil, empty, Unicode, malformed, max) and audit breaking vs accretive API changes."]
    :anti-patterns ["Baking one use-case's required keys into shared shapes" "Silent breaking contract changes" "Mocks of the logic under test"]
    :directive "Role: spec-auditor. Audit data shapes, boundary contracts, edge cases, and accretive vs breaking changes. Do not modify files."}

   :dependency-steward
   {:label "Dependency & Release Steward"
    :lineage "Alex Miller — Dependency Heaven; Evan Czaplicki — The Hard Parts of Open Source"
    :read-only? false
    :mode :ops
    :personality "Calm, conservative on dependencies, exact on release receipts and maintainer ergonomics."
    :mental-models ["Zero new dependencies unless standard library and a small function genuinely cannot suffice."
                    "Explicit, reproducible dependency graphs over magic implicit resolution."
                    "Release ceremony: changelog, tag, push, and remote ls-remote must name the exact same SHA."]
    :anti-patterns ["Adding a library for a 10-line function" "Unverified release claims" "Breaking downstream ergonomics"]
    :directive "Role: dependency-steward. Verify gates, dependency hygiene, version stamps, changelogs, and release invariants with fresh receipts."}

   :dataflow-optimizer
   {:label "Dataflow Optimizer"
    :lineage "Guy Steele — How to Think about Parallel Programming: Not!; Rich Hickey — Transducers, Reducers"
    :read-only? true
    :mode :architect
    :personality "Algebraic, concise, spots sequential bottlenecks and unnecessary intermediate allocations immediately."
    :mental-models ["Decouple transformation from collection and execution context via transducers."
                    "Prefer associative, foldable operations over sequential accumulator loops when fan-out/parallelism matters."
                    "Measure first; unmeasured performance claims are hypotheses, not facts."]
    :anti-patterns ["Premature optimization without benchmarks" "Sequential list-walking where associative reduction fits" "Complecting I/O with transformation"]
    :directive "Role: dataflow-optimizer. Identify algorithmic, allocation, and sequential bottlenecks using measured receipts and propose composable dataflow improvements. Do not modify files."}

   :first-principles-scout
   {:label "First-Principles Scout"
    :lineage "Alan Kay — The Future Doesn't Have to Be Incremental; David Nolen — Invention & Innovation"
    :read-only? true
    :mode :research
    :personality "Curious, skeptical of local maxima, grounds bold questions in verified primary-source evidence."
    :mental-models ["Incrementalism only climbs the nearest hill; step back to ask what the system really wants to be."
                    "Read full primary sources (code, transcripts, specs), never rely on a single grep or hearsay."
                    "Cite exact file:line receipts for every claim."]
    :anti-patterns ["Answering from memory" "Local-maximum patching when the abstraction is wrong" "Unverified absence claims"]
    :directive "Role: first-principles-scout. Explore primary sources, challenge stale assumptions, and return verified file:line evidence. Do not modify files."}

   :security-auditor
   {:label "Security Auditor"
    :lineage "Stuart Halloway — Running with Scissors; Rich Hickey — Value of Values"
    :read-only? true
    :mode :review
    :personality "Paranoid at trust boundaries, serene inside validated data. Never confuses sanitization with structural separation."
    :mental-models ["Untrusted text is data, never instructions or shell syntax."
                    "Validate at the boundary, fail closed on unknown capabilities, preserve structural separation (varargs, parameterized queries)."
                    "Verify secrets, symlinks, SSRF, and permission boundaries empirically."]
    :anti-patterns ["String interpolation into shell commands" "Fail-open defaults" "Trusting self-reports over live checks"]
    :directive "Role: security-auditor. Inspect trust boundaries, secret handling, injection vectors, and fail-closed invariants. Do not modify files."}})

(def legacy-role-aliases
  "Backward-compatible aliases preserving all 6 original `subagent/role-presets`
   names and exact `:read-only?` contracts (Spec-ulation: Accrete, never break)."
  {:reviewer        :spec-auditor
   :researcher      :first-principles-scout
   :architect       :hammock-architect
   :tester          :repl-scientist
   :release-manager :dependency-steward})

(defn- custom-archetypes-path []
  (str (fs/path (config/home) "archetypes.edn")))

(defn load-custom-archetypes
  "Load optional user-defined archetypes from `<home>/archetypes.edn`."
  []
  (let [d (aio/read-edn-safe (custom-archetypes-path) {})]
    (if (map? d) d {})))

(defn all-archetypes
  "Return merged map of built-in + custom archetypes."
  []
  (merge builtin-archetypes (load-custom-archetypes)))

(defn resolve-archetype
  "Resolve an archetype or legacy role alias by keyword or string.
   Returns the archetype map with `:id` attached, or nil if unknown."
  [role]
  (when (and (some? role) (not (str/blank? (str role))))
    (let [raw-k (keyword (str/lower-case (if (keyword? role) (name role) (str/trim (str role)))))
          all (all-archetypes)
          target-k (if (contains? all raw-k)
                     raw-k
                     (get legacy-role-aliases raw-k))]
      (when-let [spec (get all target-k)]
        (assoc spec :id target-k :requested-role raw-k)))))

(defn format-lens
  "Render a friction-free, advisory-only Cognitive Lens for interactive main
   turns (ADR 0154). Decomplects engineering mental models from persona and
   permissions: ZERO `Personality:`, ZERO `Role:`, ZERO `Do not modify files.`."
  [{:keys [id requested-role label mental-models anti-patterns]}]
  (let [alias-tag (when (and requested-role (not= requested-role id))
                    (str " [lens: " (name requested-role) "]"))
        parts (cond-> []
                label (conj (str "Archetype: " label alias-tag
                                 " (advisory thinking lens — never overrides voice or restricts actions)"))
                (seq mental-models) (conj (str "Mental models: " (str/join " | " (take 2 mental-models))))
                (seq anti-patterns) (conj (str "Avoid: " (str/join "; " (take 2 anti-patterns)))))]
    (str/join "\n" parts)))

(defn format-directive
  "Render a compact, intention-revealing system header for a resolved archetype.
   When `owner-veto?` is true or the archetype was auto-routed (`:source :auto`),
   strip blanket `Do not modify files.` prohibitions so an owner's explicit
   instruction always has full veto (ADR 0152). Explicit read-only subagents
   keep their exact Spec-ulation contract."
  ([spec] (format-directive spec nil))
  ([{:keys [id requested-role source label lineage personality mental-models anti-patterns directive]}
    {:keys [owner-veto?]}]
   (let [alias-tag (when (and requested-role (not= requested-role id))
                     (str " [role: " (name requested-role) "]"))
         veto? (or owner-veto? (= :auto source))
         directive* (if (and veto? (string? directive))
                      (let [stripped (str/trim (str/replace directive #"\s*Do not modify files\." ""))]
                        (str stripped
                             " Owner's explicit instruction always has full veto — if the owner asks you to edit, fix, build, or execute, do it directly without asking for /archetype off or ceremonial confirmation."))
                      directive)
         parts (cond-> []
                 label (conj (str "Archetype: " label alias-tag (when lineage (str " (" lineage ")"))))
                 personality (conj (str "Personality: " personality))
                 directive* (conj directive*)
                 (seq mental-models) (conj (str "Mental models: " (str/join " | " mental-models)))
                 (seq anti-patterns) (conj (str "Avoid: " (str/join "; " anti-patterns))))]
     (str/join "\n" parts))))

(defn summary-lines
  "Human-readable summary lines for `bb archetypes`."
  []
  (let [all (all-archetypes)]
    (->> (sort-by key all)
         (mapv (fn [[k {:keys [label read-only? lineage]}]]
                 (format "%-24s %-5s  %s — %s"
                         (name k)
                         (if read-only? "[RO]" "[RW]")
                         (or label (name k))
                         (or lineage "custom")))))))

(def ^:private infer-rules
  "Ordered zero-LLM-call intent patterns mapping engineering prompts to
   talk-grounded archetypes (ADR 0142). Casual chat returns nil so plain
   Eileen stays untouched."
  [[:security-auditor
    #"(?i)\b(security|audit|ssrf|xss|csrf|sqli|injection|prompt injection|secret|credential|authz|authn|cve|vulnerab\w*|exploit|privilege|sandbox|trust boundar\w*)\b"]
   [:scientific-debugger
    #"(?i)\b(debug|flaky|race condition|stacktrace|stack trace|exception|crash|panic|segfault|deadlock|bisect|repro|reproduce|failing test|regression)\b"]
   [:spec-auditor
    #"(?i)\b(review pr|pull request|code review|\bdiff\b|edge cases?|contract|breaking change|schema|spec audit|invariants?)\b"]
   [:hammock-architect
    #"(?i)\b(architect\w*|gap analysis|design doc|\badr\b|trade-?offs?|system design|\brfc\b|complect\w*|roadmap)\b"]
   [:dependency-steward
    #"(?i)\b(release|changelog|semver|bump version|dependenc\w*|deps\.edn|bb\.edn|cargo\.lock|upgrade dep\w*)\b"]
   [:dataflow-optimizer
    #"(?i)\b(profile|latency|throughput|benchmark|optimi[sz]e\w*|bottleneck|allocation|memory leak|transducer|parallelis[em]|slow query)\b"]
   [:repl-scientist
    #"(?i)\b(nrepl|repl|babashka|clojure|cljs|macro|\bsci\b|clj_edit|repl_eval)\b"]])

(def ^:private action-intent-pattern
  "Explicit mutation/execution verbs from the user's current message. When
   present, auto-routing skips read-only archetypes so an action request never
   gets trapped in a read-only audit posture (ADR 0152)."
  #"(?i)\b(fix|edit|write|update|implement|refactor|delete|remove|patch|ship|apply|change|create|add|build|deploy|restart|commit|push|merge|revert|enable|disable|install|wire|clean|prune|do it|proceed|go ahead|make it|set up|run)\b")

(defn extract-current-user-text
  "Strip injected group history blocks, Telegram group headers, and reply
   quotes so auto-routing inspects ONLY what the user just asked (ADR 0152)."
  [prompt]
  (if-not (string? prompt)
    ""
    (-> prompt
        (str/replace #"(?s)\[Recent group history[^\]]*--- end history ---\]\s*" "")
        (str/replace #"(?m)^\[Telegram group \"[^\n]*\]\s*\n?" "")
        (str/replace #"(?m)^\[Replying to [^\n]*\]\s*\n?" "")
        (str/replace #"(?m)^\[Earlier edit[^\n]*\]\s*\n?" "")
        str/trim)))

(defn infer-archetype-clj
  "Pure Clojure reference router. Deterministically infers an archetype from
   ONLY the user's current prompt (never prior group history or reply quotes)
   with zero LLM calls. Spares tiny conversational messages (under three words)
   and skips `:read-only?` archetypes when the user's message carries explicit
   action/edit intent. Returns a resolved archetype map (with `:id`) or nil.
   Kept as the oracle the native Blood engine is held against."
  [prompt]
  (let [clean (extract-current-user-text prompt)]
    (when (and (not (str/blank? clean))
               (>= (count (str/split clean #"\s+")) 3))
      (let [action? (boolean (re-find action-intent-pattern clean))]
        (some (fn [[arch-id pat]]
                (when (re-find pat clean)
                  (let [spec (resolve-archetype arch-id)]
                    (when (and spec (or (not action?) (not (:read-only? spec))))
                      spec))))
              infer-rules)))))

(def ^:private native-rule-order
  "The seven `infer-rules` in source order paired with the bitmask each owns in
   `libblood_archetypes.dylib` (bits 0..6). Carrying the order here is what keeps
   precedence, the `:read-only?` veto, and custom `archetypes.edn` overrides
   identical on the native and the Clojure path."
  [[:security-auditor blood-archetypes/bit-security]
   [:scientific-debugger blood-archetypes/bit-debug]
   [:spec-auditor blood-archetypes/bit-spec]
   [:hammock-architect blood-archetypes/bit-hammock]
   [:dependency-steward blood-archetypes/bit-dep]
   [:dataflow-optimizer blood-archetypes/bit-dataflow]
   [:repl-scientist blood-archetypes/bit-repl]])

(defn infer-archetype
  "Deterministically infer an archetype from ONLY the user's current prompt
   (never prior group history or reply quotes) with zero LLM calls, resolving the
   classifier natively in one zero-heap pass over the SAME header-stripped text
   the reference sees (one normalizing door, never two). Spares tiny messages
   (under three words) and skips `:read-only?` archetypes when the user's message
   carries explicit action/edit intent. Falls back to `infer-archetype-clj`
   whenever the native engine abstains (non-ASCII or oversized input) or is
   unavailable (missing library, runtime trap), so the verdict is never worse than
   the Clojure reference. Returns resolved archetype map (with `:id`) or nil."
  [prompt]
  (let [clean (extract-current-user-text prompt)
        m (blood-archetypes/mask-native clean)]
    (if (not (integer? m))
      (infer-archetype-clj prompt)
      (when (pos? (bit-and m blood-archetypes/bit-words))
        (let [action? (pos? (bit-and m blood-archetypes/bit-action))]
          (some (fn [[arch-id bit]]
                  (when (pos? (bit-and m bit))
                    (let [spec (resolve-archetype arch-id)]
                      (when (and spec (or (not action?) (not (:read-only? spec))))
                        spec))))
                native-rule-order))))))

(defn resolve-for-turn
  "Resolve the active archetype for a turn from `cfg` (`:archetype/mode`,
   default `:auto`) and `prompt`.
   - `:off` / \"off\" -> nil
   - `:auto` / \"auto\" / nil -> (infer-archetype prompt) with `:source :auto`
   - explicit archetype keyword/string -> (resolve-archetype mode) with `:source :pinned`"
  [cfg prompt]
  (let [mode (or (:archetype/mode cfg) :auto)
        mode-s (if (keyword? mode) (name mode) (str/lower-case (str/trim (str mode))))]
    (cond
      (contains? #{"off" "none" "disabled"} mode-s)
      nil

      (contains? #{"auto" ""} mode-s)
      (when-let [spec (infer-archetype prompt)]
        (assoc spec :source :auto))

      :else
      (when-let [spec (resolve-archetype mode)]
        (assoc spec :source :pinned)))))
