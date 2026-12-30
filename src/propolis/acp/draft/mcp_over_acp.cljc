(ns propolis.acp.draft.mcp-over-acp
  "DRAFT. NOT STABLE. ACP's MCP-over-ACP binding as data, schemas and a port.
  Source: RFD https://agentclientprotocol.com/rfds/mcp-over-acp (status Draft,
  read 2026-12-30) and the unstable schema of agent-client-protocol release
  schema-v1.39.1 (schema/v1/schema.unstable.json: McpServerAcp,
  MessageMcpRequest, MessageMcpNotification, MessageMcpResponse, McpError,
  McpCapabilities.acp). Anything here may change or vanish with the RFD; it is
  kept out of propolis.acp.v1.* (methods, schema, ports) on purpose, and no
  stable table names it.

  What the binding is: an ACP client (or proxy) serves MCP tools to the agent
  over the ACP connection it already has. The client declares a server in
  session setup as {:type \"acp\" :name .. :serverId ..}; the agent, when its
  InitializeResponse advertised agentCapabilities.mcpCapabilities.acp, sends
  one `mcp/message` REQUEST per MCP operation (serverId, a fresh logical
  requestId, the inner MCP method and params, optionally sessionId and
  toolCallId) and gets one outcome back; while it runs, the provider may send
  `mcp/message` NOTIFICATIONS carrying that operation's MCP notifications.
  MCP 2026-07-28 only: no MCP initialize, no MCP session, no reverse requests.

  Error domains: an inner MCP error is a SUCCESSFUL ACP response whose
  carrier is {:error McpError}; outer ACP errors are reserved for the binding
  itself (binding-errors). Cancellation is ACP's $/cancel_request on the outer
  id. No transport, no I/O, nothing throws.")

;; ---------------------------------------------------------------------------
;; Vocabulary

(def method
  "The one wire method of the binding, in both directions: a request from the
  agent to the provider (has an outer JSON-RPC id), a notification from the
  provider to the agent (has none)."
  "mcp/message")

(def method-entry
  "The binding's row in the shape of propolis.acp.v1.methods/methods. :side
  :client is who serves the REQUEST; the notification flows the other way.
  Not merged into the stable table."
  {:method method :side :client :kind :request :notification-side :agent})

(def mcp-revisions
  "MCP revisions this binding carries: 2026-07-28 only (RFD, Fields and
  metadata: an unsupported version is MCP -32022 inside the carrier)."
  ["2026-07-28"])

(def server-type "The McpServer discriminator of a declared ACP server." "acp")

;; ---------------------------------------------------------------------------
;; Schemas

(def ^:private JsonKey [:or {:gen/schema :string} :string :keyword])

(def ^:private Json
  [:schema {:registry {::json [:or :string :boolean :int
                               [:double {:gen/NaN? false :gen/infinite? false}] :nil
                               [:vector {:gen/max 3} [:ref ::json]]
                               [:map-of {:gen/max 3} JsonKey [:ref ::json]]]}}
   [:ref ::json]])

(def ^:private JsonObject [:map-of {:gen/max 3} JsonKey Json])
(def ^:private meta-entry [:_meta {:optional true} JsonObject])

(def McpServerAcp
  "A server declared in session setup (session/new, load, resume) that the
  declaring client serves over this ACP connection. serverId is opaque,
  provider-generated, never rebound."
  [:map [:type [:= server-type]] [:name :string] [:serverId :string] meta-entry])

(def McpCapabilities
  "agentCapabilities.mcpCapabilities with the draft acp flag. Omitted means false."
  [:map [:http {:optional true} :boolean] [:sse {:optional true} :boolean]
   [:acp {:optional true} :boolean] meta-entry])

(defn- attribution-ok?
  "RFD: the agent MUST NOT send toolCallId without sessionId."
  [req]
  (or (not (contains? req :toolCallId)) (contains? req :sessionId)))

(def MessageMcpRequest
  "mcp/message request params (agent -> provider). params is the inner MCP
  params object (with its required _meta, e.g. protocolVersion); _meta here
  is ACP envelope metadata, separate from it."
  [:and
   [:map [:serverId :string] [:requestId :string] [:method :string]
    [:params {:optional true} [:maybe JsonObject]]
    [:sessionId {:optional true} :string]
    [:toolCallId {:optional true} :string]
    meta-entry]
   [:fn {:error/message "toolCallId needs sessionId"} attribution-ok?]])

(def MessageMcpNotification
  "mcp/message notification params (provider -> agent): one MCP notification
  of the active operation named by requestId. No sessionId or toolCallId."
  [:map [:serverId :string] [:requestId :string] [:method :string]
   [:params {:optional true} [:maybe JsonObject]]
   meta-entry])

(def McpError
  "An inner MCP error object: MCP's code domain, never read as an ACP code."
  [:map [:code :int] [:message :string] [:data {:optional true} Json]])

(def MessageMcpResponse
  "The result of an mcp/message request: exactly one inner outcome. :result
  is any JSON value (explicit null included); :error an McpError."
  [:or
   [:map [:result Json] meta-entry]
   [:map [:error McpError] meta-entry]])

;; ---------------------------------------------------------------------------
;; Binding errors (outer ACP errors)

(def binding-errors
  "Outer ACP errors of the binding (RFD, Binding failures). Values have the
  shape of propolis.core.errors tables. The binding has no codes of its own:
  -32602, -32603, -32800 and -32002 are the ACP codes, and -32004
  (Overloaded) is an ACP code only the unstable schema names."
  {:jsonrpc/invalid-params
   {:code -32602 :message "Invalid params"
    :meaning "malformed envelope, duplicate active (serverId, requestId), a rejected sessionId, or a missing sessionId the provider needs"}
   :acp/request-cancelled
   {:code -32800 :message "Request cancelled" :meaning "the outer ACP operation was cancelled"}
   :acp.mcp/resource-limit
   {:code -32004 :message "Binding resource limit exceeded" :meaning "the receiver is at a capacity limit; a later attempt can succeed"}
   :acp.mcp/server-unavailable
   {:code -32002 :message "Server registration unavailable" :meaning "no provider resolves the serverId"}
   :acp.mcp/backend-failed
   {:code -32603 :message "Backend failed" :meaning "backend or transport failed without a valid MCP outcome"}})

(defn binding-error
  "kw (+ {:message :data}) -> a propolis.core.errors-shaped error value for a
  binding failure, or nil for a kw outside binding-errors."
  ([kw] (binding-error kw {}))
  ([kw {:keys [message data]}]
   (when-let [{:keys [code] default :message} (binding-errors kw)]
     (cond-> {:propolis/error kw :code code :message (or message default)}
       (some? data) (assoc :data data)))))

(defn result-carrier "Inner MCP result -> mcp/message response." [result] {:result result})

(defn error-carrier
  "Inner MCP error {:code :message :data?} -> mcp/message response. The code
  stays in MCP's domain."
  [err]
  {:error (select-keys err [:code :message :data])})

;; ---------------------------------------------------------------------------
;; Port

(defprotocol IAcpMcpProvider
  "DRAFT. The client (or proxy) side of the binding: serves the ACP-declared
  MCP servers it registered. Contract like propolis.acp.v1.ports: data in,
  data out, nothing throws."
  (mcp-message [this req notify!]
    "req: MessageMcpRequest. Run the inner MCP operation of req's serverId.
    notify! takes one MessageMcpNotification map for this operation (same
    serverId and requestId) and must not be called after the return. Return
    a MessageMcpResponse (result-carrier / error-carrier) or a binding-error
    value (an outer ACP error)."))
