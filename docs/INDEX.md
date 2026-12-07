# Theseus Documentation Index

Only active, factually accurate documentation for the current codebase is indexed here.

## Architecture & Decisions
- [Babashka Rewrite Spec, Roadmap & Tasklist](babashka-rewrite/README.md) — `PRODUCT_SPEC.md`, `ROADMAP.md`, `TASKLIST.md` (verified by `bb verify:rewrite-docs`).
- [ADR 0001 — Babashka-Only Semantic Rewrite](babashka-rewrite/adr/0001-babashka-only-rewrite.md)
- [ADR 0002 — Codebase Audit Hardening and Honest Gates](babashka-rewrite/adr/0002-codebase-audit-hardening-and-honest-gates.md)
- [ADR 0003 — Audit Wave 2: Shared Atomic I/O, Security Boundaries & Runtime Hardening](babashka-rewrite/adr/0003-audit-wave2-atomic-io-and-runtime-hardening.md)
- [ADR 0004 — Hierarchical Context Compaction & Persistent Checkpoints](babashka-rewrite/adr/0004-hierarchical-context-compaction.md)
- [ADR 0005 — Mercury-Agent Safety, Token Economics, Turn Integrity & Self-Learning](babashka-rewrite/adr/0005-mercury-agent-safety-economics-and-learning.md)
- [ADR 0006 — Web Deck Explicit State Machines & UX/DX/AX Hardening](babashka-rewrite/adr/0006-webdeck-explicit-state-machines.md)
- [ADR 0007 — OpenCrabs v0.6.0 Workflow Parity: Surgical I/O, Mechanical Gates, Parallel Reads & Live Subagents](babashka-rewrite/adr/0007-opencrabs-parity-surgical-io-gates-and-subagents.md)
- [ADR 0008 — DuskBot-Inspired Reliability, Safety Floor, Pacing & Memory Upgrades](babashka-rewrite/adr/0008-duskbot-reliability-safety-and-memory-upgrades.md)
- [ADR 0009 — Zero-Daemon Babashka-Native Datalog Engine](babashka-rewrite/adr/0009-zero-daemon-native-datalog-engine.md)
- [ADR 0010 — Security-vs-Robustness Calibration](babashka-rewrite/adr/0010-security-vs-robustness-calibration.md)
- [ADR 0011 — 17-Point Runtime Robustness Hardening Wave](babashka-rewrite/adr/0011-runtime-robustness-17-hardening-wave.md)
- [ADR 0012 — Wave 2: 17-Point Runtime Robustness Hardening](babashka-rewrite/adr/0012-runtime-robustness-wave2-17.md)
- [ADR 0013 — Enforced REPL-Driven Development (`bb-agent.repl`, `:repl-gate` & Pre-Write Parse Check)](babashka-rewrite/adr/0013-enforced-repl-driven-development.md)
- [ADRs 0020–0035 — Autonomous Orchestrator, Web Deck Pinball/Ops, Anti-Slop, Repo Map, ACI, Beads, Modes, Time Travel, Episodic, Telegram Cockpit & Chaos Certification v1 (`v1.10.0`–`v1.19.0`)](adr/)
- [ADRs 0036–0045 — Lifecycle Hooks, Permission Policy/Secret Firewall, Glob Rules, 7-Slot Context/Cache/Rot, Eval Harness, Multi-Lens Review Queue, Typed Recipes, Swarm Blackboard/TTL Leases, Agent Canvas & Self-Heal Certification v2 (`v1.20.0`–`v1.29.0`)](adr/0045-v1-29-0-self-healing-chaos-30-and-certification-v2.md)
- [ADR 0046 — Full Autonomy Nervous System: Live Spine Wiring (`v1.30.0`)](adr/0046-v1-30-0-full-autonomy-nervous-system.md)
- [ADR 0047 — Deadcode Prune & Remaining Autonomy Wiring (`v1.31.0`)](adr/0047-v1-31-0-deadcode-prune-and-autonomy-wiring.md)
- [ADR 0048 — Zero-Loss Tool Offload, Failure-Signature Doom-Loop Breaker & Live Cost Guard (`v1.32.0`)](adr/0048-v1-32-0-cost-guard-doom-loop-and-tool-offload.md)
- [ADR 0049 — Active Unicode Smuggling Sanitizer, Offload GC & Web Deck Cost Pill (`v1.33.0`)](adr/0049-v1-33-0-unicode-sanitizer-offload-gc-and-cost-pill.md)
- [ADR 0050 — Hashline Content-Addressable Editing & Outbox DLQ TTL GC (`v1.34.0`)](adr/0050-v1-34-0-hashline-editing-and-outbox-dlq-gc.md)
- [ADR 0051 — Check-First JSON/EDN Syntax Guard, Offload-Preserving Compaction & FRED+CNBC Macro Stress (`v1.35.0`)](adr/0051-v1-35-0-check-first-syntax-guard-and-lossless-compaction.md)
- [ADR 0052 — Per-Tool Runtime Circuit Breaker & Cost-Guard Velocity Enforcement (`v1.36.0`)](adr/0052-v1-36-0-tool-circuit-breaker-and-cost-velocity.md)
- [ADR 0053 — Post-Tool Output Secret Scrubber Middleware & Web Deck Live Tool-Breaker Pill (`v1.37.0`)](adr/0053-v1-37-0-output-secret-scrubber-and-web-breaker-pill.md)
- [ADR 0054 — Episodic Jaccard Consolidation, Sleep-Like Self-Heal Hygiene & Live Recall Injection Fix (`v1.38.0`)](adr/0054-v1-38-0-episodic-jaccard-consolidation-and-recall-fix.md)
- [ADR 0055 — Bounded-Concurrency Beads DAG Wave Planner & Mobile/Web Circuit-Breaker Control (`v1.39.0`)](adr/0055-v1-39-0-bounded-wave-dag-and-mobile-breaker-control.md)
- [ADR 0056 — Golden-Preserving Trajectory TTL GC & Web Deck Interactive Breaker Reset (`v1.40.0`)](adr/0056-v1-40-0-golden-trajectory-gc-and-web-breaker-reset.md)
- [ADR 0057 — Deterministic SSRF & URL Egress Guard in `pre-tool-gate` + 51-Probe Chaos Suite (`v1.41.0`)](adr/0057-v1-41-0-ssrf-url-egress-guard-and-51-chaos-probes.md)
- [ADR 0058 — Shell Child-Process Secret Env Isolation, Timeout Provenance & `browser_cli` SSRF Parity (`v1.42.0`)](adr/0058-v1-42-0-shell-env-isolation-and-browser-cli-ssrf.md)
- [ADR 0059 — Bounded Schedule Run-Log Retention, Cron Grace Windows & Malformed JSON Tool-Args Auto-Healer (`v1.43.0`)](adr/0059-v1-43-0-schedule-grace-retention-and-json-args-heal.md)
- [ADR 0060 — Cyclic Ping-Pong Loop Guard, Read-Resilient Doom-Loop Breaker & Plain-English Release Notes (`v1.44.0`)](adr/0060-v1-44-0-cyclic-loop-guard-and-what-changed.md)
- [ADR 0061 — Infered Router Protocol Optimization & Long-Horizon Execution (`v1.45.0`)](adr/0061-v1-45-0-infered-router-long-horizon-optimization.md)
- [ADR 0062 — Outbox Terminal Fast-DLQ, Self-Heal Log Rotation, Clean Auto-Resume & Async Flow Test Isolation (`v1.46.0`)](adr/0062-v1-46-0-outbox-terminal-fast-dlq-log-rotation-and-resume-hygiene.md)
- [ADR 0063 — ShellBench Hillclimb: Non-Consecutive Read Decay & Graceful Max-Rounds Synthesis (`v1.47.0`)](adr/0063-v1-47-0-shellbench-hillclimb-read-decay-and-graceful-synthesis.md)
- [ADR 0064 — 2026 Model Context Windows (`infered/*`), Target-Preserving Observation Masking & Canonical Tool Schema Order (`v1.48.0`)](adr/0064-v1-48-0-infered-context-windows-observation-masking-and-canonical-tool-order.md)
- [ADR 0065 — SHA-256 External Modification & Stale-Read Guard on `write_file` (`v1.49.0`)](adr/0065-v1-49-0-sha256-external-modification-guard.md)
- [ADR 0066 — Failing-Command ACI Spillover (`stdout`/`stderr`) & `edit_file` SHA-256 Stale-Read Guard (`v1.50.0`)](adr/0066-v1-50-0-error-spillover-and-edit-stale-guard.md)
- [ADR 0067 — `search` Build/Vendor Directory Pruning, Minified-Line Clipping & Explicit Truncation Signal (`v1.51.0`)](adr/0067-v1-51-0-search-noise-pruning-and-minified-line-clipping.md)
- [ADR 0068 — Non-Interactive Shell Hang Prevention (`:in ""` + Env Guards) & Blank-Reply Loop Recovery (`v1.52.0`)](adr/0068-v1-52-0-noninteractive-shell-and-blank-reply-recovery.md)
- [ADR 0069 — Fail-Fast `:billing` Error Classification & Cross-Harness `camelCase` Tool Parameter Aliases (`v1.53.0`)](adr/0069-v1-53-0-billing-fast-fail-and-camelcase-tool-aliases.md)
- [ADR 0070 — CVE-2026-26268 `.git`/Hooks Write Protection & Subagent Depth Cap + Read-Only Explore Mode (`v1.54.0`)](adr/0070-v1-54-0-git-hooks-write-guard-and-subagent-depth-readonly.md)
- [ADR 0071 — Token-Aware Destructive-Git Shell Guard & CRLF/UTF-8-BOM `edit_file` Fidelity (`v1.55.0`)](adr/0071-v1-55-0-destructive-git-lexer-guard-and-crlf-bom-fidelity.md)
- [ADR 0072 — `read_file` Auto-Pagination Cap (2,000 Lines / 64 KB) & Leading UTF-8 BOM Taint False-Positive Fix (`v1.56.0`)](adr/0072-v1-56-0-read-file-auto-pagination-and-bom-taint-fix.md)
- [ADR 0073 — MCP Result Truncation Transparency, `_meta.progressToken` & `browser_cli` Circuit-Breaker Parity (`v1.57.0`)](adr/0073-v1-57-0-mcp-result-truncation-progress-token-and-browser-cli-breaker.md)
- [ADR 0074 — SSRF IPv4-Mapped IPv6 / Non-Standard IPv4 Hardening, Multi-Level Symlink Ancestor Canonicalization & `browser_cli` Security Parity (`v1.58.0`)](adr/0074-v1-58-0-ssrf-ipv6-symlink-ancestor-and-browser-cli-security-parity.md)
- [ADR 0075 — Shell/Browser-CLI Timeout Partial-Output Preservation (`exit 124`), `browser_cli` Process-Tree Isolation & Actionable `edit_file` Match Diagnostics (`v1.59.0`)](adr/0075-v1-59-0-timeout-partial-output-browser-cli-isolation-and-edit-diagnostics.md)
- [ADR 0076 — Lifecycle Hook Secret-Env Isolation & Shared Binary-File Guard Parity Across `read_file`, `edit_file`, `document_read` and `search` (`v1.60.0`)](adr/0076-v1-60-0-hook-env-isolation-and-binary-file-guard-parity.md)
- [ADR 0077 — Typed Recipe Shell Safety Floor, Secret-Env & Stdin Isolation, Stderr/Timeout Receipts & `.theseus/recipes/*` Write Protection (`v1.61.0`)](adr/0077-v1-61-0-recipe-shell-safety-env-isolation-and-write-protection.md)
- [ADR 0078 — Shadow-Git Checkpoint Build/Artifact Excludes & Self-Heal TTL Garbage Collection for Checkpoints, Timelines & Recipe Runs (`v1.62.0`)](adr/0078-v1-62-0-shadow-git-checkpoint-excludes-and-self-heal-ttl-gc.md)
- [ADR 0079 — RFC 7231 `Retry-After` Parsing (Delta-Seconds & HTTP-Date) & `browser_read` SSRF Unification (`v1.63.0`)](adr/0079-v1-63-0-rfc7231-retry-after-and-browser-read-ssrf-unification.md)
- [ADR 0080 — Web Deck HTTP Security Headers (CSP / `frame-ancestors` / `nosniff` / `Referrer-Policy`) & Secret Firewall Expansion (Google/Gemini, Telegram Bot & DB URL Credentials) (`v1.64.0`)](adr/0080-v1-64-0-web-security-headers-and-secret-firewall-expansion.md)
- [ADR 0081 — Token-Aware `curl|sh` / `base64 -d|sh` Pipeline Floor, Wrapper/Abs-Path Unwrapping & Crash-Safe `fsync` on `write-private-file!` (`v1.65.0`)](adr/0081-v1-65-0-shell-lexer-pipe-to-shell-wrappers-and-atomic-fsync.md)
- [ADR 0082 — Reverse-Shell Safety Floor (`shell_lexer`) & MCP Invisible-Unicode / Poisoning Sanitization (`mcp_client`) (`v1.66.0`)](adr/0082-v1-66-0-reverse-shell-floor-and-mcp-unicode-sanitization.md)
- [ADR 0083 — MCP No-Redirect SSRF Guard (`mcp_client`), Cloud/CLI Credential Path Protection (`tool.path`) & `write-atomic-file!` `fsync` Parity (`atomic_io`) (`v1.67.0`)](adr/0083-v1-67-0-mcp-no-redirect-credential-path-guards-and-atomic-fsync-parity.md)
- [ADR 0084 — Unconditional Shell ANSI CSI/OSC/Control-Char Sanitization (`aci`, `autonomy_wiring`) & Web Deck Cross-Site `Origin`/`Sec-Fetch-Site` CSRF Guard (`web_http`, `web`) (`v1.68.0`)](adr/0084-v1-68-0-ansi-osc-shell-sanitization-and-web-csrf-origin-guard.md)
- [ADR 0085 — Web Deck FIFO Active-Session Cap & `429 Retry-After` (`web_auth`, `web`) + `read_file` `:offset`/`:limit` Pagination Parity (`tool.file`) (`v1.69.0`)](adr/0085-v1-69-0-web-auth-session-cap-retry-after-and-read-file-offset-limit.md)
- [ADR 0086 — `edit_file` No-Op Rejection (`tool.file`) & Web Deck SSE Concurrent Connection Cap (`web`) (`v1.70.0`)](adr/0086-v1-70-0-edit-file-noop-rejection-and-web-sse-connection-cap.md)
- [ADR 0087 — Shell Recursive-Perms & Crontab-Persistence Floor (`shell_lexer`) + Sandboxed Artifact CSP Headers (`web_routes`) (`v1.71.0`)](adr/0087-v1-71-0-shell-perms-cron-floor-and-artifact-sandbox-csp.md)
- [ADR 0088 — Regression Audit Remediation: Speed, Precision & Workflow Friction Fixes (`v1.72.0`)](adr/0088-v1-72-0-regression-audit-remediation-speed-and-precision.md)
- [ADR 0089 — `search` Directory Subtree Pruning, `protected-secret-path?` Syscall Caching & Gate/Syntax-Check Deduplication (`v1.73.0`)](adr/0089-v1-73-0-search-tree-pruning-path-guard-cache-and-gate-dedup.md)
- [ADR 0090 — Atomic Multi-Edit (`edit_file :edits`), `search` Context Lines & Case-Insensitive Matching (`v1.74.0`)](adr/0090-v1-74-0-atomic-multi-edit-and-search-context-ergonomics.md)
- [ADR 0091 — Web Deck Gapless SSE (`id:` / `Last-Event-ID` Replay), Dead-Channel Pruning & Graceful `server_shutdown` Drain (`v1.75.0`)](adr/0091-v1-75-0-sse-last-event-id-replay-dead-channel-pruning-and-shutdown-drain.md)
- [ADR 0092 — Subprocess Linker/Startup Env Hijack Scrub (`sanitized-shell-env`) & MCP Config Write Protection (`protected-write-path?`) (`v1.76.0`)](adr/0092-v1-76-0-shell-env-loader-scrub-and-mcp-config-write-guard.md)
- [ADR 0093 — Web Deck Snapshot Stat-Keyed Caching, In-Process `ProcessHandle` Liveness & Zero-Fork `checkout-identity` (`v1.77.0`)](adr/0093-v1-77-0-web-deck-snapshot-caching-and-processhandle-liveness.md)
- [ADR 0094 — Native Read-Only `list_files` Tool (Depth/Glob/Ignore-Pruned) & `search` `:files_only` Mode (`v1.78.0`)](adr/0094-v1-78-0-native-list-files-tool-and-search-files-only.md)
- [ADR 0095 — Tilde (`~`) Home Expansion Across File/Path Tools & Scheduler Cross-Process Overlap Lock + Fault Isolation (`v1.79.0`)](adr/0095-v1-79-0-tilde-path-expansion-and-scheduler-cross-process-lock-isolation.md)
- [ADR 0096 — `a2a_task` Non-Localhost SSRF & Invisible-Unicode Guard + User Shell-Profile Write Protection (`v1.80.0`)](adr/0096-v1-80-0-a2a-ssrf-unicode-guard-and-shell-profile-write-protection.md)
- [ADR 0097 — Single-Pass Sound Prefilters for `policy/scan-secrets`, `security/scan-injection` & `aci/strip-ansi` (`v1.81.0`)](adr/0097-v1-81-0-single-pass-prefilter-for-secret-injection-and-ansi-scanners.md)
- [ADR 0098 — Native Read-Only `git_diff` Tool (Argv-Safe, `--no-ext-diff`, Bounded Output & Read-Only Mode Wiring) (`v1.82.0`)](adr/0098-v1-82-0-native-readonly-git-diff-tool.md)
- [ADR 0099 — Outbox Dead-Letter Forensics (`:dead/reason`, `:dead/at`, `dead-summary`) & Self-Heal `logs/*.log` Coverage (`v1.83.0`)](adr/0099-v1-83-0-outbox-dlq-forensics-and-self-heal-logs-coverage.md)

