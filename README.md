# propolis

<!-- hive-badges -->

[![Clojars Project](https://img.shields.io/clojars/v/io.github.hive-agi/propolis.svg)](https://clojars.org/io.github.hive-agi/propolis)
[![cljdoc](https://cljdoc.org/badge/io.github.hive-agi/propolis)](https://cljdoc.org/d/io.github.hive-agi/propolis/CURRENT)
[![release](https://github.com/hive-agi/propolis/actions/workflows/release.yml/badge.svg)](https://github.com/hive-agi/propolis/actions/workflows/release.yml)
[![License: MIT + No Capture License 1.1](https://img.shields.io/badge/License-MITNC--1.1-blue.svg)](https://github.com/the-shop/mitnc/blob/v1.1/LICENSE)

<!-- /hive-badges -->

A small, protocol-neutral Clojure kernel for agent interoperability over
**A2A 1.0** (Agent2Agent), **ACP v1** (Agent Client Protocol, schema-v1.39.1)
and **MCP** (Model Context Protocol, revisions 2024-11-05 to 2026-07-28). It is pure
`.cljc`, depends only on `org.clojure/clojure` and `metosin/malli`, and is
source-available under the MIT + No Capture License 1.1.

What it holds:
- **The JSON-RPC 2.0 envelope.**
- **One lifecycle table.** RunState, WorkState, A2A TaskState and ACP
  StopReason meet in a single place.
- **Content projections.** Neutral blocks project to A2A Parts and to ACP
  ContentBlocks.
- **Error tables.**
- **Role-sized ports.** These are `defprotocol`s from std01 §3.4. The package
  ships no implementations.
- **Conformance cases.** They are keyed by the official
  [a2a-tck](https://github.com/a2aproject/a2a-tck) and
  [acp-tck](https://github.com/agentclientprotocol/acp-tck) requirement ids.

The cljc core works on decoded maps: it has no transport, no JSON codec and
no SDK. Wire correctness at the JVM boundary belongs to the official SDKs.
The JVM-only SDK layer in `src-sdk/` (see "JVM SDK layer" below) holds the
codecs to and from them: `propolis.a2a.sdk.*` over a2a-java and, since
v0.1.2, `propolis.acp.sdk.*` over the official ACP java-sdk.

## Install

Latest release: `0.1.10` (tag `v0.1.10`).

The cljc core (clojure + malli only):

```clojure
io.github.hive-agi/propolis {:mvn/version "0.1.10"}
```

The SDK layer ships in the same jar (`version.edn` `:src-dirs` is `src`,
`src-sdk`, `resources`), but the SDK jars are NOT in the pom. A consumer that
requires those namespaces adds the jars itself; the versions below are the
ones the `:sdk` alias in `deps.edn` builds and tests against.

A2A SDK codecs and adapter (`propolis.a2a.sdk.*`):

```clojure
org.a2aproject.sdk/a2a-java-sdk-spec              {:mvn/version "1.5.1.Final"}
org.a2aproject.sdk/a2a-java-sdk-server-common     {:mvn/version "1.5.1.Final"}
org.a2aproject.sdk/a2a-java-sdk-transport-jsonrpc {:mvn/version "1.5.1.Final"}
```

ACP SDK codecs, agent adapter and client adapter (`propolis.acp.sdk.codec`,
`propolis.acp.sdk.agent`, `propolis.acp.sdk.client`):

```clojure
com.agentclientprotocol/acp-core          {:mvn/version "0.84.0"}
com.agentclientprotocol/acp-json-jackson2 {:mvn/version "0.84.0"}
```

## Modules

`modules/hive-a2a` is the hive addon that serves hive agents over A2A v1
through a2a-java and these ports. It has its own `deps.edn` (hive-addon,
hive-spi, hive-dsl, aleph), is not part of the propolis jar, and is tested in
its own CI job. The core never depends on it; see its README.

## Usage

```clojure
(require '[propolis.core.content :as content]
         '[propolis.core.lifecycle :as lifecycle])

(content/->a2a-part (content/text "hello"))     ;=> {:text "hello"}
(content/->acp-block (content/text "hello"))    ;=> {:type "text", :text "hello"}
(lifecycle/run-state->task-state :succeeded)    ;=> "TASK_STATE_COMPLETED"
(lifecycle/run-state->stop-reason :cancelled)   ;=> "cancelled"
(lifecycle/stop-reason->run-state "max_tokens") ;=> :failed
```

### MCP

An MCP revision is a value, so one server can speak the legacy era
(`initialize`, up to 2025-11-25) and the modern one (2026-07-28, version in
every request's `_meta`) from the same code:

```clojure
(require '[propolis.core.content :as content]
         '[propolis.mcp.revisions :as rev]
         '[propolis.mcp.results :as results]
         '[propolis.mcp.schema :as schema]
         '[malli.core :as m])

(rev/negotiate ["2025-06-18" "2025-03-26"] :initialize "2024-11-05") ;=> "2025-06-18"
(:code (rev/negotiate ["2026-07-28"] :meta "2025-06-18"))            ;=> -32022
(results/call-tool-result "2026-07-28" [(content/->mcp-content (content/text "22.5 C"))]
                          {:structured {:temp 22.5}})
;=> {:content [{:type "text" :text "22.5 C"}] :resultType "complete" :structuredContent {:temp 22.5}}
(m/validate (schema/schema-for :call-tool-result "2025-06-18")
            {:content [] :structuredContent [1]})                    ;=> false, an object before 2026-07-28
```

### ACP by protocol version

`propolis.acp.versions` answers per protocol version. Without a version you
get stable version 1. Version 2 is a beta upstream: requiring its draft
namespace opts in, and until then it is refused, never replaced by version 1.

```clojure
(require '[propolis.acp.versions :as versions])

(versions/by-name "session/load")                  ;=> :session/load
(versions/negotiate 2)                             ;=> 1, what a version 1 agent answers
(:data (versions/method-schema 2 "session/new"))   ;=> {:requested 2 :supported [1]}

(require 'propolis.acp.draft.v2)                   ; DRAFT, NOT STABLE

(versions/by-name 2 "auth/login")                  ;=> :auth/login
(versions/agent-capabilities 2 {"auth/status" identity}) ;=> {:auth {:status {}}}

;; Agent: the versions it serves, and the protocolVersion of the request.
(versions/negotiate [1 2] 2)                       ;=> 2
(versions/negotiate [1 2] 1)                       ;=> 1
(:data (versions/negotiate [2] 1))                 ;=> {:requested 1 :supported [2]}

;; Client: it asked for 2, its latest. Is the answered version one of its own?
(contains? #{1 2} (:protocolVersion {:protocolVersion 1})) ;=> true, go on with version 1
```

Name the versions your agent serves. `known-versions` is no substitute: it
lists what the whole process has loaded, so any library that loads the draft
would make your agent answer 2.

A client that does not support the answered version closes the connection, or
sends `initialize` again with a lower version it supports. A version 1 agent
does not find `clientCapabilities` in a version 2 request, so file system,
terminal and terminal authentication support are lost on that connection. A
client that needs them opens a new connection with a version 1 `initialize`.

Mind the version argument. Without it the answer is that of version 1:
`(by-name 2)` looks for a version 1 method called 2, and
`(agent-capabilities 2)` derives from the value 2. An implementation belongs to
its version too: version 2 derives capabilities from a map of handlers, so a
value of the version 1 ports gives `{}` there.

`(versions/method-schema 2 wire-name)` and `(versions/type-schema 2 name)`
give the malli schemas, by the names of the published `schema.json`.

Runnable examples, each with a test that runs it:

| example | run |
|---|---|
| (a) content on both wires | `clojure -M:examples -m propolis.examples.a2a-data` |
| (c) one run outcome, both protocols | `clojure -M:examples -m propolis.examples.run-outcome` |
| (b) codec round trip over a2a-java | `clojure -M:sdk:examples-sdk -m propolis.examples.codec-round-trip` |
| (d) in-process `DefaultRequestHandler` over port values | `clojure -M:sdk:examples-sdk -m propolis.examples.sdk-handler` |

## Stability

Additive only. Between releases a published namespace, var, schema, protocol
or table row may be added but never removed, renamed or narrowed.
`freeze-policy.edn` states this and `clojure -T:build freeze-check` enforces
it before every release. A deliberate break needs a `BREAKING-CHANGE:` marker
and a new minor line.

Draft namespaces (`propolis.acp.draft.*`) follow a prerelease. Their vars obey
the rule above, because `freeze-check` has no exemption. The rows version 2
registers (method keywords, wire names, type names, schemas) do not: they
follow the schema release that `propolis.acp.draft.v2/schema-release` names.

What ships: every namespace under `src/` and `src-sdk/` is in the published
jar (`version.edn` `:src-dirs`). Vars marked private (`defn-`, `^:private`)
are not public vars. `propolis.acp.sdk.agent` is the entry point hive-agent
calls (its ns doc says so).

## Release

Releases are cut by CI (`.github/workflows/release.yml`) on a push to `main`
that changes `src/`, `src-sdk/`, `resources/`, `deps.edn`, `version.edn` or
`VERSION`. The repo has only `main`, so merging a PR to `main` is a release.
The release is patch+1 of max(`VERSION`, newest `v*` tag). `VERSION`
is 0.0.9, so the first release is 0.1.0. Nobody tags or deploys by hand.

## Namespace map

| ns | what |
|---|---|
| `propolis.core.jsonrpc` | Request / Notification / Response malli schemas, constructors, `classify` |
| `propolis.core.errors` | JSON-RPC, A2A (-32001..-32009 with HTTP/gRPC/ErrorInfo reason) and ACP code tables; `error` builds the plain-data error value ports return |
| `propolis.core.lifecycle` | WorkState hub; `task-state<->work-state`, `stop-reason<->work-state`, `run-state<->work-state`, composed projections; terminal/interrupted predicates |
| `propolis.core.content` | neutral ContentBlock (`:content/kind`), multimethod projections `->a2a-part` / `a2a-part->block`, `->acp-block` / `acp-block->block` |
| `propolis.core.ports` | `IAgentDescriptor`, `IContentCodec` |
| `propolis.a2a.v1.ports` | `IA2AMessageSender` `IA2AStreamer` `IA2ATaskReader` `IA2ATaskCanceller` `IA2APushConfigs` `IA2AExtendedCard`; client side `IA2ARemote` `IA2APushReceiver` |
| `propolis.acp.v1.ports` | agent side `IAcpInitializer` `IAcpSessions` `IAcpSessionRestore` `IAcpSessionCatalog` `IAcpPrompter` `IAcpConfigurable` `IAcpAuthenticator` `IAcpSessionOptions` `IAcpSessionTitler` `IAcpAuthStatus`; client side `IAcpPermissionGate` `IAcpFileSystem` `IAcpTerminals` `IAcpElicitor` `IAcpAuthStatusListener` |
| `propolis.acp.versions` | ACP by protocol version, stable version 1 when none is named: `method-table`, `method-schemas`, `type-schemas` and the lookups `by-name`, `method-schema`, `type-schema`; `agent-capabilities`, `client-capabilities`; `negotiate` for `initialize`. A version that is not registered is refused with an error value |
| `propolis.acp.draft.v2` | DRAFT, NOT STABLE: ACP protocol version 2 of schema-v2.0.0-beta.9. Requiring it registers version 2 with `propolis.acp.versions` |
| `propolis.mcp.revisions` | MCP revisions as data (2024-11-05 .. 2026-07-28): era (legacy `initialize` or modern per-request `_meta`), features, content types; `negotiate` |
| `propolis.mcp.methods` | MCP method names per revision: side, request or notification, and which 2026-07-28 moved into InputRequiredResult |
| `propolis.mcp.schema` | malli schemas for Tool, CallToolRequestParams/Result, Resource, ReadResourceResult, ContentBlock, initialize, server/discover, InputRequiredResult, capabilities; `schema-for` narrows a contract to one revision |
| `propolis.mcp.results` | pure builders of CallToolResult, ReadResourceResult, ListToolsResult, ListResourcesResult, InitializeResult, DiscoverResult and the resource-not-found error, shaped per revision |
| `propolis.mcp.requests` | pure builders of the client requests (initialize, tools/list, tools/call, resources/list, resources/read) and notifications/initialized, shaped per revision (2026-07-28 request `_meta`) |
| `propolis.mcp.http` | Streamable HTTP header names and `protocol-header-problem`, the MCP-Protocol-Version rule of each revision; `error-status`, the HTTP status an error answer must have; no I/O |
| `propolis.mcp.authorization` | MCP authorization, pure: RFC 9728 protected resource metadata and its well-known URL, the `WWW-Authenticate: Bearer` challenge (build and parse), and `decide`, which judges already verified token claims (issuer, audience, expiry, scopes, roles) as allowed, 401 or 403 and lets nobody in under a policy that is not a valid `Policy`. No signature check, no HTTP |
| `propolis.mcp.ports` | server side `IMcpToolCatalog` `IMcpToolCaller` `IMcpResourceCatalog` `IMcpResourceReader` `IMcpPromptCatalog` `IMcpCompleter`; client side `IMcpSampler` `IMcpRootsProvider` `IMcpElicitor` |
| `propolis.capability` | A2A card flags, ACP agentCapabilities and MCP server/client capabilities derived from `satisfies?` on the ports, plus honesty checks |
| `propolis.conformance.catalog` | the 133 a2a-tck and 166 acp-tck v1 requirement rows and the 104 MCP conformance kit scenarios (from `resources/propolis/conformance/tck-requirements.edn`), plus `gating?` and `mcp-required?` |
| `propolis.conformance.cases` | core-level cases as data. Each one `:pins` an official id (CORE-SEND-002, ACP-CANCEL-001 and so on); the checks are pure |

**Strata.** `core` names no protocol and changes rarely. The per-protocol
`ports` sit above it. `capability` reads both protocol contexts, and
`conformance` sits on top. Nothing depends on `conformance`.

**Port contract.** A port takes a decoded request map with the wire's
camelCase keyword keys. It returns either the response map or an
`propolis.core.errors/error` value. No exceptions and no Result type cross the
seam; hive adapters lift these values into their own Result types at the edge.

## JVM SDK layer (`:sdk` alias)

`src-sdk/` holds `propolis.a2a.sdk.*`, which builds on a2a-java 1.5.1.Final
(spec, server-common, transport-jsonrpc), and `propolis.acp.sdk.*`, which
builds on the ACP java-sdk 0.84.0 (acp-core, acp-json-jackson2). Both are
reachable only through the `:sdk` alias, so a consumer of the cljc core never
pulls an SDK: `clojure -Spath` lists no `org.a2aproject` or
`com.agentclientprotocol` jar.

| ns | what |
|---|---|
| `propolis.a2a.sdk.codec` | pure codecs between A2A 1.0 wire maps and `org.a2aproject.sdk.spec` records (Message, Text/File/Data Part, Task, TaskStatus, Artifact, AgentCard, TaskStatusUpdateEvent, TaskArtifactUpdateEvent), built only through the SDK's builders; the ns doc lists the normalisations |
| `propolis.a2a.sdk.adapter` | `agent-executor`: `IA2AExecutor` (+ `IA2ATaskCanceller`) -> `AgentExecutor`; `task-store`: `IA2ATaskReader` + `IA2ATaskWriter` -> `TaskStore` + `TaskStateProvider`; `->a2a-error`: error value -> SDK `A2AError` |
| `propolis.acp.sdk.codec` | pure codecs between ACP v1 wire maps and the java-sdk `AcpSchema$*` records, built only through the SDK's constructors and factories: `->x` builds a record, `x->map` reads one (`->content-block`, `->session-update`, `->session-notification`, `->initialize-request`, `->initialize-response`, `->new-session-request`, `->new-session-response`, `->prompt-request`, `->prompt-response`, `->cancel-notification` and their `->map` twins); `record->map` / `map->record` for the methods with no hand codec; `->protocol-exception` / `protocol-exception->error`; `encode` returns an error value instead of throwing. The ns doc lists the normalisations |
| `propolis.acp.sdk.agent` | `build-agent` (`[impl opts]`): an impl of the `propolis.acp.v1.ports` agent ports -> `AcpAsyncAgent`, not started, with a handler only for each port the impl satisfies; `stdio-transport` (`[]` or `[mapper]`) -> `StdioAcpAgentTransport`; `run-stdio!` (`[impl opts]`) builds, starts and blocks until stdin closes. The adapter owns the initialize gate (-32600), the session set (-32002), honest `agentCapabilities` and cancel; the ns doc lists the opts. acp-core 0.84.0 cannot route `session/options`, `session/set_title` and `auth/status`, so they are neither served nor advertised here |
| `propolis.acp.sdk.client` | `build-client` (`[impl opts]`): the `propolis.acp.v1.ports` client ports and caller fns -> `AcpAsyncClient`; it drives an agent child process and advertises only the capabilities that have a handler; the ns doc lists the opts |

## Tests

```
clojure -M:test                 # core only, no SDK on the classpath
clojure -M:sdk:sdk-test:test    # core + SDK codec/adapter tests
```

The SDK tests use the real SDK as the oracle. Their property tests send
malli-generated maps through the SDK builders and the SDK's JSON-RPC
ProtoJSON (`JSONRPCUtils`, `ProtoUtils`, `JsonUtil`) and back again. The
adapter tests drive a real `DefaultRequestHandler`.

The suite finds every `*-test` ns under `test/`. Three test namespaces cover:
- the core tables and projections;
- the conformance cases, including a check that every pinned id exists in the
  official catalog;
- the dependency guard rails, which allow only clojure + malli and forbid any
  hive-* or JSON-library require.

`dev/acp_runtimes.cljc` runs the ACP version tests under babashka and
ClojureScript; its docstring has the commands. `bin/acp-v2-upstream.sh <tag>`
rewrites the version 2 goldens from a prerelease, and their diff is what that
beta changes.

## Regenerating the TCK catalog

`tck-requirements.edn` is a snapshot. On a TCK bump, re-extract the rows:
- a2a-tck: `tck/requirements/*.py`, from the `RequirementSpec` fields `id`,
  `section`, `level` and `title`;
- acp-tck: `src/tck/v1/requirements.py`, from the `Requirement` fields `id`,
  `tier`, `capability` and `text`.

Then update the pinned commits in `propolis.conformance.catalog` and `NOTICE`,
and run the tests. `cases-pin-official-ids` fails if a case pins an id the new
TCK no longer has.

## Paused work

The branch `wip/codegen-paused` holds the earlier slice:
- a proto3 parser plus an a2a.proto→malli generator;
- the vendored A2A v1.0.1 `a2a.proto`;
- the generated `propolis.a2a.v1.schema`;
- a drift check and 21 golden vectors.

That work is paused by plan-interop-03. It resumes only if a spike shows an
SDK cannot run inside hive, or a cljc/bb consumer needs map schemas.

## Licence

MIT + No Capture License 1.1 (source-available, not OSI open source), see
`LICENSE`. Versions up to 0.1.6 were published under MIT and stay so.
Third-party attributions are in `NOTICE`.
