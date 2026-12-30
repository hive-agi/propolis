# Changelog

## 0.1.10

No published name is removed. One published answer changes.

### Changed answers

- `propolis.core.errors` names the ACP code -32022
  `:acp/unsupported-protocol-version`, a new row of `acp-errors`.
  `(kind-of :acp -32022)` was nil. So
  `propolis.acp.sdk.codec/protocol-exception->error` and
  `propolis.acp.sdk.client/sdk-error` give a peer's -32022 that kind; it was
  `:jsonrpc/internal-error`. Code, message and data are the same.

### Added

- `propolis.acp.versions`: ACP by protocol version. Method tables, schemas of
  methods and types, capability derivation and `negotiate` for `initialize`.
  Without a version it answers stable version 1. A version that is not
  registered is refused with an error value (-32022) that lists the known ones.
  When an agent's own set names a version that is not loaded, `negotiate`
  answers -32603, unless the peer asks for a version of the set that is loaded.
- `propolis.acp.draft.v2` (DRAFT, NOT STABLE): requiring it registers ACP
  protocol version 2 as published in the prerelease schema-v2.0.0-beta.9. What
  it registers changes with the next beta.

## 0.1.9

No published name is removed. Some published answers change on purpose; they are
listed first.

### Changed answers

- `propolis.acp.draft.mcp-over-acp/binding-errors` (a draft, not stable): the
  codes follow the current RFD. `:acp.mcp/resource-limit` is -32004 (was
  -33000), `:acp.mcp/server-unavailable` is -32002 (was -33001),
  `:acp.mcp/backend-failed` is -32603 (was -33002). The keys are the same.
- `propolis.acp.sdk.agent/agent-capabilities` and `initialize-response` drop a
  claimed `auth.logout` when the implementation has no `IAcpAuthenticator`, and
  always drop `auth.status`, which acp-core 0.84.0 cannot route.
- `propolis.acp.sdk.client/new-session!`, `load-session!` and `resume-session!`
  answer -32602 when `:configOptions` is not valid: null, an entry without a
  value, or a boolean value without type "boolean". Before, the key was dropped
  and the request was sent. A valid `:configOptions` is still not sent: acp-core
  0.84.0 has no field for it.
- Schemas of `propolis.acp.v1.schema` check members that 0.1.8 let through
  unread. `NewSessionRequest`, `LoadSessionRequest` and `ResumeSessionRequest`
  check `:configOptions`. `AgentCapabilities`, `SessionCapabilities` and
  `InitializeResponse` check `:auth` and the session capabilities
  `:additionalDirectories`, `:systemPrompt`, `:options`, `:title` and `:_meta`.
  For these members, what the upstream schema allows is valid, null included.
- `propolis.acp.sdk.codec` carries `auth.logout`, the `_meta` of `auth` and
  `sessionCapabilities.additionalDirectories` in both directions; 0.1.8 dropped
  them. So `client/initialize!` can return members it did not return before.
- `propolis.skills.frontmatter/parse-yaml` refuses a hex or octal integer out of
  range with the message "integer out of range" and `{:line n}`. Before, it
  threw a NumberFormatException.

### Added

- ACP v1 schema 1.39.1: `session/options`, `session/set_title`, `auth/status`
  and the notification `auth/status_update`, with their schemas, method rows,
  ports and derived capabilities. The client adapter receives
  `auth/status_update` (`:on-auth-status` or `IAcpAuthStatusListener`).
- `propolis.mcp.requests`: builders of the requests an MCP client sends.
- `propolis.mcp.http`: the Streamable HTTP header names,
  `protocol-header-problem` and `error-status`.
- `propolis.mcp.results/list-resources-result`,
  `propolis.mcp.schema/PaginatedRequestParams` and `annotation->hint`.
- The contracts `:paginated-request-params`, `:read-resource-request-params` and
  `:request-meta`, the key `:protocol-version-header` in the revisions, and
  `:http 400` on the errors -32021 and -32022.
- Hex and octal integers and `\u` escapes in skill frontmatter work on
  ClojureScript. Every portable namespace is compiled and loaded there in CI.
- Conformance catalogue: acp-tck 0.6.0 and MCP conformance kit 0.2.0.

### Sources

- MCP specification at commit 450c575 (2026-12-28); the newest revision is
  still 2026-07-28.
- The ACP SDK layer builds and tests against acp-core 0.84.0.
