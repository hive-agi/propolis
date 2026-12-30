(ns propolis.acp.versions
  "ACP by protocol version: the one place that turns an integer
  protocolVersion into tables, schemas, capabilities and the agreement of
  `initialize`.

  - No version named: stable version 1, the values of propolis.acp.v1.* and
    propolis.capability themselves.
  - A version is known when its namespace is loaded. Version 1 always is; a
    draft version is an opt-in, by requiring its namespace
    (propolis.acp.draft.v2 registers version 2).
  - A version that is named and not registered is refused with an error value
    (:acp/unsupported-protocol-version, -32022, :data {:requested
    :supported}). It never falls back to version 1. nil is a named version.

  A version registers itself with one defmethod on each multimethod here:
  method-table, method-schemas, type-schemas, agent-capabilities,
  client-capabilities and select-version. Data in, data out; nothing throws."
  (:require [propolis.acp.v1.methods :as v1-methods]
            [propolis.acp.v1.schema :as v1]
            [propolis.capability :as capability]
            [propolis.core.errors :as errors]))

(def stable-version
  "The protocol version a caller gets without naming one."
  v1-methods/protocol-version)

(defn- unsupported [requested supported message]
  {:propolis/error :acp/unsupported-protocol-version
   :code -32022
   :message message
   :data {:requested requested :supported (vec supported)}})

;; ---------------------------------------------------------------------------
;; Tables

(defmulti method-table
  "() or (version) -> the version's methods, kw -> {:method wire-name :side
  :agent|:client|:both :kind :request|:notification}, or the refusal."
  {:arglists '([] [version])}
  (fn ([] stable-version) ([version] version)))

