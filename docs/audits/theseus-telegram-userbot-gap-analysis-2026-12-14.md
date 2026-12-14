# Rich Hickey Gap Analysis: Theseus Telegram Userbot Solutions (`2026-12-14`)

- **Benchmark Bar:** OpenCrabs (`~/.opencrabs/projects/tg-userbot-spike`, Rust `grammers 0.10.0`) — per `AGENTS.md` Rule 20.
- **Current Theseus Baseline (`v1.127.0`):** 20 Babashka Bot API modules (`src/bb_agent/telegram_*.clj`); **zero** MTProto / userbot code.
- **External Versions Verified (2026-12-14):**
  - `grammers-client` (Rust pure MTProto 2.0): **`0.12.0`** (Rust 2024 edition; sans-I/O `grammers-mtproto`, SQLite session persistence, automatic minor floodwait handling, raw TL access).
  - Telegram Bot API: **`9.0`–`9.3+`** (`BusinessBotRights`, native `ChecklistTask`, Forum Topics in private chats, `sendMessageDraft` streaming).
  - Local Bot API Server: lifts 20 MB / 50 MB file caps to 2 GB, but remains bound by Bot API visibility/history/topic restrictions.

---

## 1. The Actual Gap: Bot API vs. MTProto Userbot vs. OpenCrabs Bar

Bot API is safe (zero account ban risk) and already covers 95% of Theseus's conversational loop. Seven concrete capabilities remain **physically impossible** on Bot API alone:

| Capability | Theseus (`v1.127.0`, Bot API) | Bot API 9.3+ / Local Server | OpenCrabs Bar (`tg-userbot-spike`) | Proposed Theseus Hybrid (Bot API 9.3 + `grammers 0.12` Sidecar) |
|---|---|---|---|---|
| **1. Enumerate forum topics** (`channels.getForumTopics`) | Impossible | Impossible | Supported (`topic_split plan`, prose stdout) | Supported (structured JSON `topics <chat>`) |
| **2. Read/search chat history** (pre-join / arbitrary range) | Impossible (live buffer only) | Impossible | Partial (`rcns_check` / `topic_split` hardcoded) | Full read-only `history` & `search` with pagination |
| **3. Large files (>20 MB DL / >50 MB UL, up to 2 GB)** | Capped at 20 MB / 50 MB | 2 GB only with Local Bot API daemon | Supported (`tgdl` / `tgupload` bins) | Supported (`download` / `upload`, 2 GB native) |
| **4. List user dialogs, folders & channels** | Impossible | Impossible | Not exposed as reusable CLI | Supported (`dialogs` JSON) |
| **5. Bulk topic→channel split / forwarding** | Impossible | Impossible | Supported (`topic_split`, count-based resume, hardcoded `PREFIX`) | Supported (parameterized CLI, count-based resume, FloodWait governor) |
| **6. Channel/admin/invite ops** | Bot must already be admin | Bot must already be admin | Supported (`channels`, `invites`, `admin`, `rename`, `cleanup`) | Supported, operator-approval gated (`approval.clj`) |
| **7. Live user-account event stream** | Bot updates only | Business connections only | Supported (`watch` bin, log file) | Supported (`watch` JSONL stream) |
| **8. Single-owner session lock (`AUTH_KEY_DUPLICATED` guard)** | N/A | N/A | Manual prose rule (`pgrep -f`) | Mechanical `flock` lock on `userbot.session` |
| **9. Structured agent tool + fail-closed approval tiers** | N/A | N/A | Shell-out + prose skills (`userbot-login`, `tg-topic-split`) | Typed `tg_userbot` tool (Tier 1 read-only vs Tier 2 mutating vs Tier 3 destructive) |
| **10. Streaming drafts & native checklists (zero ban risk)** | Edit-in-place HTML cards | `sendMessageDraft` + `ChecklistTask` | Not used | Adopted on Bot API side — never wastes userbot quota on chat replies |

