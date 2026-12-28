# ADR 0325 — BloodUnison JSON/String/List Stdlib, HOFs, `:save`/`:open`/`:test`, Host `eval` & Full Theseus Surface Parity (`v2.123.0`)

- **Date:** 2026-12-29
- **Status:** Accepted & Shipped (`v2.123.0`)
- **Context:** ADR 0324 (`v2.122.0`) shipped `0.04–0.12 ms` persistent BloodUnison REPL with maps, host I/O, and `(require :reload)`. Four concrete gaps remained: JSON/string/list data-munging stdlib & HOFs, host I/O parity on one-shot `bloodunison eval`, disk persistence (`:save`/`:open`) + `:test`, and Theseus Code Mode / Telegram `/blood` / LLM tool exposure.

## Decision

1. **`stdlib_ext.blood` + HOFs (`eval.blood`, `eval_host.blood`):** Added 14 stdlib built-ins (`json-parse`, `json-encode`, `str-split`, `str-join`, `str-trim`, `str-contains?`, `str-replace`, `str-lower`, `str-upper`, `nth`, `list-append`, `list-concat`, `list-reverse`, `range`) plus `list-map`, `list-filter`, and `list-fold` in both pure and host evaluators.
2. **`repl_persist.blood` + `repl.blood`:** Added `:save <file>`, `:open <file>`, and `:test [prefix]` (`-test`/`test-` runner).
3. **`main.blood`:** Wired `bloodunison eval "<expr>"` to `eval_expr_host_text` for full maps/JSON/host-I/O parity with `repl`.
4. **Theseus Surface Parity:** Wired `bu-repl-eval!` in `blood_codemode.clj`, `/blood unison-repl` in `blood_chat.clj`, and `blood_unison_repl` optional LLM tool in `tool/blood{,_schema}.clj` + `tools.clj` (auto-enabled under `:tools/enable-optional :all`).

## Verification

- `bloodunison`: `blood check` PASS, `36/36` Blood VM tests PASS, live persistent NDJSON smoke PASS across JSON, HOFs, `:test`, `:save`/`:open`, and one-shot `eval`.
- `theseus`: `78` tests / `937` assertions PASS, `bb lint` `0/0`, `bb test-roster` `383/383`, `bb test:fast` PASS, `bb doctor` `313` ADRs indexed, `bb certify` **`100/100 (Grade A+)`**.