(defmulti method-schemas
  "() or (version) -> wire method name -> {:params schema :result schema};
  :result is absent for a notification. Or the refusal."
  {:arglists '([] [version])}
  (fn ([] stable-version) ([version] version)))

(defmulti type-schemas
  "() or (version) -> upstream type name (a $defs key of that version's
  schema.json) -> malli schema, or the refusal. Version 1 lists the types
  propolis.acp.v1.schema models."
  {:arglists '([] [version])}
  (fn ([] stable-version) ([version] version)))

(defn known-versions
  "The protocol versions registered in this process, ascending."
  []
  (vec (sort (remove #{:default} (keys (methods method-table))))))

(defn- unregistered [version]
  (let [known (known-versions)]
    (unsupported version known
                 (str "ACP protocol version " (pr-str version)
                      " is not registered; known versions: " (pr-str known)))))

(defmethod method-table :default [version] (unregistered version))
(defmethod method-schemas :default [version] (unregistered version))
(defmethod type-schemas :default [version] (unregistered version))

(defn- lookup [table k] (if (errors/error? table) table (get table k)))

(defn by-name
  "(wire-name) or (version, wire-name) -> the method's keyword in
  method-table, nil when that version has no such method, or the refusal."
  ([wire-name] (by-name stable-version wire-name))
  ([version wire-name]
   (let [table (method-table version)]
     (if (errors/error? table)
       table
       (some (fn [[k row]] (when (= wire-name (:method row)) k)) table)))))

(defn method-schema
  "(wire-name) or (version, wire-name) -> {:params :result?}, nil when that
  version has no schema for the method, or the refusal."
  ([wire-name] (method-schema stable-version wire-name))
  ([version wire-name] (lookup (method-schemas version) wire-name)))

(defn type-schema
  "(type-name) or (version, type-name) -> malli schema, nil when that version
  has no such type, or the refusal."
  ([type-name] (type-schema stable-version type-name))
  ([version type-name] (lookup (type-schemas version) type-name)))

;; ---------------------------------------------------------------------------
;; Capabilities

(defmulti agent-capabilities
  "(impl) or (version, impl) -> the capabilities an agent may advertise for
  what `impl` implements, in that version's shape, or the refusal. What an
  impl is belongs to the version: for version 1 a value that satisfies
  propolis.acp.v1.ports."
  {:arglists '([impl] [version impl])}
  (fn ([_impl] stable-version) ([version _impl] version)))

(defmulti client-capabilities
  "(impl) or (version, impl) -> the capabilities a client may advertise for
  what `impl` implements, in that version's shape, or the refusal. See
  agent-capabilities."
  {:arglists '([impl] [version impl])}
  (fn ([_impl] stable-version) ([version _impl] version)))

(defmethod agent-capabilities :default [version _impl] (unregistered version))
(defmethod client-capabilities :default [version _impl] (unregistered version))

;; ---------------------------------------------------------------------------
;; Version agreement

(defmulti select-version
  "The selection rule of an agent whose newest version is the dispatch value:
  (supported, requested) -> one of `supported`, or nil when the rule selects
  none. Registered by a version, called by negotiate, which has already
  checked both arguments."
  {:arglists '([supported requested])}
  (fn [supported _requested] (apply max supported)))

(defn negotiate
  "The version an agent answers `initialize` with. `requested` is the
  request's protocolVersion; `supported` the versions the agent serves, in
  any order, [stable-version] when not given.

  Returns the agreed integer, or an error value:
  - a member of `supported` that is not registered: the refusal, whatever was
    requested;
  - `requested` not an integer in 0..65535: :jsonrpc/invalid-params (-32602);
  - no version to agree on: :acp/unsupported-protocol-version (-32022), :data
    {:requested :supported}.

  The rule is the one of the newest supported version (select-version).
  Version 1: the requested version when supported, otherwise the latest, so
  an agent that serves only version 1 answers 1 to a request for 2."
  ([requested] (negotiate [stable-version] requested))
  ([supported requested]
   (let [supported (distinct (seq supported))
         missing (remove (set (known-versions)) supported)]
     (cond
       (seq missing) (unregistered (first missing))

       (not (and (int? requested) (<= 0 requested 65535)))
       (errors/error :jsonrpc/invalid-params
                     {:message "protocolVersion must be an integer from 0 to 65535"})

       :else
       (or (when (seq supported) (select-version supported requested))
           (unsupported requested (sort supported) "Unsupported protocol version"))))))

;; ---------------------------------------------------------------------------
;; Version 1

(def ^:private v1-types
  {"AgentAuthCapabilities" v1/AgentAuthCapabilities
   "AgentCapabilities" v1/AgentCapabilities
   "Annotations" v1/Annotations
   "AuthAccount" v1/AuthAccount
   "AuthMethod" v1/AuthMethod
   "AuthStatusCapabilities" v1/AuthStatusCapabilities
   "AuthStatusRequest" v1/AuthStatusRequest
   "AuthStatusResponse" v1/AuthStatusResponse
   "AuthStatusUpdateNotification" v1/AuthStatusUpdateNotification
   "AuthenticateRequest" v1/AuthenticateRequest
   "AuthenticateResponse" v1/AuthenticateResponse
   "AvailableCommand" v1/AvailableCommand
   "BlobResourceContents" v1/BlobResourceContents
   "CancelNotification" v1/CancelNotification
   "CancelRequestNotification" v1/CancelRequestNotification
   "ClientCapabilities" v1/ClientCapabilities
   "ClientSessionCapabilities" v1/ClientSessionCapabilities
   "CloseSessionRequest" v1/CloseSessionRequest
   "CloseSessionResponse" v1/CloseSessionResponse
   "CompleteElicitationNotification" v1/CompleteElicitationNotification
   "ContentBlock" v1/ContentBlock
   "CreateElicitationRequest" v1/CreateElicitationRequest
   "CreateElicitationResponse" v1/CreateElicitationResponse
   "CreateTerminalRequest" v1/CreateTerminalRequest
   "CreateTerminalResponse" v1/CreateTerminalResponse
   "DeleteSessionRequest" v1/DeleteSessionRequest
   "DeleteSessionResponse" v1/DeleteSessionResponse
   "ElicitationCapabilities" v1/ElicitationCapabilities
   "ElicitationContentValue" v1/ElicitationContentValue
   "ElicitationPropertySchema" v1/ElicitationPropertySchema
   "ElicitationSchema" v1/ElicitationSchema
   "EnumOption" v1/EnumOption
   "EnvVariable" v1/EnvVariable
   "Error" v1/ErrorObject
   "Implementation" v1/Implementation
   "InitialSessionConfigOption" v1/InitialSessionConfigOption
   "InitializeRequest" v1/InitializeRequest
   "InitializeResponse" v1/InitializeResponse
   "KillTerminalRequest" v1/KillTerminalRequest
   "KillTerminalResponse" v1/KillTerminalResponse
   "ListSessionsRequest" v1/ListSessionsRequest
   "ListSessionsResponse" v1/ListSessionsResponse
   "LoadSessionRequest" v1/LoadSessionRequest
   "LoadSessionResponse" v1/LoadSessionResponse
   "LogoutRequest" v1/LogoutRequest
   "LogoutResponse" v1/LogoutResponse
   "McpServer" v1/McpServer
   "MultiSelectItems" v1/MultiSelectItems
   "NewSessionRequest" v1/NewSessionRequest
   "NewSessionResponse" v1/NewSessionResponse
   "PermissionOption" v1/PermissionOption
   "PlanEntry" v1/PlanEntry
   "PlanUpdateContent" v1/PlanUpdateContent
   "PromptRequest" v1/PromptRequest
   "PromptResponse" v1/PromptResponse
   "ReadTextFileRequest" v1/ReadTextFileRequest
   "ReadTextFileResponse" v1/ReadTextFileResponse
   "ReleaseTerminalRequest" v1/ReleaseTerminalRequest
   "ReleaseTerminalResponse" v1/ReleaseTerminalResponse
   "RequestId" v1/RequestId
   "RequestPermissionOutcome" v1/RequestPermissionOutcome
   "RequestPermissionRequest" v1/RequestPermissionRequest
   "RequestPermissionResponse" v1/RequestPermissionResponse
   "ResumeSessionRequest" v1/ResumeSessionRequest
   "ResumeSessionResponse" v1/ResumeSessionResponse
   "SessionCapabilities" v1/SessionCapabilities
   "SessionConfigOption" v1/SessionConfigOption
   "SessionConfigSelectOption" v1/SessionConfigSelectOption
   "SessionInfo" v1/SessionInfo
   "SessionModeState" v1/SessionModeState
   "SessionNotification" v1/SessionNotification
   "SessionOptionsCapabilities" v1/SessionOptionsCapabilities
   "SessionOptionsRequest" v1/SessionOptionsRequest
   "SessionOptionsResponse" v1/SessionOptionsResponse
   "SessionTitleCapabilities" v1/SessionTitleCapabilities
   "SessionUpdate" v1/SessionUpdate
   "SetSessionConfigOptionRequest" v1/SetSessionConfigOptionRequest
   "SetSessionConfigOptionResponse" v1/SetSessionConfigOptionResponse
   "SetSessionModeRequest" v1/SetSessionModeRequest
   "SetSessionModeResponse" v1/SetSessionModeResponse
   "SetSessionTitleRequest" v1/SetSessionTitleRequest
   "SetSessionTitleResponse" v1/SetSessionTitleResponse
   "StateUpdate" v1/StateUpdate
   "SubagentSessionCapabilities" v1/SubagentSessionCapabilities
   "SystemPrompt" v1/SystemPrompt
   "TerminalExitStatus" v1/TerminalExitStatus
   "TerminalOutputRequest" v1/TerminalOutputRequest
   "TerminalOutputResponse" v1/TerminalOutputResponse
   "TextResourceContents" v1/TextResourceContents
   "ToolCallContent" v1/ToolCallContent
   "ToolCallLocation" v1/ToolCallLocation
   "ToolCallUpdate" v1/ToolCallUpdate
   "WaitForTerminalExitRequest" v1/WaitForTerminalExitRequest
   "WaitForTerminalExitResponse" v1/WaitForTerminalExitResponse
   "WriteTextFileRequest" v1/WriteTextFileRequest
   "WriteTextFileResponse" v1/WriteTextFileResponse})

(defmethod method-table 1 ([] v1-methods/methods) ([_] v1-methods/methods))
(defmethod method-schemas 1 ([] v1/method-schemas) ([_] v1/method-schemas))
(defmethod type-schemas 1 ([] v1-types) ([_] v1-types))

(defmethod agent-capabilities 1
  ([impl] (capability/acp-agent-capabilities impl))
  ([_ impl] (capability/acp-agent-capabilities impl)))

(defmethod client-capabilities 1
  ([impl] (capability/acp-client-capabilities impl))
  ([_ impl] (capability/acp-client-capabilities impl)))

(defmethod select-version 1 [supported requested]
  (or (some #{requested} supported) (apply max supported)))
