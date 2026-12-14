# AGENTS.md — Rules for Agents Working in This Repo

This repo is maintained by AI agents (daemon sessions, plan workers, sub-agents).
Every rule below is indexed to a real incident; the full ledger lives in
`docs/GAP_ANALYSIS.md`. Read this file before writing code here.

## Before You Start

1. **One clone per repo.** Before cloning, search the machine for an existing
   clone. The canonical clone is `/Users/moe/theseus/theseus`.
   A second clone is drift waiting to happen.
   *(Incident: a plan worker created a duplicate at `~/theseus`; historically
   `~/Desktop/rich-hickey-gap-analysis/theseus` also drifted before
   standardizing on `/Users/moe/theseus/theseus`.)*
2. **Check the tree before starting.** `git status` + look for HANDOFF notes.
   Parallel sessions work in this clone. Uncommitted work that isn't yours:
   read it, run the relevant suite against it, then absorb-after-verify or
   coordinate — never discard, never reimplement in parallel.
   *(Incidents: three worker collisions, every one resolved productively by
   verify-then-absorb.)*
3. **Fresh ground truth, every task.** Do not trust memory of file contents,
   branch state, or test counts — other sessions move the tree between turns.
   Re-read before every edit and every claim.

> **Boot & self-maintenance doctrine lives in the brain, not here.**
> `BOOT.md` is a breadcrumb to `../brain/knowledge/boot-and-self-maintenance.md`,
> which owns the boot ritual, when to write things down, the launchd/service
> lifecycle, and the upgrade path. Do not fork that doctrine into a second copy.

## Verification — Before Any Claim of Done

4. **Read the file, not the grep.** An absence claim ("X doesn't exist",
   "prices aren't tracked") requires a full read of the relevant file.
   *(Incident: the cost-table port was proposed because a token grep missed the
   pricing half of `usage.clj` — the machinery shipped in the repo's first
   commit, `62867f9`.)*
5. **Exit codes come from the command, never a pipe.** `bb test | tail` reports
   tail's exit code. Run the command bare, or `cmd; echo "exit=$?"` — a piped
   receipt is not a receipt. *(Incident: a false-green commit because a pipe
   masked exit 1; fixed forward in `f04310c`.)*
6. **Verify pushes with `git ls-remote`, not the push receipt.** A local crash
   can emit a push-shaped line after eating your commit.
   *(Incident: a signal-6 batch crash destroyed a CHANGELOG commit while the
   output still showed a push line; remote state was only settled by ls-remote.)*
7. **State changes are tool calls, not sentences.** "The PR is ready" is prose;
   `gh pr ready` is the action. Report only what a command returned.
   *(Incident: a merge attempt bounced off a draft PR a prior turn had called
   ready.)*
8. **Self-reports aren't receipts — including your own.** Verify absorbed or
   parallel work by re-running its suite yourself. Verify release/PR state with
   fresh queries before acting on it.
