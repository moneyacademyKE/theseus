# Blood package adoption ledger

Owner directive (2026-12-31): move Theseus onto the pure-Blood package set —
`binfmt pdf mermaid regex jwt cbor msgpack toml yaml http color xml` — plus
`blood-browser`.

This page is the working ledger: what the toolchain actually advertises, what a
dry-run resolves, and what we would gain or lose per package. Verified claims
carry a command; unverified rows say so.

## Catalog ground truth (`blood 0.0.28`, `blood pkg search`, 128 entries)

| Package | Marker | Declared caps | Notes |
|---|---|---|---|
| `binfmt` | pure | — | ELF, Mach-O, PE, archives, DWARF line tables |
| `pdf` | pure | — | reads, splits, merges PDFs; extracts raw text |
| `mermaid` | pure | — | Mermaid diagrams laid out and exported as SVG |
| `regex` | pure | — | regular expressions |
| `jwt` | early | — | signs and verifies JSON Web Tokens |
| `cbor` | early | — | CBOR encode/decode |
| `msgpack` | early | — | MessagePack encode/decode |
| `toml` | pure | — | parses, edits, formats TOML, keeps comments |
| `yaml` | early | — | YAML 1.2.2 parse/write |
| `http` | — | Clock, Fs, Net, Process, Random, Scheduler | HTTP/1.1 + HTTP/2 client/server, routing, OpenAPI, SSE, WebSockets |
| `color` | pure | — | color spaces, corrections, `.cube` LUTs |
| `xml` | pure | — | chunk-at-a-time XML 1.0 scanner |

## `blood-browser`

Not a catalog entry: `blood pkg search browser` returns only `ui.web` (*the
Android and browser hosts*, pure) and `ui.android` (`ffi` via dep). No package
named `blood-browser` resolves against the first-party catalog on this box.

## Open questions

- Does `pkg add` fetch over the network, or resolve from the toolchain cache?
  Dry-run receipts below decide this before any manifest is mutated.
- `http` asks for six caps including `Net`; our seven kernels declare only
  `Fs`/`Process`/`Stdio`. Adding `Net` is a security-posture change, not a
  dependency bump.
