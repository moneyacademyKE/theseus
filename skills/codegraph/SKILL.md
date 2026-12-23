---
name: codegraph
description: Trace Clojure callers, tool wiring, change impact and test candidates with repo_map.
---

# CodeGraph investigation

1. State the decision and repository revision. Reuse read hints; skip trivial lookups. See REFERENCE.md or brain/knowledge/codegraph.md for inputs.
2. Locate the qualified var with `lookup` or `context`. Follow `callers`, `callees` or a specific `path`; check `relationships` before calling a reference a call.
3. Choose one branch, not a checklist:
   - Repair: compare `siblings` and reproduce the failing case at the shared boundary.
   - Refactor: use `planning` and `impact` before editing, then `changes` and `tests` to select regressions. Check paired and integration tests independently.
   - Design: use `architecture` to find a boundary, then read both sides.
   - Tool behaviour: compare `wiring` with `observations` and a live probe. Use `metrics` only for graph advice diagnostics.
4. Report source locations, predicted effects, actual test results and unresolved gaps separately. Empty results are not proof of absence.
