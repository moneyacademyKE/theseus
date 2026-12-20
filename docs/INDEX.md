# Theseus Documentation Index

- [ADR 0189 — Preview the actual edit before writing (v1.186.0)](adr/0189-v1-186-0-edit-preview.md)

- [ADR 0188 — Add the OpenCrabs provider with a custom model list (v1.187.0)](adr/0188-v1-187-0-opencrabs-provider-custom-model-list.md)

- [ADR 0187 — Compare matched RSI signature exposure (v1.185.0)](adr/0187-v1-185-0-matched-rsi-signature-exposure.md)

- [ADR 0186 — Compare a Taste revision before saving (v1.184.0)](adr/0186-v1-184-0-taste-revision-comparison.md)

- [ADR 0185 — Compare retained REPL test runs (v1.183.0)](adr/0185-v1-183-0-repl-test-run-comparison.md)

- [ADR 0184 — Continue bounded file reads without losing edit anchors (v1.182.0)](adr/0184-v1-182-0-bounded-file-read-continuation.md)

- [ADR 0183 — Follow exact RSI failure signatures across days (v1.181.0)](adr/0183-v1-181-0-rsi-signature-follow-through.md)

- [ADR 0182 — Explain taste recall decisions (v1.180.0)](adr/0182-v1-180-0-taste-recall-explain.md)

- [ADR 0181 — Discover focused tests in the live REPL (v1.179.0)](adr/0181-v1-179-0-live-test-discovery.md)

- [ADR 0180 — Continue bounded workspace searches (v1.178.0)](adr/0180-v1-178-0-search-continuation.md)

- [ADR 0179 — Compare RSI activation across matched days (v1.177.0)](adr/0179-v1-177-0-rsi-activation-series.md)

- [ADR 0178 — Grade drafts against task-relevant preferences (v1.176.0)](adr/0178-v1-176-0-task-scoped-taste-scoring.md)

- [ADR 0177 — Replay an exact live test selection](adr/0177-v1-175-0-exact-live-test-replay.md)

- [ADR 0176 — Offline CLI thread discovery](adr/0176-v1-174-0-offline-cli-thread-discovery.md)

Only active, factually accurate documentation for the current codebase is indexed here.

