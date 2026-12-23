# 0249 — Static Clojure graph in repo_map

Accepted. Opt in with `{:graph_op "callers" :query "bb-agent.repo-map/extract-symbols"}`. No extra daemon or mandatory dependency for ordinary maps. Use clj-kondo with isolated config; retain only last-root facts in memory keyed by file path, size and modification time. Restart to discard. No persistent source cache.

Use lookup, callers, callees, impact, tests, context or path (add target namespace/var). Direct calls require arity evidence. Other traversals include value references, breadth first. Tests are candidates by location, not proof of coverage. Context is character bounded. Only src/ and test/ are indexed. Dynamic calls, macros, duplicate definitions, and cross-batch resolution may be incomplete. Never narrow a release gate from these results.

Automatic advice: successful Theseus source reads (first successful batch item) and unified diffs sample up to three overlapping definitions and their relationships. Wait at most 150 ms for background analysis. Certification reports an advisory against HEAD for pending tracked changes or HEAD^ for a clean tree. Samples use working-tree definitions, not historical snapshots. Missing evidence never waives a gate.
