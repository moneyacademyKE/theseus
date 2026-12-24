# 0249 — Static Clojure graph in repo_map

Accepted. Opt in with `{:graph_op "callers" :query "bb-agent.repo-map/extract-symbols"}`. No extra daemon or mandatory dependency for ordinary maps. Use clj-kondo with isolated config; retain only last-root facts in memory keyed by file path, size and modification time. Persist per-file facts (not source bodies) in ~/.cache/theseus/graph; remove that directory and restart to discard. Atomic writes, checksum, canonical root, schema, isolated config and analyzer version guard reuse. Same-size edits with preserved timestamps may be missed. Rank distinct files by pairing, namespace, filename prefix and inverse reference distance; explanations accompany suggestions. Run bb codegraph:benchmark with full git history; counts compare one seed per repair to all modified existing tests, not actual coverage. The original top-three hit count is a floor; holdout measurements are separate.

Use lookup, callers, callees, impact, tests, context or path (add target namespace/var). Direct calls require arity evidence. Other traversals include value references, breadth first. Tests are candidates by location, not proof of coverage. Context is character bounded. Only src/ and test/ are indexed. Dynamic calls, macros, duplicate definitions, and cross-batch resolution may be incomplete. Never narrow a release gate from these results.

Automatic advice: the read helper ranks overlapping definitions by external callers, taking one per range before second choices (three per range, twelve overall). A shared delivery scope reuses one snapshot per root and suppresses duplicate hints within a character budget. Wait at most 150 ms for background analysis. Certification reports an advisory against HEAD for pending tracked changes or HEAD^ for a clean tree. Samples use working-tree definitions, not historical snapshots. Missing evidence never waives a gate.

Benchmark only: `bb codegraph:benchmark` compares pre-edit single-symbol retrieval with post-edit review. Intersect zero-context source edits with indexed definitions on both sides, including removed definitions. Rank against the original tests in both trees; retain the best score per file. Report breadth by touched definitions and files, the three-slot ceiling, and missed files by rank, missing candidate or absent test index entry. A modified test is a proxy, not proof of relevance. This experiment neither replaces automatic advice nor changes release gates.

## Audit regression checks (bd-463b)

Run `bb script/codegraph_audit.bb` from the checkout with clj-kondo. Six distinct parallel reads must share one index lookup and return file-specific definitions. A batch must represent all six files. An unavailable index must leave reads intact. This exercises the helper with a one-second test timeout, not live dispatch or production latency. Static references cannot establish runtime wiring or exhaustive test coverage.

Historical replay reports hits, suggestions outside the modified-test set and empty rankings at 1, 3 and 5 for each method. Outside-set suggestions are not necessarily wrong; unchanged tests may still matter. These diagnostics supplement rather than replace the original regression floor.

## Change recommendations and evidence (bd-5fae)

Rank structural candidates alongside source/test pairs from bounded Git history.
History is optional. Only recommend indexed tests; widen the list from three
to ten as distinct changed files increase. Static read hints stay cheap.
Compare against structural ranking on parent revisions before inspecting test
edits. Edits are evidence of relevance, not proof a test would fail. Neither
recommendations nor observed dispatch outcomes replace certification.
Report boundary changes separately from high fan-in shared contracts.
