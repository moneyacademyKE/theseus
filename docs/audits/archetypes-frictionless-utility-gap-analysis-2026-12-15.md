# Rich Hickey Gap Analysis — Frictionless High-Utility Archetypes (`2026-12-15`)

## 1. Problem Statement & Root Complection

Live production logs (`telegram--1004253270604.edn` `#43`–`#50`) proved that Theseus's archetype system **complected three distinct concerns into one injected prompt block**:

1. **Cognitive Lens (High Utility, Zero Friction):** Talk-grounded engineering mental models & anti-patterns (Rich Hickey, Stuart Halloway, Stuart Sierra, Guy Steele, Alex Miller, Alan Kay).
2. **Persona / Voice Override (Negative Utility, Medium Friction):** `"Personality: Paranoid at trust boundaries..."` / `"Role: security-auditor."` clashing directly with Eileen's identity (`00-soul.md`).
3. **Permission / Read-Only Gate (Negative Utility on Main Turns, Severe Friction):** `"Do not modify files."` turning an advisory thinking lens into a self-imposed refusal wall that fought the owner and forced `/archetype off` ceremonies.

Even after `v1.146.0` (current-message routing + `:owner/veto?` band-aid), the underlying complection remains: `format-directive` still injects `"Role: ..."` and `"Personality: ..."` on main turns, and single-word regexes (`"security"`, `"audit"`, `"release"`, `"schema"`, `"profile"`) still fire on casual/short turns where a cognitive lens adds noise instead of signal.

---

## 2. Feature-Set Comparison Matrix

| Capability / Dimension | Option A: Status Quo (`v1.146.0`) | Option B: Subagents Only (Disable on Main Turns) | Option C: Decomplected Silent Cognitive Lens **(Recommended)** | Option D: Pre-Turn LLM Archetype Router |
|---|---|---|---|---|
| **Mental-model lift on complex main turns** | Yes (full block) | **No** (0% on main turns) | **Yes** (compact 2-line mental models + anti-patterns) | Yes |
| **Voice / Soul consistency (`00-soul.md`)** | **Broken** (injects conflicting `Personality:` + `Role:`) | Clean | **Clean** (zero personality/role override on main turns) | Broken unless stripped |
| **Permission / refusal friction on main turns** | Patched via veto prose (still injects `Role:` framing) | Zero | **Zero by construction** (lenses carry *zero* permissions or prohibitions) | Medium |
| **False-positive triggers on casual/short chat** | **High** (1 stray keyword triggers full persona) | Zero | **Low** (ignores short/casual chat; strips envelopes; no RO trap) | Low |
| **Subagent role contracts (`:reviewer`, `:security-auditor`)** | Preserved | Preserved | **Preserved** (Spec-ulation: explicit subagents keep full role + `:read-only?`) | Preserved |
| **Per-turn latency & token overhead** | 0 ms, ~150 tok | 0 ms, 0 tok | **0 ms, ~55 tok** (only when triggered) | +800–2000 ms, +400 tok |
| **Implementation LOC delta** | 0 | -40 LOC | **~35 LOC** (pure data separation in `archetypes.clj` + `core.clj`) | +180 LOC |

---

## 3. Benefits & Trade-Offs

- **Option A (Status Quo):** Keeps mental models, but patches a complected design with counter-instructions (`"Do not modify files."` stripped + `"Owner veto..."` appended). Every time a model reads `"Role: security-auditor"` + `"Personality: Paranoid..."`, it still shifts into cautious auditor theater.
- **Option B (Subagents Only):** Eliminates 100% of main-turn friction, but throws away the real engineering value of talk-grounded heuristics (e.g., Halloway's proportional-reduction debugging or Hickey's Spec-ulation/delimit-non-goals) during interactive coding turns.
- **Option C (Decomplected Silent Cognitive Lens):** Separates **how to think** (mental models + anti-patterns) from **who you are** (`00-soul.md`) and **what you may do** (mechanical tool gates in `tool.clj` / `autonomy_wiring.clj`). Trade-off: requires explicit `/archetype <name>` or `spawn_subagent {:role ...}` if you ever *want* a strict read-only persona — which is strictly better because read-only restrictions should be opt-in, never ambient.
- **Option D (LLM Router):** Strictly dominated — adds an extra network round-trip and failure mode before every single turn for marginal routing accuracy gains over a clean data table.

---

## 4. Complexity vs. Utility Table

| Option | Power / Utility (0–10) | Speed (0–10) | Simplicity / Low Complexity (0–10) | Friction-Free Score (0–10) | Weighted Total (35% Util / 20% Speed / 20% Simp / 25% Friction) |
|---|---:|---:|---:|---:|---:|
| **A. Status Quo (`v1.146.0`)** | 6.5 | 9.5 | 6.0 | 5.5 | **6.75** |
| **B. Subagents Only** | 4.5 | 10.0 | 9.5 | 10.0 | **7.98** |
| **C. Decomplected Silent Cognitive Lens** | **9.0** | **10.0** | **9.5** | **10.0** | **9.55** |
| **D. Pre-Turn LLM Router** | 7.5 | 3.0 | 4.0 | 7.0 | **5.78** |

---

## 5. Actionable Recommendation (Proceeding to Implementation)

Implement **Option C (Decomplected Silent Cognitive Lens)** cleanly in `src/bb_agent/archetypes.clj` and `src/bb_agent/core.clj`:

1. **Add `format-lens` (`bb-agent.archetypes`):** Renders a crisp, zero-friction **Cognitive Lens** for main interactive turns:
   - Contains ONLY `Archetype: <Label>` + `Mental models: ...` + `Avoid: ...` (NO `Personality:`, NO `Role:`, NO `"Do not modify files."`, NO permission claims).
   - Explicitly framed as advisory thinking heuristics: *"Advisory lens only — never overrides Eileen's voice or restricts actions."*
2. **Use `format-lens` on `:auto` / main interactive turns in `core/run-turn!`:**
   - When `turn-archetype` is `:source :auto` (or `:owner/veto? true`), inject `(archetypes/format-lens turn-archetype)` instead of the heavy role/personality `format-directive`.
   - Keep `format-directive` intact for explicit subagents (`subagent.clj`, `workflow.clj`) and explicit pinned non-veto roles (Spec-ulation: zero breaking changes!).
3. **Eliminate casual/short-message false positives in `infer-archetype`:**
   - Skip auto-routing on tiny conversational messages (`< 4` words, e.g., `"check security"`, `"release?"`, `"run audit"`) unless they contain an explicit high-signal multi-word engineering phrase (keeps casual chat 100% pure Eileen with zero token overhead).
   - Never inject read-only prohibitions on ANY auto-routed turn (already guaranteed structurally by `format-lens`!).
4. **Keep Flow Card badge lightweight & non-intrusive:** `telegram_delight` already shows the tiny icon+label badge while working — zero buttons, zero friction.
