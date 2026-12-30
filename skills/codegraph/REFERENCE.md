---
Owns: CodeGraph operations, inputs, examples and evidence limits for Clojure repositories.
---

# CodeGraph via repo_map

Set `path` to the repository root. Q means `query` set to a qualified var. Reuse source-read hints; ask only what can change your decision.

- `lookup` — Q: locate a definition.
- `context` — Q: inspect definition context.
- `callers` — Q: identify direct callers.
- `callees` — Q: identify direct calls out.
- `path` — Q plus `target` qualified var: find a possible route, not a runtime trace.
- `relationships` — Q or namespace: distinguish calls, references and callback edges.
- `siblings` — Q: inspect same-file peers and shared neighbours. Verify each independently.
- `impact` — Q: follow references beyond direct callers.
- `tests` — Q: rank candidates. Also inspect paired files, fixtures and integration tests.
- `planning` — `targets` array of qualified vars or Q: scope callers and tests before editing.
- `changes` — compare both sides; `mode` combined (default), staged, unstaged or release. Release requires `baseline`; `candidate` defaults to HEAD. Inspect coverage for moves and deletions.
- `architecture` — no query: inspect concentrated responsibilities. A hub alone is not a design defect.
- `wiring` — tool name in `query`: trace registration and dispatch.
- `observations` — optional tool name in `query`: inspect recorded activity. No samples does not mean never called.
- `metrics` — no query: inspect graph advice counters, not application correctness.

## Worked decisions in Theseus

1. Run `{"path":".","graph_op":"callers","query":"bb-agent.code-graph/query"}` before changing query arguments. Inspect the repo_map adapter and check relationships for non-call uses. If the adapter forwards arguments, test the public handler as well as the inner function.
2. For a missing tool result run `{"path":".","graph_op":"wiring","query":"read_file"}` then switch to observations. If only registration is visible, reproduce a harmless read and check the returned value before claiming execution.
3. Run `{"path":".","graph_op":"changes","mode":"release","baseline":"bf1797d","candidate":"5af54ae"}`. Compare with the Git diff and inspect old callers for removed names.

For truncated output narrow the query or raise `budget_chars`. For macros, dynamic dispatch or incomplete coverage, search registrations, read source and probe the live path. State gaps explicitly.

## Code Mode (`run_workflow`) interaction

Prefer the direct helpers over repeated `repo_map` calls: `(find-symbol sym)`, `(graph-context sym dir)`, `(graph-callees sym dir)`, `(graph-impact sym)`, `(call-path from to)`, `(file-outline p)`, `(read-with-callers p sym)`, `(affected-tests)`, `(diff-summary dir)`, `(verify-changed! dir)`, `(run-ns-tests ns-names)`. Use `repo_map` for `wiring`, `observations`, `relationships`, `changes`, `planning`, `metrics` or any op without a helper. Cap exploratory graph queries at two per decision; then commit to the concrete edit, source read, or blocker. Empty results are not proof of absence for macros, dynamic dispatch or generated registrations.