## Architecture & Decisions
- [ADR 0175 — Exact correction reproductions (`v1.173.0`)](adr/0175-v1-173-0-exact-correction-reproductions.md)
- [ADR 0174 — Conditional taste recall (`v1.172.0`)](adr/0174-v1-172-0-conditional-taste-recall.md)
- [ADR 0173 — Scoped REPL test history (`v1.171.0`)](adr/0173-v1-171-0-scoped-repl-test-history.md)
- [ADR 0172 — Offline CLI thread history (`v1.170.0`)](adr/0172-v1-170-0-cli-thread-history.md)
- [ADR 0171 — Matched correction cohorts (`v1.169.0`)](adr/0171-v1-169-0-matched-correction-cohorts.md)
- [ADR 0170 — Task-scoped taste recall (`v1.168.0`)](adr/0170-v1-168-0-task-scoped-taste-recall.md)
- [ADR 0169 — Live test diagnostics (`v1.167.0`)](adr/0169-v1-167-0-live-test-diagnostics.md)
- [ADR 0168 — Named CLI threads (`v1.166.0`)](adr/0168-v1-166-0-named-cli-threads.md)
- [ADR 0167 — Reconcile RSI receipt attribution (`v1.165.0`)](adr/0167-v1-165-0-reconcile-rsi-receipts.md)
- [ADR 0166 — Revise learned taste in place (`v1.164.0`)](adr/0166-v1-164-0-revise-learned-taste.md)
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
- [ADRs 0014–0019 — OpenCrabs Behavioral Ticks (Waves A–C), Telegram Admin Auto-Registration & Loopforge Governance/Deep Cuts](adr/0014-opencrabs-behavioral-ticks-wave-a.md)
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
- [ADR 0100 — Precision Write/Secret Guards for IDE Auto-Exec (`.vscode/*`), macOS `~/Library/LaunchAgents/*`, `~/.gitconfig` & `~/.git-credentials` (`v1.84.0`)](adr/0100-v1-84-0-ide-launchagent-gitconfig-and-git-credentials-guards.md)
- [ADR 0101 — O(E) `repo-map` PageRank + Subtree Pruning & Zero-Redundant-Scan `security/sanitize-untrusted-text` / `extract-urls` (`v1.85.0`)](adr/0101-v1-85-0-repo-map-pagerank-subtree-pruning-and-security-fastpaths.md)
- [ADR 0102 — Native Read-Only `git_log` Tool (Argv-Safe, Bounded History & Read-Only Mode Wiring) (`v1.86.0`)](adr/0102-v1-86-0-native-readonly-git-log-tool.md)
- [ADR 0103 — Crash-Safe Atomic Session Persistence (`write-private-file!` + Separate Lockfile) & Truncated-Tail EDN Recovery (`v1.87.0`)](adr/0103-v1-87-0-crash-safe-atomic-session-writes-and-truncated-tail-recovery.md)
- [ADR 0104 — Shell Lexer Pipe-to-Interpreter (`python3`/`node`/`ruby`/`perl`/`xargs sh`) & Persistence Redirection Parity (`v1.88.0`)](adr/0104-v1-88-0-shell-lexer-pipe-interpreters-and-persistence-redirect-guards.md)
- [ADR 0105 — ~100× Faster `redact/redact-secrets` via Sound JVM Prefilter + Sorted Literal Cache & Zero-`pr-str` `context-budget/estimate-tokens` (`v1.89.0`)](adr/0105-v1-89-0-redact-secrets-prefilter-and-zero-alloc-estimate-tokens.md)
- [ADR 0106 — `repo_map` Single-File Line-Numbered Symbol Outline & Related-Test Discovery (`v1.90.0`)](adr/0106-v1-90-0-repo-map-single-file-symbol-outline-and-related-tests.md)
- [ADR 0107 — Pending-Turn Owner PID + Semantic Progress Heartbeat (`:updated/at-ms`) & Self-Heal Zombie-Turn Reaper (`v1.91.0`)](adr/0107-v1-91-0-pending-turn-owner-pid-heartbeat-and-self-heal-zombie-reaper.md)
- [ADR 0108 — GitSpawn Read-Only Git Hardening (`core.fsmonitor` / `diff.external` / `protocol.ext`) & `tee`/`cp`/`mv` Persistence Write Parity (`v1.92.0`)](adr/0108-v1-92-0-gitspawn-readonly-hardening-and-tee-cp-persistence-parity.md)
- [ADR 0109 — Single-Pass Early-Stop `search` (`Files/readAllBytes` + In-Memory NUL Check) & Sound `subtree-may-contain-secrets?` Short-Circuit (`v1.93.0`)](adr/0109-v1-93-0-search-single-pass-early-stop-and-secret-subtree-shortcircuit.md)
- [ADR 0110 — Bounded Telegram Group History Context, HTTP/2 `RST_STREAM` Infra Retry & Durable Outbox Fallback for Failure Notices (`v1.94.0`)](adr/0110-v1-94-0-telegram-group-history-budget-rst-stream-retry-and-failure-outbox.md)
- [ADR 0111 — Real 7-Slot Context Telemetry, Tool-Schema Token Accounting & Model-Aware Context-Window Rot Scoring (`v1.95.0`)](adr/0111-v1-95-0-real-7-slot-context-telemetry-and-model-window-accounting.md)
- [ADR 0112 — Systemic Blindspot Sweep: Durable `send-or-enqueue!`, Real Web Context-Budget Telemetry, Bounded `:tool/requests` Persistence & Clean `doctor` Config-Key Parity (`v1.96.0`)](adr/0112-v1-96-0-systemic-blindspots-outbox-telemetry-session-doctor.md)
- [ADR 0113 — Bounded Recursive Shell Sub-Command (`sh -c` / `eval` / `$(...)` / `` `...` ``) & Process-Substitution (`bash <(curl ...)`) Hardening (`v1.97.0`)](adr/0113-v1-97-0-shell-lexer-recursive-subshell-and-process-substitution-guards.md)
- [ADR 0113b — Windows Native Platform Layer & Cross-Platform Parity (`v1.107.0`)](adr/0113-windows-native-platform-and-cross-platform-parity.md)
- [ADR 0114 — Lossless Spill-to-Disk Truncation (`aci/bounded-with-offload!`) Across All 8 Lossy Sites (`v1.98.0`)](adr/0114-v1-98-0-lossless-truncation-offload-across-all-8-sites.md)
- [ADR 0115 — Eliminate All Remaining Sources of Lossiness (`v1.99.0`)](adr/0115-v1-99-0-eliminate-all-remaining-lossiness.md)
- [ADR 0116 — Per-Turn Hot-Path Sound `(mtime, size)` Caches for `skill`, `brain`, and `session/list-metadata` (`v1.100.0`)](adr/0116-v1-100-0-per-turn-hot-path-mtime-caches.md)
- [ADR 0117 — Researched Harness Brainfile Disciplines Bundle: P0 + P1 (`v1.101.0`)](adr/0117-v1-101-0-brainfile-disciplines-p0-p1.md)
- [ADR 0118 — Opt-In Lazy Tool Schemas (`:tools/lazy?`), Provenance-Tagged Memory & Hybrid Reversibility × Confidence Gate (`v1.102.0`)](adr/0118-v1-102-0-lazy-tools-memory-provenance-hybrid-gate.md)
- [ADR 0119 — Real `babashka.http-client` Timeouts & Live `doctor` Stall Fix (`v1.103.0`)](adr/0119-v1-103-0-http-client-real-timeouts-and-doctor-hang-fix.md)
- [ADR 0120 — Precision Hardening: Multi-Record DNS SSRF, Dangling-Symlink Workspace Jail & Lexer-Backed Reversibility Classification (`v1.104.0`)](adr/0120-v1-104-0-precision-ssrf-symlink-reversibility-hardening.md)
- [ADR 0121 — Bounded `(mtime, size)` Search Text Cache & O(1) `web-data` Aggregates (`v1.105.0`)](adr/0121-v1-105-0-search-text-cache-and-web-data-o1-aggregates.md)
- [ADR 0122 — Full REPL-Driven Development: Persistent nREPL Sessions, Live Introspection & `tap>`, Millisecond `:reload`/`test-var`, and Structural `clj_edit` (`v1.109.0`)](adr/0122-v1-109-0-full-repl-driven-development.md)
- [ADR 0123 — Eliminating All 7 Codebase Bottlenecks to Fluid REPL-Driven Development (`v1.110.0`)](adr/0123-v1-110-0-rdd-bottleneck-elimination.md)
- [ADR 0124 — Talk-Transcripts Agent Archetypes, Personalities, Skills & Persistent REPL Journal (`v1.111.0`)](adr/0124-talk-transcripts-archetypes-and-rdd-journal.md)
- [ADR 0125 — Hot-Path Incremental EDNL Caching, Brain-Hints Corpus Cache & Zero-Subprocess Goal Health (`v1.114.0`)](adr/0125-v1-114-0-hot-path-incremental-caching.md)
- [ADR 0126 — Edit Indentation-Preserving Fuzzy Re-Indent, Multi-Line Miss Context & Search Zero-Match Recovery Hints (`v1.115.0`)](adr/0126-v1-115-0-edit-search-ergonomics.md)
- [ADR 0127 — Write-Ahead Terminal Persistence in Web Turn Lane, Outbox Idempotency Keys & Self-Heal DLQ Purge (`v1.116.0`)](adr/0127-v1-116-0-wal-terminal-persist-and-outbox-dlq-idempotency.md)
- [ADR 0128 — Precision Shell RCE/Exfil Hardening (`git -c`, `find -exec`, `curl @secret`) & Agent Config Write Protection (`v1.117.0`)](adr/0128-v1-117-0-precision-rce-exfil-hardening.md)
- [ADR 0129 — RDD Zero-Friction Introspection (Auto-Require, `:ns-vars` Ghost-State Detector, `:sample` Live Value) & `:file`/`:all?` Reload (`v1.118.0`)](adr/0129-v1-118-0-rdd-auto-require-ns-vars-and-reload-all.md)
- [ADR 0130 — Structured Taste Learning: Durable Profile, Passive Correction Distillation, Rubric Scoring & Bounded Context Packing (`v1.119.0`)](adr/0130-v1-119-0-taste-profile-distillation-rubric-and-packing.md)
- [ADR 0131 — Empirical RSI Loop Closure: Persistent Failure-Signature Clustering, Before/After Digest Deltas & Anti-Circularity Eval Guard (`v1.120.0`)](adr/0131-v1-120-0-rsi-failure-clusters-delta-and-anticircularity.md)
- [ADR 0132 — Eliminating Long-Horizon Compaction Amnesia: Deterministic Tool-Artifact & Failed-Path Extraction + Structured Handoff Packets (`v1.121.0`)](adr/0132-v1-121-0-compaction-anti-amnesia-and-handoff-packets.md)
- [ADR 0133 — RDD Macroexpansion Introspection (`macroexpand-1`/`macroexpand`) & Read-Only Structural Form Reading (`clj_edit` `read_form` + Rich Comment Indexing) (`v1.122.0`)](adr/0133-v1-122-0-rdd-macroexpand-and-clj-edit-read-form.md)
- [ADR 0134 — Eliminating the Tool-Call Burn Class: `job_output` `wait_ms`, Actionable `bb_eval` Errors, `:repl-gate` Parity & Live Efficiency Advisories (`v1.123.0`)](adr/0134-v1-123-0-eliminate-tool-call-burn-class.md)
- [ADR 0135 — Zero-Friction Inline Model Endpoint Auto-Switch (`cx/gpt-6.2-sol` Anywhere) (`v1.124.0`)](adr/0135-v1-124-0-inline-model-endpoint-auto-switch.md)
- [ADR 0136 — Goal-Runner Parity Inside Normal Prompts: Live Telegram Plan Card, Mechanical Completion Gate, Per-Step Rollback & Stall Escalation (`v1.125.0`)](adr/0136-v1-125-0-unified-plan-goal-parity-and-telegram-plan-card.md)
- [ADR 0137 — Complete Goal-Runner Parity & Unified Plan Engine v2: Auto-Resume, Live Model Escalation, Step DAG, Whole-Plan Verification, Timing, Skip/Add-Step & Plan Archive (`v1.126.0`)](adr/0137-v1-126-0-complete-goal-runner-parity-and-plan-engine-v2.md)
- [ADR 0138 — Retire Legacy Goal Runner & Unify Plan Engine v2 Wiring (`v1.127.0`)](adr/0138-v1-127-0-retire-goal-runner-and-unify-plan-engine-wiring.md)
- [ADR 0139 — Embedded Single-Binary Telegram Userbot (`grammers` Sidecar + `bb-agent.userbot`, `v1.128.0`)](adr/0139-v1-128-0-embedded-telegram-userbot-grammers-sidecar.md)
- [ADR 0140 — Native Babashka Code Mode v2: Auto-Generated `t/*` SCI SDK, Schema Compression & `/codemode` (`v1.131.0`)](adr/0140-v1-131-0-native-babashka-codemode-v2.md)
- [ADR 0141 — Compound ACI Tools, Turn-0 Deterministic Prefetcher & Streak-to-CodeMode Nudger (`v1.132.0`)](adr/0141-v1-132-0-compound-aci-turn0-prefetch-and-streak-nudger.md)
- [ADR 0142 — Live Archetype Auto-Routing Across Normal Turns, Code Mode & `/archetype` (`v1.133.0`)](adr/0142-v1-133-0-live-archetype-routing-and-command.md)
- [ADR 0143 — Mechanize 7 High-Utility Archived Rules into Code (`v1.134.0`)](adr/0143-v1-134-0-mechanized-archived-rules.md)
- [ADR 0144 — Whimsy-First Chat & Mechanical `.md` Offload Backstop (`v1.135.0`)](adr/0144-v1-135-0-whimsy-md-offload-backstop.md)
- [ADR 0145 — Telegram Anti-Boredom Engine: Narrative Beats, Steering, Streaming, Next-Move Chips, Reactions & Visual Media (`v1.136.0`)](adr/0145-v1-136-0-telegram-anti-boredom-engine.md)
- [ADR 0146 — Custom Eileen Sticker Pack, Telegram Polls → Taste Loop, Eileen Zine & Image-Model Fallback (`v1.137.0`)](adr/0146-v1-137-0-eileen-stickers-polls-taste-zine.md)
- [ADR 0147 — Parallel Telegram-GIF Delight & Autonomous Hybrid CodeMode / Escalation (`v1.138.0`)](adr/0147-v1-138-0-parallel-gif-delight-and-autonomous-modes.md)
- [ADR 0148 — 1-Tap Highest-Utility Next Action Button & Sticker Removal (`v1.139.0`)](adr/0148-v1-139-0-highest-utility-next-action-and-remove-stickers.md)
- [ADR 0149 — Autonomous Pure CodeMode Promotion & Streak-2 Shell Batching (`v1.140.0`)](adr/0149-v1-140-0-auto-pure-codemode-and-streak2-nudger.md)
- [ADR 0150 — Retire and Delete Web Deck (`v1.144.0`)](adr/0150-v1-144-0-retire-and-delete-webdeck.md)
- [ADR 0151 — CodeMode `discover_tools` Lock & Mechanical Shell-Batch Gate (`v1.145.0`)](adr/0151-v1-145-0-codemode-lock-and-mechanical-shell-batch-gate.md)
- [ADR 0152 — Owner Full Veto, Current-Message Archetype Routing & Session-Scoped `/archetype` (`v1.146.0`)](adr/0152-v1-146-0-owner-veto-current-message-archetype-routing-and-session-scope.md)
- [ADR 0153 — Eliminate Telegram Reply Truncation & Auto-Offload (`v1.148.0`)](adr/0153-v1-148-0-disable-telegram-reply-truncation-and-auto-offload.md)
- [ADR 0154 — Decomplected Frictionless Archetype Lenses (`v1.151.0`)](adr/0154-v1-151-0-decomplected-frictionless-archetype-lenses.md)
- [ADR 0155 — `run_workflow` String-Escape Auto-Healer & Micro-Workflow Batch Nudger (`v1.153.0`)](adr/0155-v1-153-0-workflow-escape-healer-and-micro-workflow-batch-nudger.md)
- [ADR 0156 — Preserve per-command shell batch outcomes (`v1.154.0`)](adr/0156-v1-154-0-shell-batch-outcomes.md)
- [ADR 0157 — Reject ordinary vars in the REPL test action (`v1.155.0`)](adr/0157-v1-155-0-repl-test-var-validation.md)
- [ADR 0158 — Task-scoped Taste recall (`v1.156.0`)](adr/0158-v1-156-0-task-scoped-taste-recall.md)
- [ADR 0159 — Read-only RSI activation evidence (`v1.157.0`)](adr/0159-v1-157-0-rsi-activation-evidence.md)