### Feature-Difference Explanations
- **Why Bot API cannot enumerate forum topics or read history:** Telegram intentionally isolates bots to updates received *after* joining (and privacy mode hides non-command group messages unless admin). Only an MTProto user session can call `channels.getForumTopics`, `messages.getHistory`, `messages.search`, and `messages.getDialogs`.
- **Why OpenCrabs' spike is a proof-of-concept, not a clean kernel:** `~/.opencrabs/projects/tg-userbot-spike` proved `grammers` works reliably on Moe's real workloads (15,882-message topic split, 2 GB uploads/downloads), but it complects session path (cwd-relative `userbot.session`), config (`keys.toml`), hardcoded `PREFIX` strings, and prose stdout with no file-lock preventing `AUTH_KEY_DUPLICATED` crashes when two commands overlap.
- **Why keeping Bot API as the primary channel is non-negotiable:** Automating a personal Telegram account carries permanent ban risk if spammed or run hot. Every ordinary reply, Plan Card, and streaming response MUST stay on Bot API (upgraded with Bot API 9.x features); MTProto is strictly an on-demand specialist tool.

---

## 2. Solution Options: Benefits & Trade-offs

| Option | Architecture | Benefits | Trade-offs & Risks |
|---|---|---|---|
| **A. Pure Babashka MTProto 2.0** | Implement AES-IGE, DH auth, TL schema codegen, DC migration in `.clj` | Zero external binaries | Extreme complexity (10k+ LOC), constant TL layer breakage, crypto pitfalls. Complects transport with agent. |
| **B. Native TDLib (`libtdjson`) Pod** | Compile C++ TDLib + custom Babashka pod/JNI | Official Telegram library, local SQLite cache | Violates Rule 19 (new pod dep), brutal C++ build/macOS signing, 200+ MB RAM, opaque async state machine. |
| **C. Local Bot API Server** | Self-host `telegram-bot-api` C++ binary + point `base-url` at localhost | Zero ban risk, lifts file cap to 2 GB, drop-in HTTP | Solves only 1 of 7 gaps (still no history, no topic listing, no dialogs, no channel creation/forwarding). |
| **D. Direct Wrapper on OpenCrabs Spike** | `bb-agent.userbot` shells out to `~/.opencrabs/projects/tg-userbot-spike/target/release/*` | Works in 2 hours, zero new deps, reuses existing `userbot.session` | Inherits prose output, cwd-relative session coupling, hardcoded `PREFIX`, no `history`/`dialogs`/`search` verbs, `grammers 0.10.0`. |
| **E. Hybrid: Bot API 9.x + Thin `grammers 0.12` JSON Sidecar (`theseus-tg-userbot`) + `bb-agent.userbot`** | Single compiled Rust binary (`grammers 0.12.0`) emitting strict JSON on stdout with mechanical `flock` + FloodWait governor, wrapped by a <250 LOC Babashka adapter + Day-1 bridge to existing session | **Zero new `bb.edn` deps** (Rule 19); clean data boundary (JSON over stdio); mechanical `AUTH_KEY_DUPLICATED` prevention; tiered approval gates; full 7/7 gap closure; keeps 95% traffic ban-safe on Bot API 9.x | Requires Rust toolchain (`cargo`, already installed on this Mac) for sidecar builds; requires careful credential hygiene (`0600` files, never CLI args). |

---

## 3. Complexity vs. Utility Matrix

