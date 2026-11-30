(ns propolis.mcp.ports
  "Role-sized MCP ports (std01 section 3.4), one per capability, so the
  capabilities a server or client advertises derive from satisfies?
  (propolis.capability). Revision-neutral: the same port serves a legacy and
  a modern endpoint; what differs per revision is the envelope around it
  (propolis.mcp.revisions, propolis.mcp.schema/schema-for).

  Contract: `req` is the decoded params map of the request (camelCase keyword
  keys, `:_meta` included, so a modern request's protocolVersion and
  clientCapabilities are in reach). A port returns the result map, or an
  propolis.core.errors value for a protocol error. A tool that fails returns
  a CallToolResult with :isError true, not an error value. Nothing throws, no
  transport, no implementations here.")

;; ---------------------------------------------------------------------------
;; Server side: what a client talks to

(defprotocol IMcpToolCatalog
  "tools/list (capability tools)."
  (list-tools [this req]
    "req: PaginatedRequestParams. Return ListToolsResult {:tools [Tool ..]
    :nextCursor?}; :tools is [] when there are none, never nil."))

(defprotocol IMcpToolCaller
  "tools/call."
  (call-tool [this req]
    "req: CallToolRequestParams {:name :arguments}. Return CallToolResult; an
    unknown tool is an error value (:jsonrpc/invalid-params), a tool that
    ran and failed is a CallToolResult with :isError true. On 2026-07-28 the
    answer may be an InputRequiredResult."))

(defprotocol IMcpResourceCatalog
  "resources/list and resources/templates/list (capability resources)."
  (list-resources [this req] "Return ListResourcesResult; :resources is [] when empty.")
  (list-resource-templates [this req] "Return ListResourceTemplatesResult; :resourceTemplates is [] when empty."))

(defprotocol IMcpResourceReader
  "resources/read."
  (read-resource [this req]
    "req: {:uri}. Return ReadResourceResult with a non-empty :contents. An
    unknown uri is an error value: :mcp/resource-not-found (-32002) on a
    legacy revision, :jsonrpc/invalid-params (-32602) on 2026-07-28."))

(defprotocol IMcpPromptCatalog
  "prompts/list and prompts/get (capability prompts)."
  (list-prompts [this req] "Return ListPromptsResult; :prompts is [] when empty.")
  (get-prompt [this req] "req: {:name :arguments?}. Return GetPromptResult."))

(defprotocol IMcpCompleter
  "completion/complete (capability completions)."
  (complete [this req] "Return CompleteResult {:completion {:values [..]}}."))

;; ---------------------------------------------------------------------------
;; Client side: what a server may ask of the client. Legacy revisions send
;; these as JSON-RPC requests; 2026-07-28 embeds them in an
;; InputRequiredResult and the client answers on retry. Either way the
;; port takes the request params and returns the result.

(defprotocol IMcpSampler
  "sampling/createMessage (client capability sampling)."
  (create-message [this req] "Return CreateMessageResult."))

(defprotocol IMcpRootsProvider
  "roots/list (client capability roots)."
  (list-roots [this req] "Return ListRootsResult {:roots [..]}."))

(defprotocol IMcpElicitor
  "elicitation/create (client capability elicitation; from 2025-06-18)."
  (elicit [this req] "Return ElicitResult {:action \"accept\"|\"decline\"|\"cancel\" :content?}."))
