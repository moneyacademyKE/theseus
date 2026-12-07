# ADR 0109 — v1.93.0: Single-Pass Early-Stop `search` (`Files/readAllBytes` + In-Memory NUL Check) & Sound `subtree-may-contain-secrets?` Short-Circuit

- **Status:** Accepted
- **Date:** 2026-12-07
- **Release:** `v1.93.0`
- **Pillar:** Pillar A — Speed & Hot-Path Profiling
- **Benchmark Bar:** OpenCrabs (excluding `AlcaponeCoder` and `hermes-beam` per `AGENTS.md` Rule 20)

## Context & Empirical Profile (`v1.92.0`)

Profiling Theseus's real tool hot paths across `/Users/moe/theseus/theseus` (`1,043` regular files) revealed why `search` and `list_files` dominated local tool latency:

| Phase / Benchmark (`v1.92.0`) | Measured Cost | Root Cause |
|---|---|---|
| `search rare (full repo)` | `95.6733 ms/op` | Opens every file **twice** (`binary-file?` `FileInputStream` = `47.86 ms` + `slurp` = `53.65 ms`) + `1,043` `realpath` syscalls (`protected-secret-path?` = `11.76 ms`) + redundant `fs/regular-file?` / `fs/size` / `fs/directory?` / `fs/components` checks already answered by `walk-file-tree` |
| `search common (capped: "defn")` | `65.9892 ms/op` | `glob-files` eagerly runs `binary-file?` (`FileInputStream` open + 512B read) across **all `1,043` files** before `search!` even begins scanning the first file or hitting the `50`-match cap |
| `search files_only (capped: "defn")` | `60.9594 ms/op` | Same eager `1,043`-file `binary-file?` pre-scan before stopping at `50` files |
| `list_files (full repo)` | `15.0449 ms/op` | Calls `fs/regular-file?` + `protected-secret-path?` (`fs/canonicalize` `realpath`) on every single file even when the canonical search root cannot possibly contain any protected secret path |

## Rich Hickey Gap Analysis

### Feature & Architecture Comparison Matrix

| Capability | OpenCrabs | Claude Code / OpenCode | Theseus `v1.92.0` | Theseus `v1.93.0` |
|---|---|---|---|---|
| File walk attributes reuse | `walkdir` / `ignore` crate (`DirEntry` metadata) | `ripgrep` native `DirEntry` | Ignores `BasicFileAttributes`, re-`stat`s every file | **Reuses `BasicFileAttributes`** (`.isRegularFile`, `.isSymbolicLink`, `.size`) |
| Binary file detection during search | Single read buffer NUL scan | Single read buffer NUL scan | Separate `FileInputStream` open #1 across all files + `slurp` open #2 | **Single `Files/readAllBytes` + in-memory 512B NUL check** |
| Early termination on match cap | Stops walking/reading at cap | Stops at cap | Eagerly opens all files in `glob-files` before matching | **Lazy per-file read + early stop** at `(inc cap)` |
| Secret-path enforcement on walk | Path filter | Ignore/deny filter | Per-file `fs/canonicalize` (`realpath`) on every file | **Sound `subtree-may-contain-secrets?` short-circuit** for non-symlinks + full `protected-secret-path?` for symlinks & secret-overlapping roots |

### Benefits & Tradeoffs

| Optimization | Benefits | Tradeoffs / Risks |
|---|---|---|
| `path/subtree-may-contain-secrets?` | Eliminates `O(files)` `realpath` syscalls in `search` and `list_files` when walking normal codebases | Must ALWAYS fall back to per-file `protected-secret-path?` for symlinks (`(.isSymbolicLink attrs)`) and whenever `base-canon` overlaps or contains any protected root (`config/home`, `~/.ssh`, `~/.gnupg`, `user.home`) |
| Single-pass `read-searchable-text` (`Files/readAllBytes` + 512B NUL check) | Cuts file opens in half (1 open instead of 2), zero redundant `checked-read-path` `stat` | Reads raw bytes into a byte array before NUL check (bounded by `common/max-read-bytes`, already checked via `(.size attrs)` before reading) |
| Lazy file scanning + early exit on `(inc cap)` | Eliminates scanning remaining ~1,000 files once `cap` matches are found (`5–10×` faster on common queries) | None — exact same match cap (`common/max-search-results`), exact same `:truncated?` signal, exact same match payload |

### Complexity vs. Utility Matrix

| Option | Complexity | Utility | Verdict |
|---|---|---|---|
| Shell out to external `rg` binary | Medium (external binary dependency, loses `with-redefs [config/home ...]` and symlink secret-path parity) | High | Reject — breaks zero-dep & security parity |
| In-memory persistent file content cache | High (invalidation complexity, RAM footprint) | Medium | Reject — unnecessary complexity |
| `subtree-may-contain-secrets?` + `BasicFileAttributes` + single-pass `Files/readAllBytes` lazy search | Low (~45 LOC across `path.clj` & `file.clj`, zero new deps) | Very High (2×–10× faster `search` & ~2.5× faster `list_files` with 100% security parity) | **Adopt** |

### Security & Parity Invariants

1. **Symlink jail parity:** Inside `walk-file-tree` (which uses `NOFOLLOW_LINKS`), symlinks have `(.isSymbolicLink attrs) == true` and ALWAYS run `path/protected-secret-path?`, so a symlink inside a normal repo pointing to `~/.ssh/id_ed25519` or `config.edn` is still strictly refused/skipped in both `search` and `list_files`.
2. **Dynamic `config/home` parity:** `subtree-may-contain-secrets?` queries `(protected-roots-for (str (config/home)) (System/getProperty "user.home"))`, so `with-redefs [config/home ...]` in tests and custom `THESEUS_HOME` directories work identically.
3. **Binary file parity:** `bytes-binary?` inspects the exact same first 512 bytes for a NUL byte (`0`) as `path/binary-file?`.

## Decision

1. Add `subtree-may-contain-secrets?` in `src/bb_agent/tool/path.clj`.
2. Upgrade `glob-files`, `search-file`, `file-matches?`, `search!`, and `list-files!` in `src/bb_agent/tool/file.clj` to reuse `BasicFileAttributes`, short-circuit `protected-secret-path?` safely for non-symlink files when `subtree-may-contain-secrets?` is `false`, and read each candidate file at most once via `Files/readAllBytes` + in-memory 512B NUL check lazily until `(inc cap)` is reached.
3. Add Red/Green parity & symlink-security tests in `test/bb_agent/v193_search_and_list_files_fastpath_test.clj` and 2 deterministic chaos probes in `src/bb_agent/chaos_probes_v178.clj` (bringing the chaos suite to **154 probes**).

## Empirical Before/After Micro-Benchmarks (1,043-file Repo)

| Benchmark | Before (`v1.92.0`) | After (`v1.93.0`) | Speedup |
|---|---|---|---|
| `search` rare (full repo) | `95.6733 ms/op` | `40.8221 ms/op` | **2.34×** |
| `search` common (capped: `"defn"`) | `65.9892 ms/op` | `12.7651 ms/op` | **5.17×** |
| `search` `:files_only true` (capped: `"defn"`) | `60.9594 ms/op` | `8.1412 ms/op` | **7.49×** |
| `list_files` (full repo) | `15.0449 ms/op` | `4.0002 ms/op` | **3.76×** |
