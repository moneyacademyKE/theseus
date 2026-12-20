# ADR 0188 — Add the OpenCrabs provider with a custom model list (v1.187.0)

## Decision

Make the built-in OpenCrabs inference service a first-class Theseus provider named `:opencrabs`, selectable from the custom model list. Four contracts, each one learned against the live endpoint:

1. **Dispatch** — `complete :opencrabs` delegates to the existing `complete-openai-compatible` implementation. The wire shape is OpenAI-compatible; a second HTTP client would duplicate every header, retry and stream path for no behavioral gain. Without the dispatch, every `:opencrabs` call dies on `complete :default` ("Unsupported provider").
2. **Auth** — the install identity (`:api-key`) is mandatory for `:opencrabs`, unlike the optional-key providers. Without it the service answers 401; with a blank key the request fails closed with a structured `:config/key` error instead of sending `Bearer nil`.
3. **Identity** — a provider may declare `:user-agent` in its config entry, and it rides both the blocking request and the streaming (`text/event-stream`) request. The service answers `403 client not accepted` for any other User-Agent, so the header belongs in one declared field, not invented at each call site.
4. **Config surface** — `bb doctor` whitelists the `:opencrabs` provider keys and the runtime `:models` key. `:models ["deepseek-v4.1-flash"]` is the custom model list; `/models default opencrabs <model>` validates against the service's advertised catalog and writes the choice end to end.

| System | Evidence and tradeoff |
| --- | --- |
| Theseus `openai-compatible` provider | Full request, stream, retry and usage implementation already exists. `:opencrabs` reuses it and only tightens auth, so the delta is one dispatch method, one auth branch, one header merge. |
| A dedicated opencrabs HTTP client | Duplicates auth, streaming and usage parsing for a wire that is already compatible. Rejected as incidental complexity. |
| Per-call-site User-Agent strings | Each call site inventing its own identity drifts and breaks streaming first. Provider-declared `:user-agent` keeps it in one config field and covers both paths by construction. |

Doing nothing leaves the service reachable only by hand. The accepted cost is that `:opencrabs` inherits every behavior of the compatible path, including its streaming quirks; the endpoint was exercised live before release. Wall-clock latency was not benchmarked.

## Release receipt

Live probe through the real config (`THESEUS_HOME=/Users/moe/theseus`) and the real code path, run 2026-12-20 EAT:

```
config-provider: :openai-compatible
config-models: [deepseek-v4.1-flash]
models-status: 200
models-ids: [deepseek-v4.1-flash]
complete-role: :assistant
complete-content: pong — ready when you are.
```

Gate matrix, one sequential run, every suite exit 0: `bb lint` 0 errors / 0 warnings; `bb test-roster` never-run 0 / ghost 0; `bb anti-slop` PASS 100/100 across 537 files; `bb chaos` 220/220 probes; `bb test:bb-agent` 1154 tests / 7033 assertions; `bb test:fast` 126 tests / 661 assertions; `bb test:e2e:telegram` 76 / 384; `bb test:e2e:tool-advertisement` 4 / 27; `bb test:e2e:provider-wire` 9 / 48 — zero failures, zero errors.

### Verification

- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`
- `bb test-roster`: `{:never-run 0, :ghost 0, :exit 0}`
- `bb anti-slop`: `{:score 100, :files 537, :exit 0}`
- `bb chaos`: `{:passed 220, :total 220, :exit 0}`
- `bb test:bb-agent`: `{:tests 1154, :assertions 7033, :failures 0, :errors 0, :exit 0}`
- `bb test:fast`: `{:tests 126, :assertions 661, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:telegram`: `{:tests 76, :assertions 384, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:tool-advertisement`: `{:tests 4, :assertions 27, :failures 0, :errors 0, :exit 0}`
- `bb test:e2e:provider-wire`: `{:tests 9, :assertions 48, :failures 0, :errors 0, :exit 0}`

### Reproduction

The regression lives in `bb-agent.opencrabs-provider-test` and runs in `bb test:bb-agent`; focused:

```sh
bb -e '(require (quote [clojure.test :as t]) (quote bb-agent.opencrabs-provider-test))
       (System/exit (if (t/successful? (t/run-tests (quote bb-agent.opencrabs-provider-test))) 0 1))'
```

The live probe above mirrors that test with the real `config.edn`: `GET <base-url>/models` with the declared User-Agent and install identity, then `provider/complete :opencrabs` with the same provider entry.