| Option | Implementation Complexity | Maintenance Complexity | Ban / Safety Risk | Gap Closure (of 7) | Utility / Complexity Ratio |
|---|---|---|---|---|---|
| **A. Pure Babashka MTProto** | Very High (months) | Extreme | High | 7/7 (eventually) | Terrible — Reject |
| **B. TDLib (`libtdjson`) Pod** | High (weeks) | High | Low-Med | 7/7 | Poor — Reject |
| **C. Local Bot API Server** | Low (1 day) | Medium (daemon) | Zero | 1/7 | Low — Optional add-on only |
| **D. Wrap OpenCrabs Spike As-Is** | Very Low (2 hours) | Medium (fragile prose) | Medium (no lock/governor) | 4/7 | Good for Day-1 bridge only |
| **E. Hybrid Bot API 9.x + `grammers 0.12` JSON Sidecar** | **Low-Med (1–2 days)** | **Low** (single crate, JSON contract) | **Low** (Bot API default + FloodWait governor + approval tiers) | **7/7** | **Highest — Adopt** |

---

## 4. Weighted Recommendation

**Weights:** Power & New Capabilities (**40%**) · Simplicity & Low Coupling (**30%**) · Safety / Ban Resistance (**20%**) · Delivery Speed (**10%**).

| Option | Power (40%) | Simplicity (30%) | Safety (20%) | Speed (10%) | Weighted Score |
|---|---|---|---|---|---|
| A. Pure Babashka MTProto | 7 | 1 | 4 | 1 | **4.0** |
| B. TDLib Pod | 9 | 3 | 7 | 3 | **6.2** |
| C. Local Bot API Server | 2 | 7 | 10 | 8 | **5.7** |
| D. Wrap OpenCrabs Spike | 6 | 6 | 5 | 10 | **6.2** |
| **E. Hybrid Bot API 9.x + `grammers 0.12` JSON Sidecar** | **10** | **9** | **9** | **8** | **9.3 (Winner)** |

### Actionable Rollout Plan (Incremental, Rich Hickey Path)

1. **Phase 1 — Clojure Seam & Safety Envelope (`src/bb_agent/userbot.clj`, <250 LOC, zero new `bb.edn` deps):**
   - Pure data contract: Babashka invokes a single configurable sidecar binary (`:userbot/bin`, default `/Users/moe/.local/bin/theseus-tg-userbot`), passing creds via `0600` file path (`THESEUS_USERBOT_CONFIG`, never CLI args!) and session via explicit `--session /Users/moe/theseus/state/userbot/session.sqlite`.
   - **Mechanical `flock` lock** around every invocation (prevents `AUTH_KEY_DUPLICATED` forever).
   - **3-Tier Approval Policy** wired into `bb-agent.tool`:
     - *Read-only* (`whoami`, `dialogs`, `topics`, `history`, `search`, `download`): allowed in normal turns.
     - *Mutating* (`upload`, `forward_batch`, `create_channel`, `invite_link`, `promote_admin`): requires operator approval (`approval.clj`).
     - *Destructive* (`delete_channel`, `delete_messages`): explicit per-call operator confirmation only; never auto-approved.
   - **Credential shape validator** (pure Clojure, adapted from `userbot-login` skill: `api_id` digits, `api_hash` 32 hex, `phone` `+[0-9]{10,15}`; redacts `api_hash` and 2FA password from all logs/receipts).
2. **Phase 2 — Minimal Rust `grammers 0.12` JSON Sidecar (`ops/tg-userbot/`):**
   - Single binary `theseus-tg-userbot` with strict JSON stdout and built-in **FloodWait & Pacing Governor** (per-method token bucket, automatic `FLOOD_WAIT` + 300s safety buffer, max-batch cap).
   - Subcommands: `login` (file-poll code/2FA roundtrip), `whoami`, `dialogs`, `topics`, `history`, `search`, `download`, `upload`, `topic-split` (parameterized `--prefix`, `--exclude`, count-based resume).
   - Can migrate/import the existing authorized `~/.opencrabs/projects/tg-userbot-spike/userbot.session` so no re-login is needed unless desired.
3. **Phase 3 — Bot API 9.x Zero-Ban Upgrades (`src/bb_agent/telegram_*.clj`):**
   - Wire `sendMessageDraft` for smooth token streaming and native `ChecklistTask` / private-chat forum topics so the Bot API handles 100% of conversational UX with zero userbot ban exposure.
