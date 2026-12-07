# hive-a2a

A hive addon (MIT) that serves hive agents over the **A2A v1 JSON-RPC** standard
through the official **a2a-java SDK** (1.5.1.Final). The SDK's
`DefaultRequestHandler` owns the wire. It is wired by hand, with no Quarkus and no
CDI container, and served by Aleph. hive supplies the agent side through the
[propolis](../propolis) ports and adapters:

| A2A                    | hive                                                                     |
|------------------------|--------------------------------------------------------------------------|
| SendMessage / stream   | `hive-a2a.executor`: one message becomes one hive run through hive-spi run-control (`IRunSubmit`) |
| taskId                 | the run's `:run/task-id` correlation; the executor maps taskId to RunHandle |
| contextId              | the conversation: transcript agent-id `a2a:<ctx>:<msg>`, earlier rows from `IConversationStore` |
| CancelTask             | `IRunCancel/cancel!`                                                     |
| task events            | `hive-a2a.events`: observe-run / transcript-since mapped through the `propolis.core.lifecycle` tables |
| TaskStore              | `hive-a2a.store` (IA2ATaskReader + IA2ATaskWriter, in memory)            |
| AgentCard              | `hive-a2a.card`: skills from presets / RoleCards, bearer securityScheme  |

Gates run in front of the SDK. A client allow-list applies to every route (loopback
by default). A bearer token applies to every JSON-RPC call, while the card stays
public. The bind address defaults to `127.0.0.1`, and a non-loopback bind without
a token is refused.

hive-dsl Results stay at the edge (`executor`, `config`, `server/start!`). The
`propolis.*` namespaces carry no hive-dsl and no hive-spi.

## Run

```
clojure -M:sut 18999          # stub mode on 127.0.0.1:18999
curl -s http://127.0.0.1:18999/.well-known/agent-card.json
```

As an addon: the manifest is `resources/META-INF/hive-addons/hive-a2a.edn`. Pass
`:runtime/run-control` (the hive-agent run-control value), plus optionally
`:runtime/conversations` and `:runtime/skills`, in the initialize! config. With
no run-control, the addon runs in stub mode.

## Test

```
hive-clj -J-Xmx2g -M:test
```

## TCK

Stub mode answers the a2a-tck `tck-*` messageId prefixes as the a2a-java TCK SUT
does, and sends every other message through the real run-control executor, backed
by a self-driving hive-spi StubRunControl.

```
cd a2a-tck   # tag 1.0.0.alpha3
uv run ./run_tck.py --sut-host http://127.0.0.1:18999 --transport jsonrpc --level must
```

Result (reports/must-jsonrpc/): 89 pytest passed, 0 failed. MUST requirements:
76 PASS, 0 FAIL, 16 SKIPPED (transports filtered out, CORE-CAP with streaming and
push declared, CARD-EXT), and 22 NOT TESTED (not automatable in this TCK build).

## Dependency note

propolis is consumed with `:local/root "../propolis"`, and its `src-sdk` root is
named in `:paths`. Once `io.github.hive-agi/propolis 0.1.0` is published, both
switch to the released coordinate.
