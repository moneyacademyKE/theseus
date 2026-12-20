# ADR 0204 — v2.3.0: Fuzzy & Cross-Directory Path Recovery + Retired-Tool Crystallizer Hygiene

- **Date:** 2026-12-20
- **Status:** Accepted
- **Pillar:** Pillar 4 — Agent Effectiveness
- **Benchmark Bar:** OpenCrabs + modern coding-agent harnesses (Claude Code / OpenHands fuzzy path resolution; Rule 20; zero new `bb.edn` deps, Rule 19)

## 1. Empirical Ground Truth (Live Friction Audit)

Live telemetry (`rsi/digest`) showed **`read_file` (73+ failures across top 2 signatures)** and **`edit_file` (49+ failures across top 4 signatures)** remain high-frequency tool-call friction. Probing `path/not-found-error` (`canonical_roots/nearest-candidates`) on the 4 most common LLM path mistakes returned **0/4 suggestions**:

| LLM Path Mistake | Real File | `v2.2.0` (`nearest-candidates`) | Root Cause |
|---|---|---|---|
| `src/bb_agent/taste-loop.clj` | `src/bb_agent/taste_loop.clj` | `nil` (0 suggestions) | `sibling-candidates` compares literal strings; ignores Clojure `-` vs `_` |
| `src/bb_agent/tool/files.clj` | `src/bb_agent/tool/file.clj` | `nil` (0 suggestions) | No edit-distance / pluralization matching |
| `src/bb_agent/crystalizer.clj` | `src/bb_agent/crystallizer.clj` | `nil` (0 suggestions) | No Levenshtein typo tolerance |
| `src/bb_agent/file_io.clj` | `src/bb_agent/tool/file_io.clj` | `nil` (0 suggestions) | Only lists immediate existing ancestor; no bounded repo-root fallback |

Additionally, `v2.1.0`'s live `bb crystallize backfill` receipt surfaced a retired ghost tool (`launch_goal`, retired in `v1.127.0` / ADR 0138) with 24 wins in `recipes.edn` — risking injecting advice to call a deleted tool.

## 2. Rich Hickey Gap Analysis

| Capability | OpenCrabs / Bare `ENOENT` | External Indexer (ripgrep/fzf subprocess) | Theseus `v2.2.0` (`canonical_roots.clj`) | Theseus `v2.3.0` (`canonical_roots.clj`) |
|---|---|---|---|---|
| **Data-home & invented-home swap** | None | None | Yes (`~/theseus/src` → `~/theseus/theseus/src`, `/home/oai` → real home) | Preserved verbatim |
| **Clojure `-` ↔ `_` path repair** | None | Subprocess latency (+20–50 ms) | None | Exact stem-folded match (`distance 0`, `<1 ms` in-process) |
| **Typo & pluralization repair** | None | Subprocess latency | None | Pure in-process Levenshtein (`<= 2` edits, bounded to sibling dir) |
| **Wrong-directory recovery** | None | Full-repo scan | None | Bounded repo-root BFS (`max-depth 5`, `max-entries 2000`, skips `noise-dirs` & `autofs-roots`, runs only on miss) |
| **Seam coverage** | Per-tool | Per-tool | All 5 file tools via `path/not-found-error` | All 5 file tools (`read_file`, `edit_file`, `clj_edit`, `hashline_edit`, `patch_file`) in one seam |

## 3. Benefits, Tradeoffs & Complexity vs. Utility

| Design Choice | Complexity (1–5) | Utility (1–5) | Benefits | Tradeoffs & Mitigations |
|---|---:|---:|---|---|
| **Hyphen↔underscore + Levenshtein sibling matcher** | 1 | 5 | Fixes Clojure's #1 LLM path mistake (`foo-bar.clj` vs `foo_bar.clj`) and 1–2 char typos in `<1 ms` with 0 subprocesses | Cap Levenshtein at `min(2, floor(len/3))` so short 3-char names don't match unrelated siblings |
| **Bounded repo-root fallback walk** | 2 | 5 | Fixes wrong-subdirectory misses (`src/bb_agent/file_io.clj` → `src/bb_agent/tool/file_io.clj`) in the same tool call | Hard cap at `max-depth 5` and `2,000` visited entries, skipping `noise-dirs` and `autofs-roots` so it stays `<15 ms` and never hangs macOS autofs |
| **Retired-tool filter in `crystallizer.clj`** | 1 | 4 | Prevents retired tools (`launch_goal`) from poisoning live `:crystallizer/recovery-hint` or `crystallized-recoveries.md` | Explicit small set `retired-recovery-tools`; re-running `bb crystallize backfill && bb crystallize sync` purges them immediately |

## 4. False-Positive & Latency Risk Check

- **Autofs safety:** Repo-root fallback checks `(listable-dir? root)` before walking and skips `noise-dirs` (`node_modules`, `.git`, `target`, `.venv`, etc.) at every directory level.
- **Zero happy-path overhead:** `nearest-candidates` runs ONLY when `(not (fs/exists? full))`, and repo-root fallback runs ONLY when direct/swap/sibling matches return empty.

## 5. Recommendation

Upgrade `src/bb_agent/canonical_roots.clj` with `fold-sep`, pure `edit-distance`, fuzzy `sibling-candidates`, and bounded `repo-fallback-candidates`, and filter `retired-recovery-tools` in `src/bb_agent/crystallizer.clj`. Verify empirically with 4/4 path-mistake recovery, `<15 ms` miss latency, new unit tests, and chaos probe `238/238`.