4. **Phase 4 — Chaos Probes & Certification:**
   - Add deterministic chaos probes for credential redaction, `flock` contention rejection, approval-tier enforcement on mutating/destructive verbs, and malformed sidecar JSON resilience (`bb certify` 100/100).

---

## 5. Addendum: Alternatives to `grammers` & Native Babashka Viability Audit

### 5.1 Can Theseus Build a 100% Native Babashka MTProto 2.0 Userbot?

**Empirical Host Probe (2026-12-14, `bb -e`):**
Verified live that Babashka already exposes every low-level cryptographic and transport primitive required by MTProto 2.0 with **zero new dependencies**:
- `javax.crypto.Cipher` (`AES/ECB/NoPadding` → ~25 LOC for AES-IGE) — **available (`true`)**
- `java.security.MessageDigest` (`SHA-1`, `SHA-256`) — **available (`true`)**
- `java.math.BigInteger` (`modPow` for 2048-bit DH + Pollard's rho `pq` factorization) — **available (`true`)**
- `java.net.Socket` + `java.nio.ByteBuffer` (TCP Abridged / Intermediate framing) — **available (`true`)**

**Verdict: Technically Possible, Operationally Non-Viable.**

| Dimension | Reality of Native Babashka MTProto 2.0 | Why It Fails the Rich Hickey Bar |
|---|---|---|
| **Transport & Crypto State Machine** | ~1,200–1,800 LOC: DH auth key exchange, SRP 2FA, AES-IGE, `msg_id` monotonicity, server salt rotation, `bad_msg_notification` resync, `msg_container`, `gzip_packed`, DC migration (`PHONE_MIGRATE_X` / `FILE_MIGRATE_X`). | A single off-by-one byte or naive reconnect loop causes silent TCP drops, `AUTH_KEY_UNREGISTERED`, or **personal account bans**. |
| **The TL Schema Cliff (The Real Killer)** | Telegram's Type Language (TL) schema has **2,000+ constructors** and bumps layers (`180 → 200+`) every few months. Even "minimal" `messages.getHistory` on a real group chat must deserialize nested `Message`, `MessageMedia`, `Document`, `DocumentAttribute`, `Photo`, `User`, `Chat`, `Channel`, `MessageReplyHeader`, `MessageFwdHeader`, `Peer`, etc. (**80–120+ constructors**). | TL is a length-unprefixed binary stream: **one unknown constructor mid-payload desyncs the entire buffer and crashes the decode**. Maintaining a hand-rolled TL parser or custom Clojure TL compiler is a standalone library project, not a Theseus feature. |
| **Clojure Ecosystem Check** | Zero maintained pure-Clojure or Babashka MTProto 2.0 libraries exist in 2025/2026 (existing Clojure libs like `clj-tg-bot-api` and `telegrambot-lib` are HTTP Bot API only). | You would own 100% of upstream Telegram protocol churn alone. |

**Bottom line on Native:** Do **not** build a native Babashka MTProto stack unless you explicitly want to maintain a full TL-to-Clojure codegen compiler as a separate open-source project. Keep Babashka as the **data-oriented control plane** (`bb-agent.userbot` + `approval.clj` + `flock` + JSON contract) and delegate raw MTProto bytes to a tiny compiled sidecar.

---

### 5.2 Alternatives to `grammers` (Rust) — Feature, Host & Trade-off Matrix

Host toolchain audit (2026-12-14): **`cargo` installed** (`/Users/moe/.local/bin/cargo`), **`bun` installed** (`/Users/moe/.bun/bin/bun`), **`node` installed**, **`go` missing**, **`tdlib` not installed**, **Python prohibited** (`brain/20-owner.md`).

| Alternative | Language / Runtime | Host Ready? | Memory / Binary Footprint | TL Schema Freshness | FloodWait & DC Migration | Reuses Existing Session? | Verdict |
|---|---|---|---|---|---|---|---|
| **`grammers 0.12`** *(Baseline)* | Rust (pure MTProto 2.0) | **Yes (`cargo`)** | ~6–10 MB single binary, ~10 MB RAM | High (active `0.12.0`, Rust 2024) | Built-in minor floodwait + raw TL | **Yes** (same `grammers` SQLite session family) | **#1 — Best fit on this host** |
| **`mtcute`** | TypeScript on **Bun** | **Yes (`bun`)** | ~50 MB RAM (or `bun build --compile` ~60 MB bin) | **Excellent** (tracks latest layers fast) | Built-in, ergonomic, modern | No (fresh login) | **#2 — Best non-Rust alternative** (fast iteration, Bun-native, no `npm`) |
| **`gotd/td`** | Go (pure MTProto 2.0) | No (`go` missing) | **~150 KB/client RAM**, ~12 MB static bin | **Excellent** (full codegen TL) | **Best-in-class** middleware + DC migrate | No (fresh login) | **#3 — Best if Go is installed** (steepest low-level ergonomics) |
| **`TDLib` (`libtdjson`)** | C++ + JSON C-ABI | No (`tdlib` missing) | Heavy (~50 MB lib, 150–300 MB RAM) | Official (Telegram-maintained) | **Gold standard** (official client engine) | No (TDLib DB) | Overkill for CLI agent tool; best only for full offline GUI/sync daemon |
| **`GramJS`** | TS/JS (Telethon port) | Yes (`bun`) | Moderate (~80 MB RAM) | Slower than `mtcute` | Good | No | Superseded by `mtcute` — skip |
| **`Telethon` / `Hydrogram`** | Python | **Prohibited** | Moderate | High | Mature | No | **Disqualified** (Python hard-banned in Theseus) |
| **Native Babashka MTProto** | Clojure / `bb` | Yes (`bb`) | Zero extra binary | Manual / unmaintained | Manual | No | **Not viable** (TL schema cliff + ban risk) |

### 5.3 Weighted Scoring (Alternatives to `grammers`)

Weights: **Protocol Reliability & TL Freshness (35%)** · **Simplicity & Zero-Friction Integration (30%)** · **Host Readiness & Footprint (20%)** · **Ban Safety (15%)**.

| Candidate | Reliability/TL (35%) | Simplicity (30%) | Host/Footprint (20%) | Ban Safety (15%) | Weighted Score |
|---|---|---|---|---|---|
| **`grammers 0.12` (Rust sidecar)** | 8.5 | 8.5 | **10.0** | 8.5 | **8.80 (#1)** |
| **`mtcute` (Bun TS sidecar)** | **9.5** | **9.0** | 7.5 | 8.5 | **8.80 (Tied #1 if avoiding Rust)** |
| **`gotd/td` (Go sidecar)** | **9.5** | 6.5 | 7.5 | 9.0 | **8.13 (#3)** |
| **`TDLib` (`libtdjson` daemon)** | **10.0** | 4.5 | 4.0 | **10.0** | **7.15 (#4)** |
| **Native Babashka MTProto 2.0** | 2.0 | 2.0 | 10.0 | 3.0 | **3.75 (Reject)** |

### 5.4 Decision Rule
- **Pick `grammers 0.12` (Rust)** if you want the **smallest static binary (~8 MB), zero JS dependency tree, and continuity with your battle-tested OpenCrabs spike**.
- **Pick `mtcute` on `bun`** if you specifically want to **ditch Rust/Cargo compile times** and get the fastest-moving TL schema + highest-level TypeScript ergonomics (`bun build --compile` still gives a single executable, and `bun` is already installed).
- **Do NOT write native Babashka MTProto** — Babashka has the crypto/socket primitives, but the 2,000-constructor TL schema and binary desync/ban surface make it pure incidental complexity.