9. **`gh` field names: check before querying.** `gh release view` has no
   `isLatest` and no `target` (it's `targetCommitish`).
   *(Incidents: two failed verify queries, same class.)*

## Git Discipline

10. **Branch check before every commit.** `git branch --show-current` first.
    If a push returns "Everything up-to-date", you committed somewhere else —
    `git log -1 --all`, cherry-pick to the intended branch.
    *(Incident: a release stamp committed on a stale feature branch.)*
11. **Merge commits, never squash.** Delivery records cite SHAs; squash orphans
    every citation.
12. **Release ceremony, in order:** stamp the CHANGELOG
    (`## vX.Y.Z - YYYY-MM-DD`) → push → verify remote → annotated tag on the
    stamp commit → push tag → `gh release create` → verify with
    `gh release view --json tagName,isDraft,isPrerelease` + `git ls-remote` for
    the tag. Tag, changelog header, and release must name the same SHA.
    *(Incident: v0.2.0 shipped with its section still headed "Unreleased".)*

## Clojure Discipline (Babashka)

13. **Whole-file writes over paren surgery.** If a file is fully read, rewrite
    it whole rather than line-editing — paren-count drift is the top local
    failure mode. After structural edits, parse-check before running tests.
14. **One edit per file per batch.** Parallel edit calls to the same file race;
    the second write can silently not land. Serialize edits to one file.
    *(Incident: a call-site edit reported success while the old line survived.)*
15. **`=` is category-strict.** `(= 0.5 1/2)` is false — use `==` or coerce with
    `double` when comparing across notations. *(Incident: stats rate test.)*

## Tests and CI

16. **Red/green.** A failing test for the right reason before any implementation.
17. **Numbers are measured.** Test/assertion counts in CHANGELOGs and reports
    are summed from actual output (assertions are field 5 of each
    `Ran N tests containing M assertions` line), never arithmetic on remembered
    counts.
18. **LOC ceiling (project override active):** Default repo guideline is soft
    250, hard 500 per file (test files exempt); **ignored for this project per
    owner directive** (2026-11-21) so `wc -l` does not block fixes.
19. **Zero new dependencies:** Existing `bb.edn` dependencies (`com.github.kbosompem/bb-excel`
    `0.1.1`) and pods (`org.babashka/go-sqlite3`, `org.babashka/buddy` `0.3.4`) are
    grandfathered; any *new* dependency requires explicit owner approval.
20. **Gap analysis benchmark bar (owner directive, 2026-11-22):** Exclude
    `AlcaponeCoder` and `hermes-beam` from all gap analyses going forward.
    **The bar is OpenCrabs.**
21. **Web Deck cache & orthogonal visibility invariants (2026-11-29):**
    - Non-vendor static assets (`/css/*`, `/js/*`, `/`) MUST serve
      `Cache-Control: no-store, no-cache, must-revalidate, max-age=0` (Cloudflare
      turns plain `no-cache` into a 4-hour `max-age=14400` edge cache) AND
      `web.clj` stamps per-boot `?v=<epoch>` onto `/css/*.css` and `/js/main.js`
      in `index.html`. Verify live with `curl -sI` → `cf-cache-status: BYPASS`.
    - Any UI tab/pane switcher (e.g. mobile `setMobilePane`) MUST clear
      orthogonal hiding states (`body.focus-mode` and `col.hidden`) so tabs
      cannot render blank under persisted `localStorage` flags.
22. **Fix the class of defect, not the instance (owner directive, 2026-12-13).**
    A bug report is one sighting; the defect is the shape that produced it. On
    every bug: state the shape mechanically, enumerate every sibling site
    (sibling `cond` branches, other callers of the same helper, other modules
    reading the same data), fix at the highest seam that still knows enough,
    replay the exact input that failed, absence-gate the new guard (revert each
    fix, watch its test go red), and push the whole class in one commit whose
    message names the shape. **If no mechanical check ships, name the door still
    open** — never report "fixed" for a class that can still fire.
    *(Incident: `(name nil)` killed two goal watchers. Fixed in `a5c98fa`, then
    spot-welded again in `f49d9df`; the real seam — `log/read-edn` +
    `log/name-or` — only landed in `eca9112`, after finding the identical shape
    in a sibling branch, in `read-iterations` reachable from `run!`'s own catch
    block, in `status/summarize!`, and in `halt-result!`. Three commits for one
    defect. Doctrine: `brain/knowledge/class-of-defect-repair.md`.)*
23. **Sibling instance ≠ adjacent wart.** Rule 22 bounds rule 5 of
    `code-standards.md` (match the request exactly): the same defect found twice
    is still the request. A *different* nearby bug is reported, not absorbed.
24. **Goal Runner is retired (ADR 0138, `v1.127.0`).** Do not use, advertise,
    or wire `launch_goal`, `:build-goal` auto-hijack, or detached `bb goal`
    runs. All multi-step work runs inside normal turns via **Plan Engine v2**
    (`plan` tool: live Telegram Plan Card, step DAG `:depends-on`, `verify_cmd`,
    `verify_all_cmd`, shadow-git rollback, auto-escalation, `skip`/`add_step`,
    archive, and boot auto-resume) paired with **Beads** (`beads_task` /
    `.beads/tasks.edn`) for durable repo-level work tracking. `/goal <task>`
    rewrites seamlessly into a planned normal turn; `/plan` and `bb plan` are
    the inspection surfaces.
