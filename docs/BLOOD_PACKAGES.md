# Blood package adoption ledger

Owner directive (2026-12-31, topic `theseus`): the pure-Blood package set
`binfmt pdf mermaid regex jwt cbor msgpack toml yaml http color xml` plus
`blood-browser`.

This page is measured ground truth for that move: what the toolchain advertises,
what its resolver actually returns, which Theseus seam each package replaces, and
what we deliberately did not do. No aspirational rows.

## Toolchain

`blood 0.0.28 (#43475fb3, store vintage #b6a0044a)`. First-party catalog of 128
entries, read offline (`blood pkg search` — searches the built-in first-party
catalog offline, no workspace needed).

## Resolution receipts

Scratch workspace `state/blood-pkgs/`, manifest pinned `toolchain: "0.0.28"`, via
`blood pkg add <name> --dry-run`. Every dep resolves from source `.Blood` at
version `0.1.0`, content hash `c3b7430d145e`.

| Package | Catalog marker | Dry run | Transitives |
|---|---|---|---|
| `binfmt` | pure | would add | — |
| `pdf` | pure | would add | — |
| `mermaid` | pure | would add | `color`, `xml` |
| `regex` | pure | would add | — |
| `jwt` | early · pure | would add | `crypto` |
| `cbor` | early · pure | would add | — |
| `msgpack` | early · pure | would add | — |
| `toml` | pure | would add | — |
| `yaml` | early · pure | would add | — |
| `http` | caps Clock, Fs, Net, Process, Random, Scheduler | **refused** | needs `--caps` grant |
| `color` | pure | would add | — |
| `xml` | pure | would add | — |

Eleven of twelve resolve with no further decision. `http` differs in kind, not
degree:

```text
pkg: authority approval required (no files modified)
  direct dependency 'http' requires caps: [.Clock, .Fs, .Net, .Process, .Random, .Scheduler]
  transitive dependency 'schedule'   (via http -> schedule)  requires caps: [.Clock]
  transitive dependency 'tls'        (via http -> tls)       requires caps: [.Fs]
  transitive dependency 'tls.io'     (via http -> tls.io)    requires caps: [.Fs, .Net]
```

Our seven kernels declare `Fs` / `Process` / `Stdio` and nothing else. Granting
`.Net` to a kernel is a security-posture change, not a dependency bump: it turns a
file-and-subprocess tool into one that can open sockets. Deferred to its own
decision.

## `blood-browser` is not a package

`blood pkg search browser` returns exactly two rows:

```text
ui.android  [ffi (via dep)]  the Android and browser hosts  (blood pkg add ui.android)
ui.web      [pure]           the Android and browser hosts  (blood pkg add ui.web)
```

No catalog entry, local binary, or repo artifact named `blood-browser` exists on
this box. The browser host in this ecosystem is the **pure** package `ui.web`; the
Android host reaches FFI through a dependency. If `blood-browser` means something
else — a standalone project, or the BrowserOS reader behind our `browser_read`
tool — that is the one open question here, and the only unverified item on this
page.

## What we would actually replace

| Package | Theseus seam today | Shape |
|---|---|---|
| `pdf` | `src/bb_agent/telegram_extract.clj:111` | shells out to `pdftotext` |
| `mermaid` | `src/bb_agent/repl_flowbook.clj:106,110,123` | emits a Mermaid block, rendering deferred to a client |
| `regex` | `src/bb_agent/coordinates.clj`, `blood_coords` | per-file host reader, no shared matcher |

The `docx` / `xlsx` hits in `telegram_extract.clj` stay on `bb-excel`. Nothing in
the 128-entry catalog covers the OOXML spreadsheet and word shapes we consume —
`csv`, `proto`, `parquet` and `arrow` exist; `xlsx` does not.

`jwt`, `cbor`, `msgpack`, `toml`, `yaml`, `color`, `xml` and `binfmt` have **no live
Theseus seam**. The `jwt` hit at `src/bb_agent/policy.clj:174` is a string in a
policy table, not a JWT implementation. Adopting these adds capability; it does not
delete code, and must not be sold as a simplification.

## Adoption order

1. **`pdf` first.** Pure, resolves, and removes an external binary (`pdftotext`) from
   an attachment hot path — the only row that deletes code rather than adding a
   feature. Gate: extracted-text parity against current `pdftotext` output on a fixed
   corpus of real attachments, replayed as a regression test.
2. **`mermaid` second**, because `repl_flowbook` currently hands rendering to a
   client; an in-process SVG layout kills that hand-off. Transitives `color` and
   `xml` land for free.
3. **`binfmt`, `regex`, then the codecs** (`cbor`, `msgpack`, `toml`, `yaml`) as
   kernel candidates, each judged by the crossover rule in
   `knowledge/blood-vs-babashka-scripting.md`. A package earns a native kernel only
   if measured latency justifies it, not because it exists.
4. **`jwt` blocked on audit.** It pulls `crypto`, and the toolchain's own skill text
   says: `std.crypto`, `std.hash` BLAKE3, and crypto/TLS packages are unaudited;
   **not for production**. Unaudited crypto does not go on the policy path.
5. **`http` blocked on the cap decision** (`.Net` + owner sign-off).

## Deliberately not built

- No `package.lock` written into any shipped kernel manifest. Dry runs ran in a
  scratch workspace so adoption is decided per kernel, not as a blanket repin.
- No `.Net` cap granted anywhere.
- No `xlsx`/`docx` migration: the catalog does not cover it, and pretending
  otherwise would be the tidy-story failure mode.

## Verification

```sh
blood --version
blood pkg search | wc -l                                     # 128
blood pkg search browser                                     # ui.web, ui.android only
cd state/blood-pkgs && blood pkg add mermaid --dry-run       # pulls color + xml
blood pkg add http --dry-run                                 # authority approval required
```
