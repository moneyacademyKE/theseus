# Blood package adoption ledger

Owner directive (2026-12-31, topic `theseus`): the pure-Blood package set
`binfmt pdf mermaid regex jwt cbor msgpack toml yaml http color xml` plus
`blood-browser`.

This page is measured ground truth for that move: what the toolchain advertises,
what its resolver actually returns, which Theseus seam each package replaces, and
what we deliberately did not do. No aspirational rows.

## Toolchain

`blood 0.0.28 (#43475fb3, store vintage #b6a0044a)`. First-party catalog of 128
entries, read offline (`blood pkg search` searches the built-in first-party catalog
offline; no workspace needed).

## Resolution receipts

Scratch workspace `state/blood-pkgs/`, manifest pinned `toolchain: "0.0.28"`, via
`blood pkg add <name> --dry-run`. Eleven resolve from source `.Blood` at version
`0.1.0`, content hash `c3b7430d145e`:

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
| `color` | pure | would add | — |
| `xml` | pure | would add | — |
| `http` | caps Clock, Fs, Net, Process, Random, Scheduler | **refused** | see below |

Ten of those are unconditionally adoptable. `http` and `ui.web` are different in
kind, not degree, and both refuse even after you try to grant what they name.

### `http`: naming the caps is not sufficient

Plain dry run:

```text
pkg: authority approval required (no files modified)
  direct dependency 'http' requires caps: [.Clock, .Fs, .Net, .Process, .Random, .Scheduler]
    flags:    --caps Clock,Fs,Net,Process,Random,Scheduler
```

The tool suggests the flag. Running exactly the suggested flag still fails — it
clears the direct dependency and then refuses on the transitives, which need their
own grants:

```text
pkg: authority approval required (no files modified)
  transitive dependency 'schedule' (via http -> schedule) requires caps: [.Clock]
    grants:   Grant { via: ["http", "schedule"], source: .Blood, caps: [.Clock] }
  transitive dependency 'tls'      (via http -> tls)      requires caps: [.Fs]
  transitive dependency 'tls.io'   (via http -> tls.io)   requires caps: [.Fs, .Net]
```

So `http` is not one decision, it is four: the direct grant plus three transitives,
and two of them want `.Net`. Our seven kernels declare `Fs` / `Process` / `Stdio`
and nothing else. Granting `.Net` turns a file-and-subprocess tool into one that can
open sockets — a security-posture change, not a dependency bump.

### `ui.web` — the browser host — is labeled pure and is not pure in practice

The catalog advertises `ui.web [pure]`. Its dry run disagrees:

```text
pkg: authority approval required (no files modified)
  transitive dependency 'ui' (via ui.web -> ui) requires allow_ffi: true
    (ffi (13 c_sources, 20 libs)),
    allow_callbacks: ["blood_ui_live_relayout_cb"]
    grants:   Grant { via: ["ui.web", "ui"], source: .Blood, allow_ffi: true, ...
```

A pure-language label on the package you asked for, an FFI dependency underneath it
— 13 C sources, 20 link libs, plus a live-relayout callback granted into the graph.
Every kernel we ship is FFI-free. Adopting the browser host means adopting C
libraries and an inbound callback, which is a bigger posture change than adding a
dependency, and the catalog line does not tell you.

## `blood-browser` is not a package

`blood pkg search browser` returns exactly two rows:

```text
ui.android  [ffi (via dep)]  the Android and browser hosts  (blood pkg add ui.android)
ui.web      [pure]           the Android and browser hosts  (blood pkg add ui.web)
```

No catalog entry, local binary, or repo artifact named `blood-browser` exists on
this box. The browser host in this ecosystem is `ui.web` (see above: pure on paper,
FFI in practice) and `ui.android`, which is FFI by admission. If `blood-browser`
means something else — a standalone project, or the BrowserOS reader behind our
`browser_read` tool — that is the one open question here and the only unverified
item on this page.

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

1. **`pdf` first.** Pure, resolves with no grant, and removes an external binary
   (`pdftotext`) from an attachment hot path — the only row that deletes code rather
   than adding a feature. Gate: extracted-text parity against current `pdftotext`
   output on a fixed corpus of real attachments, promoted to a regression test.
2. **`mermaid` second**, because `repl_flowbook` currently hands rendering to a
   client; an in-process SVG layout kills that hand-off. Transitives `color` and
   `xml` land for free.
3. **`binfmt`, `regex`, then the codecs** (`cbor`, `msgpack`, `toml`, `yaml`) as
   kernel candidates, each judged by the crossover rule in
   `knowledge/blood-vs-babashka-scripting.md`. A package earns a native kernel only
   if measured latency justifies it, not because it exists.
4. **`jwt` blocked on audit.** It pulls `crypto`, and the toolchain's own skill text
   says `std.crypto`, `std.hash` BLAKE3, and crypto/TLS packages are unaudited;
   **not for production**. Unaudited crypto does not go on the policy path.
5. **`http` blocked on the cap decision.** Needs four grants including two `.Net`
   ones; even the tool's own suggested `--caps` flag is not sufficient. Needs an
   owner decision, not a manifest edit.
6. **`ui.web` / `blood-browser` blocked on FFI.** Pure on paper, 13 C sources and a
   callback in practice. If browser automation is the goal, `browser_read` already
   does it without putting a C toolchain in a kernel.

## Deliberately not built

- No `package.lock` written into any shipped kernel manifest. Every dry run above ran
  in `state/blood-pkgs/`, a scratch workspace, so adoption is decided per kernel
  instead of as a blanket repin.
- No `.Net` cap and no `allow_ffi` grant anywhere. Theseus stays FFI-free.
- No `xlsx`/`docx` migration: the catalog does not cover it, and pretending otherwise
  would be the tidy-story failure mode.

## Verification

```sh
blood --version                                              # 0.0.28
blood pkg search | wc -l                                     # 128
blood pkg search browser                                     # ui.web, ui.android only
cd state/blood-pkgs
blood pkg add pdf --dry-run                                  # would add
blood pkg add mermaid --dry-run                              # pulls color + xml
blood pkg add http --dry-run                                 # authority approval required
blood pkg add http --caps Clock,Fs,Net,Process,Random,Scheduler --dry-run   # still refused
blood pkg add ui.web --dry-run                               # still refused: allow_ffi
```