- [ADR 0160 — Find verbatim dialogue after compaction (`v1.158.0`)](adr/0160-v1-158-0-search-compacted-session-history.md)
- [ADR 0161 — Run selected tests together in the live REPL (`v1.159.0`)](adr/0161-v1-159-0-repl-test-cohorts.md)
- [ADR 0162 — Recall preferred and avoided examples together (`v1.160.0`)](adr/0162-v1-160-0-contrastive-taste-recall.md)
- [ADR 0163 — Compare RSI failure signatures per tool call (`v1.161.0`)](adr/0163-v1-161-0-rsi-signature-watch.md)
- [ADR 0164 — Resume Plan Engine verification without redoing completed steps (`v1.162.0`)](adr/0164-v1-162-0-resume-plan-verification.md)

- [ADR 0165 — Rerun failing tests in the live REPL (`v1.163.0`)](adr/0165-v1-163-0-repl-failure-reruns.md)
- [ADR 0190 — Decomplect Telegram Flow Stream Accumulation & Preview Windowing (`v1.189.0`)](adr/0190-v1-189-0-stream-preview-decomplection.md)
- [ADR 0191 — Live REPL Namespace Dependency & Dependent Introspection (`v1.190.0`)](adr/0191-v1-190-0-repl-ns-deps-introspection.md)
- [ADR 0192 — Deterministic Taste Profile Hygiene Audit (`v1.191.0`)](adr/0192-v1-191-0-taste-profile-hygiene-audit.md)
- [ADR 0193 — Surface Recurring Failure Signatures in `rsi/analyze` & `rsi/propose!` (`v1.192.0`)](adr/0193-v1-192-0-rsi-failure-signature-opportunities.md)
- [ADR 0194 — Wire Structured Parent Checkpoint Handoffs into `spawn_subagent` (`v1.193.0`)](adr/0194-v1-193-0-subagent-checkpoint-handoff-wiring.md)
- [ADR 0195 — Topological Live Dependent Reload (`v1.194.0`)](adr/0195-v1-194-0-repl-reload-dependents.md)
- [ADR 0196 — Deterministic Best-of-N Candidate Ranking & Bad-Exemplar Drift Check (`v1.195.0`)](adr/0196-v1-195-0-taste-candidate-ranking.md)
- [ADR 0197 — Close the RSI Post-Fix Regression Feedback Loop (`v1.196.0`)](adr/0197-v1-196-0-rsi-fix-regression-loop.md)
- [ADR 0198 — Duration-Bounded H.264 Bitrate Cap & Bot API Fast-Path for Social Video (`v1.197.0`)](adr/0198-v1-197-0-social-video-bitrate-bound-and-fastpath.md)
- [ADR 0199 — Structured Live `find-doc` Introspection in `repl_eval` (`v1.198.0`)](adr/0199-v1-198-0-repl-inspect-find-doc.md)