## Active Subsystems & Audits
- [The Web Deck](webdeck.md) — architecture, explicit state machines, AX contract (`window.__THESEUS_DECK__`, `data-*`), vendoring policy, and tests.
- [Web Deck State-Machine Audit (2026-11-22)](audits/webdeck-state-machines-2026-11-22.md) — full 24-machine inventory and 15 UX/DX/AX decisions.
- [Multi-Writer & Datalog DB Gap Analysis (2026-11-22)](audits/multiwriter-db-gap-analysis-2026-11-22.md) — 5-way DB comparison, empirical DataScript SCI receipt, and zero-daemon native Datalog path.
- [Security vs. Robustness Gap Analysis (2026-11-24)](audits/security-vs-robustness-gap-analysis-2026-11-24.md) — 6 security-vs-robustness collisions and 5 calibrated fixes.
- [17-Point Runtime Robustness Gap Analysis (2026-11-24)](audits/robustness-17-gap-analysis-2026-11-24.md) — 17 verified runtime crash/corruption fixes across 12 namespaces.
- [Wave 2: 17 More Runtime Robustness Upgrades (2026-11-24)](audits/robustness-wave2-17-gap-analysis-2026-11-24.md) — 17 additional crash/corruption fixes across 14 namespaces.
- [Enforced REPL-Driven Development Gap Analysis (2026-11-27)](audits/repl-driven-development-gap-analysis-2026-11-27.md) — `repl_eval` tool, `:repl-gate`, and pre-write `edamame` syntax guard.
- [Hot-Code Reload](hot-reload.md) — opt-in launchd development supervisor (`THESEUS_HOT_RELOAD=1`).
- [Goal Runner × OpenCode Dogfood Ladder](opencode-dogfood.md) — dogfood contract pinned by `test/bb_agent/goal/phase9_opencode_dogfood_test.clj`.

## Gap Analysis (Benchmark Bar: OpenCrabs)
- [Theseus Current Gap Analysis & Delivery Ledger](GAP_ANALYSIS.md) — active audits, learnings, patterns, and verified receipts.
- [Theseus vs OpenCrabs v0.6.0 — Workflows, Tools & LLM Build Mechanics (2026-11-22)](gap-analysis-theseus-vs-opencrabs-2026-11-22.md) — deep side-by-side analysis against OpenCrabs `v0.6.0` (`8666ca2d9`).
