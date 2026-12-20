# ADR 0223 — v2.22.0: SSRF-Safe URL Metadata Pre-Fetch (`link-preview`)

- **Date:** 2026-12-20
- **Status:** Accepted
- **Pillar:** Pillar 4 — Agent Effectiveness (ported from `openclaw/openclaw` `link-understanding`; zero new `bb.edn` deps, Rule 19)

## 1. Empirical Ground Truth

When an operator drops a GitHub repository URL or web link in Telegram or CLI, the agent typically burns 2–3 tool calls (`web_search` / `shell gh api` / `browser_read`) just to learn what the link points to.

## 2. Rich Hickey Gap Analysis

| Capability | OpenClaw (`link-understanding`) | Theseus `v2.21.0` | Theseus `v2.22.0` (`link_preview.clj`) |
|---|---|---|---|
| **Auto-extract URLs from prompt** | Yes | No | Yes (up to 2 `http(s)` URLs) |
| **GitHub repo structured metadata** | Generic scrape | Manual `gh` / `web_search` | Direct `api.github.com/repos/<o>/<r>` (stars, lang, description, topics) |
| **Generic HTML `<title>` + `<meta description>`** | Yes | Manual | Bounded first `16 KB` fetch (`1500 ms` timeout) |
| **SSRF / private-IP guard** | Gateway firewall | N/A | Strict pre-fetch block on `localhost`, `.local`, `.internal`, RFC1918 (`10/8`, `172.16/12`, `192.168/16`), loopback (`127/8`), link-local (`169.254/16`), IPv6 literals |
| **Prompt-injection data-taint envelope** | Varies | N/A | Always wrapped via `security/sanitize-untrusted-text {:tool "link_preview" :wrap? true}` |

## 3. Benefits, Tradeoffs & Complexity vs. Utility

| Design Choice | Complexity (1–5) | Utility (1–5) | Benefits | Tradeoffs & Mitigations |
|---|---:|---:|---|---|
| **Bounded (`<= 1500 ms`, `<= 2` URLs) SSRF-safe prefetch in `enrich-turn-context`** | 1 | 4 | Saves 2–3 tool calls on URL-bearing prompts; 0 ms cost when prompt has no URLs | Opt-in via `:link-preview/enabled?` (or injectable `:link-preview/fetcher`) so offline unit tests never hit the network |

## 4. False-Positive & Latency Risk Check

- **Zero cost on non-URL prompts:** `extract-urls` returns `[]` in microseconds; no HTTP call is made.
- **Fail-open:** Timeouts or HTTP errors return `nil` silently without ever breaking a turn.

## 5. Recommendation

Create `src/bb_agent/link_preview.clj`, wire into `autonomy_wiring/enrich-turn-context`, add `test/bb_agent/link_preview_test.clj` (registered in `bb.edn`), and add deterministic chaos probe `:link-preview-blocks-ssrf-and-envelopes-fetched-metadata` (`257/257`).