## Active Subsystems & Audits
- [The Web Deck (Retired — ADR 0150)](webdeck.md) — historical architecture reference; deleted in `v1.144.0`.
- [Web Deck State-Machine Audit (2026-11-22)](audits/webdeck-state-machines-2026-11-22.md) — full 24-machine inventory and 15 UX/DX/AX decisions.
- [Multi-Writer & Datalog DB Gap Analysis (2026-11-22)](audits/multiwriter-db-gap-analysis-2026-11-22.md) — 5-way DB comparison, empirical DataScript SCI receipt, and zero-daemon native Datalog path.
- [Security vs. Robustness Gap Analysis (2026-11-24)](audits/security-vs-robustness-gap-analysis-2026-11-24.md) — 6 security-vs-robustness collisions and 5 calibrated fixes.
- [17-Point Runtime Robustness Gap Analysis (2026-11-24)](audits/robustness-17-gap-analysis-2026-11-24.md) — 17 verified runtime crash/corruption fixes across 12 namespaces.
- [Wave 2: 17 More Runtime Robustness Upgrades (2026-11-24)](audits/robustness-wave2-17-gap-analysis-2026-11-24.md) — 17 additional crash/corruption fixes across 14 namespaces.
- [Enforced REPL-Driven Development Gap Analysis (2026-11-27)](audits/repl-driven-development-gap-analysis-2026-11-27.md) — `repl_eval` tool, `:repl-gate`, and pre-write `edamame` syntax guard.
- [ShellBench Benchmark Audit (2026-12-04)](audits/shellbench-benchmark-2026-12-04.md) — long-horizon ShellBench evaluation and hillclimb findings.
- [Telegram Userbot Gap Analysis & Solutions (2026-12-14)](audits/theseus-telegram-userbot-gap-analysis-2026-12-14.md) — Bot API 9.x vs. OpenCrabs `grammers` spike vs. Hybrid `grammers 0.12` JSON sidecar architecture.
- [Code Mode Toolcalls Gap Analysis (2026-12-14)](audits/theseus-codemode-toolcalls-gap-analysis-2026-12-14.md) — 32-tool schema bloat (~6,881 tok/turn) vs. Cloudflare/Anthropic Code Mode vs. Theseus auto-generated `t/*` SCI SDK & `/codemode` modes.
- [Tool-Call Reduction & Harness Effectiveness Gap Analysis (2026-12-14)](audits/theseus-toolcall-reduction-effectiveness-gap-analysis-2026-12-14.md) — empirical audit of 15,850 live tool calls + 7 compound ACI & prefetching interventions.
- [Frictionless High-Utility Archetypes Gap Analysis (2026-12-15)](audits/archetypes-frictionless-utility-gap-analysis-2026-12-15.md) — why archetypes complected lens, persona, and permissions; 4-way scoring that selected the decomplected silent cognitive lens (ADR 0154).
- [RSI Knowledge Repair Risks](rsi-knowledge-repair-risks.md) — guardrails and failure modes for automated knowledge-corpus curation.
- [Hot-Code Reload](hot-reload.md) — opt-in launchd development supervisor (`THESEUS_HOT_RELOAD=1`).
- [Goal Runner × OpenCode Dogfood Ladder](opencode-dogfood.md) — dogfood contract pinned by `test/bb_agent/goal/phase9_opencode_dogfood_test.clj`.

## Gap Analysis (Benchmark Bar: OpenCrabs)
- [Theseus Current Gap Analysis & Delivery Ledger](GAP_ANALYSIS.md) — active audits, learnings, patterns, and verified receipts.
- [Theseus vs OpenCrabs v0.6.0 — Workflows, Tools & LLM Build Mechanics (2026-11-22)](gap-analysis-theseus-vs-opencrabs-2026-11-22.md) — deep side-by-side analysis against OpenCrabs `v0.6.0` (`8666ca2d9`).
