(ns propolis.acp.draft.v2
  "DRAFT. NOT STABLE. ACP protocol version 2 as published in the prerelease
  schema-v2.0.0-beta.9 of agent-client-protocol (2026-12-22,
  schema/v2/schema.json, meta.json, docs/protocol/v2/initialization.mdx).
  Method rows, type names and schemas change or vanish with the next beta; no
  stable table names them.

  Requiring this namespace is the opt-in: it registers version 2 with
  propolis.acp.versions, and everything is read there:

    (versions/method-table 2)               the methods
    (versions/method-schema 2 \"session/new\") its params and result schema
    (versions/type-schema 2 \"SessionUpdate\") any type of schema.json
    (versions/agent-capabilities 2 handlers)
    (versions/negotiate [1 2] requested)

  Schemas follow the published JSON Schema, on decoded maps with camelCase
  keyword keys:
  - null is accepted where upstream types it (in an update an absent member
    leaves a value unchanged and null clears it);
  - enums and tagged unions are open: a value or a variant upstream does not
    name validates with the members its `other` branch requires;
  - `format` and `contentEncoding` are annotations and are not checked, and
    the x-deserialize-* hints (a lenient reader's defaults) are not applied;
  - numbers are 64-bit integers and doubles: an integer above
    9223372036854775807 (upstream allows uint64) and a BigDecimal are refused,
    also inside free JSON such as _meta and rawOutput.

  Capabilities derive from a map of handlers, wire method name -> function
  (nil counts as absent):
  - agent: :session when all of session/new, list, resume, close, prompt and
    cancel are there; inside it :delete, :options and :title for
    session/delete, session/options and session/set_title. :auth {:status {}}
    for auth/status. The markers promise more than the method: :options also
    that session setup honours configOptions, :auth :status also that changes
    are sent as auth/status_update.
  - client: :elicitation {:form {}} for elicitation/create; a client that
    also serves url mode adds :url {}.
  Not derived, the caller adds them: prompt content kinds, MCP transports,
  additionalDirectories, systemPrompt, terminal authentication."
  (:require [clojure.walk :as walk]
            [propolis.acp.versions :as versions]))

(def protocol-version "The integer protocolVersion of initialize." 2)

(def schema-release
  "The agent-client-protocol release this namespace follows."
  "schema-v2.0.0-beta.9")

;; ---------------------------------------------------------------------------
;; Methods: keyword, wire name, params type, result type (nil: notification)

(def ^:private method-rows
  {:agent
   [[:initialize                "initialize"                "InitializeRequest"             "InitializeResponse"]
    [:auth/login                "auth/login"                "LoginAuthRequest"              "LoginAuthResponse"]
    [:auth/logout               "auth/logout"               "LogoutAuthRequest"             "LogoutAuthResponse"]
    [:auth/status               "auth/status"               "AuthStatusRequest"             "AuthStatusResponse"]
    [:session/new               "session/new"               "NewSessionRequest"             "NewSessionResponse"]
    [:session/resume            "session/resume"            "ResumeSessionRequest"          "ResumeSessionResponse"]
    [:session/list              "session/list"              "ListSessionsRequest"           "ListSessionsResponse"]
    [:session/close             "session/close"             "CloseSessionRequest"           "CloseSessionResponse"]
    [:session/delete            "session/delete"            "DeleteSessionRequest"          "DeleteSessionResponse"]
    [:session/options           "session/options"           "SessionOptionsRequest"         "SessionOptionsResponse"]
    [:session/set-title         "session/set_title"         "SetSessionTitleRequest"        "SetSessionTitleResponse"]
    [:session/set-config-option "session/set_config_option" "SetSessionConfigOptionRequest" "SetSessionConfigOptionResponse"]
    [:session/prompt            "session/prompt"            "PromptRequest"                 "PromptResponse"]
    [:session/cancel            "session/cancel"            "CancelSessionNotification"     nil]
    [:tool-call/cancel          "tool_call/cancel"          "CancelToolCallRequest"         "CancelToolCallResponse"]
    [:terminal/cancel           "terminal/cancel"           "CancelTerminalRequest"         "CancelTerminalResponse"]]
   :client
   [[:session/update             "session/update"             "UpdateSessionNotification"       nil]
    [:session/request-permission "session/request_permission" "RequestPermissionRequest"        "RequestPermissionResponse"]
    [:elicitation/create         "elicitation/create"         "CreateElicitationRequest"        "CreateElicitationResponse"]
    [:elicitation/complete       "elicitation/complete"       "CompleteElicitationNotification" nil]
    [:auth/status-update         "auth/status_update"         "AuthStatusUpdateNotification"    nil]]
   :both
   [[:$/cancel-request "$/cancel_request" "CancelRequestNotification" nil]]})

(def ^:private methods-v2
  (into {}
        (for [[side rows] method-rows
              [kw wire-name _ result] rows]
          [kw {:method wire-name :side side :kind (if result :request :notification)}])))

;; ---------------------------------------------------------------------------
;; Schema building blocks. In the table below [:ref "Name"] stands for the
;; row of that name and is replaced by it.

(def ^:private JsonKey [:or {:gen/schema :string} :string :keyword])

(def ^:private Json
  [:schema {:registry {::json [:or :string :boolean :int
                               [:double {:gen/NaN? false :gen/infinite? false}] :nil
                               [:vector {:gen/max 3} [:ref ::json]]
                               [:map-of {:gen/max 3} JsonKey [:ref ::json]]]}}
   [:ref ::json]])

(def ^:private JsonObject [:map-of {:gen/max 3} JsonKey Json])

(def ^:private uint [:int {:min 0 :gen/max 1000000}])

(defn- number
  "A JSON number, optionally bounded: a reader gives 1 as an integer."
  ([] [:or [:double {:gen/NaN? false :gen/infinite? false}] :int])
  ([lo hi] [:or [:double {:min (double lo) :max (double hi) :gen/NaN? false :gen/infinite? false}]
            [:int {:min lo :max hi}]]))

(defn- type-ref [n] [:ref n])
(defn- req [k schema] [k schema])
(defn- opt [k schema] [k {:optional true} schema])
(defn- nullable [k schema] [k {:optional true} [:maybe schema]])
(defn- list-of [schema] [:vector {:gen/max 2} schema])
(defn- some-of [schema] [:vector {:min 1 :gen/max 2} schema])

(def ^:private meta-field (nullable :_meta JsonObject))

(defn- fields [& entries] (into [:map] entries))
(defn- object [& entries] (conj (into [:map] entries) meta-field))

(defn- open-enum
  "Any string validates; a generator picks a named one."
  [& named]
  [:string {:gen/elements (vec named)}])

(defn- add-fields
  "Entries put in front of those of a :map, or of every branch of a :multi."
  [schema entries]
  (case (first schema)
    :map (-> [:map] (into entries) (into (rest schema)))
    :multi (into [:multi (second schema)]
                 (map (fn [[k branch]] [k (add-fields branch entries)]))
                 (drop 2 schema))))

(defn- variant
  "The members of the row `n` plus `entries`."
  [n & entries]
  [::variant n (vec entries)])

(defn- open-union
  "A union tagged by the string member `tag`. `variants`: tag value -> a
  schema without the tag; `other`: the entries of a variant not named there."
  [tag variants & other]
  (-> [:multi {:dispatch tag}]
      (into (for [[value schema] variants]
              [value [::variant schema [[tag [:= value]]]]]))
      (conj [:malli.core/default
             (into [:map [tag [:string {:gen/elements ["_custom"]}]]] other)])))

(defn- elicitation-scope
  "A request is about a session or about a pending request, never both."
  [x]
  (when (map? x)
    (case [(contains? x :requestId) (or (contains? x :sessionId) (contains? x :toolCallId))]
      [true false] :request
      [false true] :session
      :none)))

(def ^:private session-scope [(req :sessionId (type-ref "SessionId")) (nullable :toolCallId (type-ref "ToolCallId"))])
(def ^:private request-scope [(req :requestId (type-ref "RequestId"))])

(defn- scoped [& entries]
  [:multi {:dispatch elicitation-scope}
   [:session (into (apply fields entries) session-scope)]
   [:request (into (apply fields entries) request-scope)]])

(defn- select-items-kind [x]
  (when (map? x)
    (cond (not (contains? x :type)) :titled
          (= "string" (:type x)) "string"
          :else :other)))

(def ^:private config-value-variants
  {"id" (fields (req :value (type-ref "SessionConfigValueId")))
   "boolean" (fields (req :value :boolean))})

(def ^:private background (nullable :background (list-of (type-ref "BackgroundWork"))))

;; ---------------------------------------------------------------------------
;; Every type of schema.json, by its $defs name

(def ^:private rows
  {;; Identifiers and other scalars
   "AbsolutePath" :string
   "AuthMethodId" :string
   "CompactionId" :string
   "ElicitationId" :string
   "IdempotencyKey" [:string {:min 1 :max 255}]
   "MediaType" :string
   "MessageId" :string
   "PermissionOptionId" :string
   "PlanId" :string
   "ProtocolVersion" [:int {:min 0 :max 65535}]
   "RequestId" [:or :int :string]
   "SessionConfigGroupId" :string
   "SessionConfigId" :string
   "SessionConfigValueId" :string
   "SessionId" :string
   "SessionListCursor" :string
   "TerminalId" :string
   "ToolCallId" :string

   ;; Vocabularies
   "AuthState" (open-enum "authenticated" "unauthenticated" "not_required" "unknown")
   "CompactionStatus" (open-enum "in_progress" "completed" "failed" "cancelled")
   "DiffFileType" (open-enum "text" "binary" "directory" "symlink")
   "DiffPatchFormat" (open-enum "git_patch")
   "ElicitationSchemaType" [:enum "object"]
   "IconTheme" (open-enum "light" "dark")
   "NoticeSeverity" (open-enum "info" "warning" "error")
   "PermissionOptionKind" (open-enum "allow_once" "allow_always" "reject_once" "reject_always")
   "PlanEntryPriority" (open-enum "high" "medium" "low")
   "PlanEntryStatus" (open-enum "pending" "in_progress" "completed" "cancelled")
   "Role" (open-enum "assistant" "user")
   "SessionConfigOptionCategory" (open-enum "mode" "model" "model_config" "speed" "thought_level")
   "StringFormat" (open-enum "email" "uri" "date" "date-time")
   "SystemPromptMode" (open-enum "append" "override")
   "ToolCallStatus" (open-enum "pending" "in_progress" "paused" "completed" "failed" "cancelled")
   "ToolKind" (open-enum "read" "edit" "delete" "move" "search" "execute" "think" "fetch" "switch_mode" "other")

   ;; Envelopes. params and result are open: an extension method carries
   ;; any JSON. method-schemas says what a method of the protocol carries.
   "AgentRequest" (fields (req :id (type-ref "RequestId")) (req :method :string) (opt :params Json))
   "ClientRequest" (fields (req :id (type-ref "RequestId")) (req :method :string) (opt :params Json))
   "AgentNotification" (fields (req :method :string) (opt :params Json))
   "ClientNotification" (fields (req :method :string) (opt :params Json))
   "AgentResponse" [:or (fields (req :id (type-ref "RequestId")) (req :result Json))
                    (fields (req :id [:maybe (type-ref "RequestId")]) (req :error (type-ref "Error")))]
   "ClientResponse" [:or (fields (req :id (type-ref "RequestId")) (req :result Json))
                     (fields (req :id [:maybe (type-ref "RequestId")]) (req :error (type-ref "Error")))]
   "ExtNotification" Json
   "ExtRequest" Json
   "ExtResponse" Json

   ;; Errors
   "Error" [:multi {:dispatch :code}
            [-32022 (fields (req :code [:= -32022]) (req :message :string)
                            (req :data (type-ref "UnsupportedProtocolVersionErrorData")))]
            [:malli.core/default (fields (req :code (type-ref "ErrorCode")) (req :message :string)
                                         (opt :data (type-ref "ErrorData")))]]
   "ErrorCode" [:int {:gen/elements [-32700 -32600 -32601 -32602 -32603 -32800 -32000 -32002]}]
   "ErrorData" Json
   "SessionNotFoundErrorData" (object (req :sessionId (type-ref "SessionId")))
   "UnsupportedProtocolVersionErrorData" (object (req :requested (type-ref "ProtocolVersion"))
                                                 (req :supported (list-of (type-ref "ProtocolVersion"))))

   ;; Content
   "Annotations" (object (nullable :audience (list-of (type-ref "Role"))) (nullable :lastModified :string)
                         (nullable :priority (number 0 1)))
   "AudioContent" (object (req :data :string) (req :mimeType (type-ref "MediaType"))
                          (nullable :annotations (type-ref "Annotations")))
   "BlobResourceContents" (object (req :blob :string) (req :uri :string) (nullable :mimeType (type-ref "MediaType")))
   "ContentBlock" (open-union :type {"text" "TextContent" "image" "ImageContent" "audio" "AudioContent"
                                     "resource_link" "ResourceLink" "resource" "EmbeddedResource"})
   "EmbeddedResource" (object (req :resource (type-ref "EmbeddedResourceResource"))
                              (nullable :annotations (type-ref "Annotations")))
   "EmbeddedResourceResource" [:or (type-ref "TextResourceContents") (type-ref "BlobResourceContents")]
   "Icon" (object (req :src :string) (nullable :mimeType (type-ref "MediaType"))
                  (nullable :sizes (list-of :string)) (nullable :theme (type-ref "IconTheme")))
   "ImageContent" (object (req :data :string) (req :mimeType (type-ref "MediaType")) (nullable :uri :string)
                          (nullable :annotations (type-ref "Annotations")))
   "ResourceLink" (object (req :name :string) (req :uri :string) (nullable :title :string)
                          (nullable :description :string) (nullable :icons (list-of (type-ref "Icon")))
                          (nullable :mimeType (type-ref "MediaType")) (nullable :size uint)
                          (nullable :annotations (type-ref "Annotations")))
   "TextContent" (object (req :text :string) (nullable :annotations (type-ref "Annotations")))
   "TextResourceContents" (object (req :text :string) (req :uri :string) (nullable :mimeType (type-ref "MediaType")))

   ;; initialize
   "AgentAuthCapabilities" (object (nullable :status (type-ref "AuthStatusCapabilities")))
   "AgentCapabilities" (object (nullable :session (type-ref "SessionCapabilities"))
                               (nullable :auth (type-ref "AgentAuthCapabilities")))
   "AuthMethod" (open-union :type {"terminal" "AuthMethodTerminal" "agent" "AuthMethodAgent"}
                            (req :methodId (type-ref "AuthMethodId")) (req :name :string))
   "AuthMethodAgent" (object (req :methodId (type-ref "AuthMethodId")) (req :name :string) (nullable :description :string))
   "AuthMethodTerminal" (object (req :methodId (type-ref "AuthMethodId")) (req :name :string)
                                (nullable :description :string) (opt :args (list-of :string))
                                (opt :env (list-of (type-ref "EnvVariable"))))
   "AuthStatusCapabilities" (object)
   "ClientAuthCapabilities" (object (nullable :terminal (type-ref "TerminalAuthCapabilities")))
   "ClientCapabilities" (object (nullable :auth (type-ref "ClientAuthCapabilities"))
                                (nullable :elicitation (type-ref "ElicitationCapabilities")))
   "ElicitationCapabilities" (object (nullable :form (type-ref "ElicitationFormCapabilities"))
                                     (nullable :url (type-ref "ElicitationUrlCapabilities")))
   "ElicitationFormCapabilities" (object)
   "ElicitationUrlCapabilities" (object)
   "EnvVariable" (object (req :name :string) (req :value :string))
   "Implementation" (object (req :name :string) (nullable :title :string) (req :version :string))
   "InitializeRequest" (object (req :protocolVersion (type-ref "ProtocolVersion")) (req :info (type-ref "Implementation"))
                               (opt :capabilities (type-ref "ClientCapabilities")))
   "InitializeResponse" (object (req :protocolVersion (type-ref "ProtocolVersion")) (req :info (type-ref "Implementation"))
                                (opt :capabilities (type-ref "AgentCapabilities"))
                                (opt :authMethods (list-of (type-ref "AuthMethod"))))
   "McpCapabilities" (object (nullable :stdio (type-ref "McpStdioCapabilities")) (nullable :http (type-ref "McpHttpCapabilities")))
   "McpHttpCapabilities" (object)
   "McpStdioCapabilities" (object)
   "PromptAudioCapabilities" (object)
   "PromptCapabilities" (object (nullable :image (type-ref "PromptImageCapabilities"))
                                (nullable :audio (type-ref "PromptAudioCapabilities"))
                                (nullable :embeddedContext (type-ref "PromptEmbeddedContextCapabilities")))
   "PromptEmbeddedContextCapabilities" (object)
   "PromptImageCapabilities" (object)
   "SessionAdditionalDirectoriesCapabilities" (object)
   "SessionCapabilities" (object (nullable :prompt (type-ref "PromptCapabilities")) (nullable :mcp (type-ref "McpCapabilities"))
                                 (nullable :delete (type-ref "SessionDeleteCapabilities"))
                                 (nullable :additionalDirectories (type-ref "SessionAdditionalDirectoriesCapabilities"))
                                 (nullable :systemPrompt (type-ref "SessionSystemPromptCapabilities"))
                                 (nullable :options (type-ref "SessionOptionsCapabilities"))
                                 (nullable :title (type-ref "SessionTitleCapabilities")))
   "SessionDeleteCapabilities" (object)
   "SessionOptionsCapabilities" (object)
   "SessionSystemPromptCapabilities" (object (nullable :mode (type-ref "SessionSystemPromptModeCapabilities")))
   "SessionSystemPromptModeCapabilities" (object (nullable :override (type-ref "SessionSystemPromptOverrideCapabilities")))
   "SessionSystemPromptOverrideCapabilities" (object)
   "SessionTitleCapabilities" (object)
   "TerminalAuthCapabilities" (object)

   ;; auth/*
   "AuthAccount" (object (req :label :string) (nullable :description :string) (nullable :active :boolean)
                         (nullable :name :string) (nullable :email :string) (nullable :organization :string))
   "AuthStatusRequest" (object)
   "AuthStatusResponse" (object (req :state (type-ref "AuthState")) (opt :accounts (list-of (type-ref "AuthAccount"))))
   "AuthStatusUpdateNotification" (object (req :state (type-ref "AuthState")) (opt :accounts (list-of (type-ref "AuthAccount"))))
   "LoginAuthRequest" (object (req :methodId (type-ref "AuthMethodId")))
   "LoginAuthResponse" (object)
   "LogoutAuthRequest" (object)
   "LogoutAuthResponse" (object)

   ;; Session setup
   "CloseSessionRequest" (object (req :sessionId (type-ref "SessionId")))
   "CloseSessionResponse" (object)
   "DeleteSessionRequest" (object (req :sessionId (type-ref "SessionId")))
   "DeleteSessionResponse" (object)
   "HttpHeader" (object (req :name :string) (req :value :string))
   "ListSessionsRequest" (object (nullable :cwd (type-ref "AbsolutePath")) (nullable :cursor (type-ref "SessionListCursor")))
   "ListSessionsResponse" (object (req :sessions (list-of (type-ref "SessionInfo"))) (nullable :nextCursor (type-ref "SessionListCursor")))
   "McpServer" (open-union :type {"http" "McpServerHttp" "stdio" "McpServerStdio"})
   "McpServerHttp" (object (req :name :string) (req :url :string) (opt :headers (list-of (type-ref "HttpHeader"))))
   "McpServerStdio" (object (req :name :string) (req :command (type-ref "AbsolutePath")) (opt :args (list-of :string))
                            (opt :env (list-of (type-ref "EnvVariable"))))
   "NewSessionRequest" (object (req :cwd (type-ref "AbsolutePath"))
                               (opt :additionalDirectories (list-of (type-ref "AbsolutePath")))
                               (opt :mcpServers (list-of (type-ref "McpServer")))
                               (nullable :systemPrompt (type-ref "SystemPrompt"))
                               (opt :configOptions (list-of (type-ref "InitialSessionConfigOption"))))
   "NewSessionResponse" (object (req :sessionId (type-ref "SessionId"))
                                (opt :configOptions (list-of (type-ref "SessionConfigOption")))
                                (opt :availableCommands (list-of (type-ref "AvailableCommand"))))
   "ReplayFrom" (open-union :type {"start" "ReplayFromStart"})
   "ReplayFromStart" (object)
   "ResumeSessionRequest" (object (req :sessionId (type-ref "SessionId")) (req :cwd (type-ref "AbsolutePath"))
                                  (opt :additionalDirectories (list-of (type-ref "AbsolutePath")))
                                  (opt :mcpServers (list-of (type-ref "McpServer")))
                                  (nullable :replayFrom (type-ref "ReplayFrom"))
                                  (nullable :systemPrompt (type-ref "SystemPrompt"))
                                  (opt :configOptions (list-of (type-ref "InitialSessionConfigOption"))))
   "ResumeSessionResponse" (object (opt :configOptions (list-of (type-ref "SessionConfigOption")))
                                   (opt :availableCommands (list-of (type-ref "AvailableCommand"))))
   "SessionInfo" (object (req :sessionId (type-ref "SessionId")) (req :cwd (type-ref "AbsolutePath"))
                         (opt :additionalDirectories (list-of (type-ref "AbsolutePath")))
                         (nullable :title :string) (nullable :updatedAt :string))
   "SessionOptionsRequest" (object (req :cwd (type-ref "AbsolutePath"))
                                   (opt :additionalDirectories (list-of (type-ref "AbsolutePath")))
                                   (nullable :sessionId (type-ref "SessionId")))
   "SessionOptionsResponse" (object (opt :configOptions (list-of (type-ref "SessionConfigOption")))
                                    (opt :availableCommands (list-of (type-ref "AvailableCommand"))))
   "SetSessionTitleRequest" (object (req :sessionId (type-ref "SessionId")) (req :title :string))
   "SetSessionTitleResponse" (object (req :title :string))
   "SystemPrompt" (object (req :mode (type-ref "SystemPromptMode")) (req :content (some-of (type-ref "ContentBlock"))))

   ;; Config options
   "InitialSessionConfigOption" (variant (open-union :type config-value-variants (req :value Json))
                                         (req :configId (type-ref "SessionConfigId")) meta-field)
   "SessionConfigBoolean" (fields (req :currentValue :boolean))
   "SessionConfigOption" (variant (open-union :type {"select" "SessionConfigSelect" "boolean" "SessionConfigBoolean"})
                                  (req :configId (type-ref "SessionConfigId")) (req :name :string)
                                  (nullable :description :string)
                                  (nullable :category (type-ref "SessionConfigOptionCategory")) meta-field)
   "SessionConfigSelect" (fields (req :currentValue (type-ref "SessionConfigValueId"))
                                 (req :options (type-ref "SessionConfigSelectOptions")))
   "SessionConfigSelectGroup" (object (req :groupId (type-ref "SessionConfigGroupId")) (req :name :string)
                                      (req :options (some-of (type-ref "SessionConfigSelectOption"))))
   "SessionConfigSelectOption" (object (req :value (type-ref "SessionConfigValueId")) (req :name :string)
                                       (nullable :description :string))
   "SessionConfigSelectOptions" [:or (some-of (type-ref "SessionConfigSelectOption"))
                                 (some-of (type-ref "SessionConfigSelectGroup"))]
   "SetSessionConfigOptionRequest" (variant (open-union :type config-value-variants (req :value Json))
                                            (req :sessionId (type-ref "SessionId"))
                                            (req :configId (type-ref "SessionConfigId")) meta-field)
   "SetSessionConfigOptionResponse" (object (req :configOptions (list-of (type-ref "SessionConfigOption"))))

   ;; Commands
   "AvailableCommand" (open-union :type {"command" "Command"} (req :name :string) (req :description :string))
   "AvailableCommandInput" (open-union :type {"text" "TextCommandInput"})
   "Command" (object (req :name :string) (req :description :string) (nullable :input (type-ref "AvailableCommandInput")))
   "TextCommandInput" (object (req :hint :string))

   ;; session/prompt and the cancel methods
   "CancelRequestNotification" (object (req :requestId (type-ref "RequestId")))
   "CancelSessionNotification" (object (req :sessionId (type-ref "SessionId")))
   "CancelTerminalRequest" (object (req :sessionId (type-ref "SessionId")) (req :terminalId (type-ref "TerminalId")))
   "CancelTerminalResponse" (object)
   "CancelToolCallRequest" (object (req :sessionId (type-ref "SessionId")) (req :toolCallId (type-ref "ToolCallId")))
   "CancelToolCallResponse" (object)
   "PromptRequest" (object (req :sessionId (type-ref "SessionId")) (req :prompt (some-of (type-ref "ContentBlock")))
                           (nullable :idempotencyKey (type-ref "IdempotencyKey")))
   "PromptResponse" (object (req :messageId (type-ref "MessageId")))

   ;; Tool calls
   "Content" (object (req :content (type-ref "ContentBlock")))
   "Diff" (object (req :changes (some-of (type-ref "DiffChange"))) (nullable :patch (type-ref "DiffPatch")))
   "DiffChange" (variant (open-union :operation {"add" "DiffPathChange" "delete" "DiffPathChange" "modify" "DiffPathChange"
                                                 "move" "DiffPathPairChange" "copy" "DiffPathPairChange"})
                         (nullable :fileType (type-ref "DiffFileType")) (nullable :mimeType (type-ref "MediaType")) meta-field)
   "DiffPatch" (object (req :format (type-ref "DiffPatchFormat")) (req :text :string))
   "DiffPathChange" (fields (req :path (type-ref "AbsolutePath")))
   "DiffPathPairChange" (fields (req :oldPath (type-ref "AbsolutePath")) (req :path (type-ref "AbsolutePath")))
   "SessionReference" (object (req :sessionId (type-ref "SessionId")))
   "Terminal" (object (req :terminalId (type-ref "TerminalId")))
   "ToolCallCancelCapabilities" (object)
   "ToolCallCapabilities" (object (nullable :cancel (type-ref "ToolCallCancelCapabilities")))
   "ToolCallContent" (open-union :type {"content" "Content" "diff" "Diff" "terminal" "Terminal" "session" "SessionReference"})
   "ToolCallContentChunk" (object (req :toolCallId (type-ref "ToolCallId")) (req :content (type-ref "ToolCallContent")))
   "ToolCallLocation" (object (req :path (type-ref "AbsolutePath")) (nullable :line [:int {:min 1 :gen/max 1000000}]))
   "ToolCallUpdate" (object (req :toolCallId (type-ref "ToolCallId")) (nullable :name :string) (nullable :title :string)
                            (nullable :kind (type-ref "ToolKind")) (nullable :status (type-ref "ToolCallStatus"))
                            (nullable :content (list-of (type-ref "ToolCallContent")))
                            (nullable :locations (list-of (type-ref "ToolCallLocation")))
                            (opt :rawInput Json) (opt :rawOutput Json)
                            (nullable :capabilities (type-ref "ToolCallCapabilities")))

   ;; Terminals the agent owns
   "TerminalCancelCapabilities" (object)
   "TerminalCapabilities" (object (nullable :cancel (type-ref "TerminalCancelCapabilities")))
   "TerminalExitStatus" (object (nullable :exitCode :int) (nullable :signal :string))
   "TerminalOutput" (object (req :data :string))
   "TerminalOutputChunk" (object (req :terminalId (type-ref "TerminalId")) (req :data :string))
   "TerminalSize" (object (req :cols [:int {:min 1 :max 65535}]) (req :rows [:int {:min 1 :max 65535}]))
   "TerminalUpdate" (object (req :terminalId (type-ref "TerminalId")) (nullable :command :string)
                            (nullable :cwd (type-ref "AbsolutePath")) (nullable :output (type-ref "TerminalOutput"))
                            (nullable :exitStatus (type-ref "TerminalExitStatus")) (nullable :size (type-ref "TerminalSize"))
                            (nullable :capabilities (type-ref "TerminalCapabilities")))

   ;; session/update
   "AgentMessage" (object (req :messageId (type-ref "MessageId")) (nullable :content (list-of (type-ref "ContentBlock"))))
   "AgentThought" (object (req :messageId (type-ref "MessageId")) (nullable :content (list-of (type-ref "ContentBlock"))))
   "AvailableCommandsUpdate" (object (req :availableCommands (list-of (type-ref "AvailableCommand"))))
   "CompactionSummaryChunk" (object (req :compactionId (type-ref "CompactionId")) (req :content (type-ref "ContentBlock")))
   "CompactionUpdate" (object (req :compactionId (type-ref "CompactionId")) (nullable :status (type-ref "CompactionStatus"))
                              (nullable :summary (list-of (type-ref "ContentBlock"))) (nullable :error :string))
   "ConfigOptionUpdate" (object (req :configOptions (list-of (type-ref "SessionConfigOption"))))
   "ContentChunk" (object (req :messageId (type-ref "MessageId")) (req :content (type-ref "ContentBlock")))
   "Cost" (object (req :amount (number)) (req :currency :string))
   "Notice" (object (req :severity (type-ref "NoticeSeverity")) (req :title [:string {:min 1}]) (nullable :description :string))
   "PlanEntry" (object (req :content :string) (req :priority (type-ref "PlanEntryPriority")) (req :status (type-ref "PlanEntryStatus")))
   "PlanItems" (object (req :planId (type-ref "PlanId")) (req :entries (list-of (type-ref "PlanEntry"))))
   "PlanMarkdown" (object (req :planId (type-ref "PlanId")) (req :content :string) (nullable :path (type-ref "AbsolutePath")))
   "PlanRemoved" (object (req :planId (type-ref "PlanId")))
   "PlanUpdate" (object (req :plan (type-ref "PlanUpdateContent")))
   "PlanUpdateContent" (open-union :type {"items" "PlanItems" "markdown" "PlanMarkdown"} (req :planId (type-ref "PlanId")))
   "ReplayComplete" (object)
   "SessionInfoUpdate" (object (nullable :title :string) (nullable :updatedAt :string))
   "SessionUpdate" (open-union :sessionUpdate
                               {"user_message_chunk" "ContentChunk"
                                "user_message" "UserMessage"
                                "agent_message_chunk" "ContentChunk"
                                "agent_message" "AgentMessage"
                                "agent_thought_chunk" "ContentChunk"
                                "agent_thought" "AgentThought"
                                "state_update" "StateUpdate"
                                "tool_call_content_chunk" "ToolCallContentChunk"
                                "tool_call_update" "ToolCallUpdate"
                                "terminal_update" "TerminalUpdate"
                                "terminal_output_chunk" "TerminalOutputChunk"
                                "plan_update" "PlanUpdate"
                                "plan_removed" "PlanRemoved"
                                "available_commands_update" "AvailableCommandsUpdate"
                                "config_option_update" "ConfigOptionUpdate"
                                "session_info_update" "SessionInfoUpdate"
                                "usage_update" "UsageUpdate"
                                "notice" "Notice"
                                "compaction_update" "CompactionUpdate"
                                "compaction_summary_chunk" "CompactionSummaryChunk"
                                "replay_complete" "ReplayComplete"
                                "subagent_update" "SubagentUpdate"
                                "session_message" "SessionMessage"
                                "session_message_chunk" "SessionMessageChunk"})
   "UpdateSessionNotification" (object (req :sessionId (type-ref "SessionId")) (req :update (type-ref "SessionUpdate")))
   "UsageUpdate" (object (nullable :used uint) (nullable :size uint) (nullable :cost (type-ref "Cost")))
   "UserMessage" (object (req :messageId (type-ref "MessageId")) (nullable :content (list-of (type-ref "ContentBlock"))))

   ;; Session state and background work
   "BackgroundSubagent" (object (req :sessionId (type-ref "SessionId")))
   "BackgroundTerminal" (object (req :terminalId (type-ref "TerminalId")))
   "BackgroundToolCall" (object (req :toolCallId (type-ref "ToolCallId")))
   "BackgroundWork" (open-union :type {"terminal" "BackgroundTerminal" "tool_call" "BackgroundToolCall"
                                       "subagent" "BackgroundSubagent"})
   "ErrorStopReason" (fields (nullable :error (type-ref "Error")))
   "IdleStateUpdate" [:multi {:dispatch :stopReason}
                      ["error" (object background (req :stopReason [:= "error"]) (nullable :error (type-ref "Error")))]
                      [:malli.core/default
                       (object background (nullable :stopReason (open-enum "end_turn" "max_tokens" "max_turn_requests"
                                                                           "refusal" "cancelled")))]]
   "RequiresActionStateUpdate" (object background)
   "RunningStateUpdate" (object background)
   "StateUpdate" (open-union :state {"running" "RunningStateUpdate" "idle" "IdleStateUpdate"
                                     "requires_action" "RequiresActionStateUpdate" "unknown" "UnknownStateUpdate"})
   "UnknownStateUpdate" (object background)

   ;; Subagents
   "SessionCancelCapabilities" (object)
   "SessionMessage" (object (req :messageId (type-ref "MessageId")) (nullable :senderSessionId (type-ref "SessionId"))
                            (nullable :recipientSessionId (type-ref "SessionId")) (nullable :senderMessageId (type-ref "MessageId"))
                            (nullable :recipientMessageId (type-ref "MessageId"))
                            (nullable :content (list-of (type-ref "ContentBlock"))))
   "SessionMessageChunk" (object (req :messageId (type-ref "MessageId")) (req :content (type-ref "ContentBlock")))
   "SubagentSessionCapabilities" (object (nullable :cancel (type-ref "SessionCancelCapabilities")))
   "SubagentUpdate" (object (req :sessionId (type-ref "SessionId")) (nullable :title :string) (nullable :description :string)
                            (nullable :capabilities (type-ref "SubagentSessionCapabilities"))
                            (nullable :state (type-ref "StateUpdate")) (nullable :cwd (type-ref "AbsolutePath"))
                            (nullable :additionalDirectories (list-of (type-ref "AbsolutePath"))))

   ;; session/request_permission
   "CancelledPermissionOutcome" (object)
   "CommandPermissionSubject" (object (req :command :string) (req :cwd (type-ref "AbsolutePath"))
                                      (nullable :toolCallId (type-ref "ToolCallId")) (nullable :terminalId (type-ref "TerminalId")))
   "PermissionOption" (object (req :optionId (type-ref "PermissionOptionId")) (req :name :string)
                              (req :kind (type-ref "PermissionOptionKind")))
   "RequestPermissionOutcome" (open-union :outcome {"cancelled" "CancelledPermissionOutcome" "selected" "SelectedPermissionOutcome"})
   "RequestPermissionRequest" (object (req :sessionId (type-ref "SessionId")) (req :title :string) (nullable :description :string)
                                      (nullable :subject (type-ref "RequestPermissionSubject"))
                                      (req :options (some-of (type-ref "PermissionOption"))))
   "RequestPermissionResponse" (object (req :outcome (type-ref "RequestPermissionOutcome")))
   "RequestPermissionSubject" (open-union :type {"tool_call" "ToolCallPermissionSubject" "command" "CommandPermissionSubject"})
   "SelectedPermissionOutcome" (object (req :optionId (type-ref "PermissionOptionId")))
   "ToolCallPermissionSubject" (object (req :toolCall (type-ref "ToolCallUpdate")))

   ;; elicitation/*
   "BooleanPropertySchema" (object (nullable :title :string) (nullable :description :string) (nullable :default :boolean))
   "CompleteElicitationNotification" (object (req :elicitationId (type-ref "ElicitationId")))
   "CreateElicitationRequest" (variant [:multi {:dispatch :mode}
                                        ["form" (variant "ElicitationFormMode" (req :mode [:= "form"]))]
                                        ["url" (variant "ElicitationUrlMode" (req :mode [:= "url"]))]
                                        [:malli.core/default (scoped (req :mode [:string {:gen/elements ["_custom"]}]))]]
                                       (req :message :string) meta-field)
   "CreateElicitationResponse" (variant (open-union :action {"accept" "ElicitationAcceptAction"
                                                             "decline" (fields) "cancel" (fields)})
                                        meta-field)
   "ElicitationAcceptAction" (fields (nullable :content [:map-of {:gen/max 3} JsonKey (type-ref "ElicitationContentValue")]))
   "ElicitationContentValue" Json
   "ElicitationFormMode" (scoped (req :requestedSchema (type-ref "ElicitationSchema")))
   "ElicitationPropertySchema" (open-union :type {"string" "StringPropertySchema" "number" "NumberPropertySchema"
                                                  "integer" "IntegerPropertySchema" "boolean" "BooleanPropertySchema"
                                                  "array" "MultiSelectPropertySchema"})
   "ElicitationRequestScope" [:multi {:dispatch elicitation-scope} [:request (into [:map] request-scope)]]
   "ElicitationSchema" (object (req :type (type-ref "ElicitationSchemaType")) (nullable :title :string)
                               (nullable :description :string)
                               (req :properties [:map-of {:gen/max 3} JsonKey (type-ref "ElicitationPropertySchema")])
                               (nullable :required (list-of :string)))
   "ElicitationSessionScope" [:multi {:dispatch elicitation-scope} [:session (into [:map] session-scope)]]
   "ElicitationUrlMode" (scoped (req :elicitationId (type-ref "ElicitationId")) (req :url :string))
   "EnumOption" (object (req :const :string) (req :title :string) (nullable :description :string))
   "IntegerPropertySchema" (object (nullable :title :string) (nullable :description :string) (nullable :minimum :int)
                                   (nullable :maximum :int) (nullable :default :int))
   "MultiSelectItems" [:multi {:dispatch select-items-kind}
                       ["string" (variant "StringMultiSelectItems" (req :type [:= "string"]))]
                       [:titled (object (req :anyOf (some-of (type-ref "EnumOption"))))]
                       [:other (fields (req :type [:string {:gen/elements ["_custom"]}]))]]
   "MultiSelectPropertySchema" (object (nullable :title :string) (nullable :description :string) (nullable :minItems uint)
                                       (nullable :maxItems uint) (req :items (type-ref "MultiSelectItems"))
                                       (nullable :default (list-of :string)))
   "NumberPropertySchema" (object (nullable :title :string) (nullable :description :string) (nullable :minimum (number))
                                  (nullable :maximum (number)) (nullable :default (number)))
   "StringMultiSelectItems" (object (req :enum (some-of :string)))
   "StringPropertySchema" (object (nullable :title :string) (nullable :description :string) (nullable :minLength uint)
                                  (nullable :maxLength uint) (nullable :format (type-ref "StringFormat"))
                                  (nullable :default :string) (nullable :enum (some-of :string))
                                  (nullable :oneOf (some-of (type-ref "EnumOption"))))
   "TitledMultiSelectItems" [:multi {:dispatch select-items-kind}
                             [:titled (object (req :anyOf (some-of (type-ref "EnumOption"))))]]})

(defn- type-ref? [x]
  (and (vector? x) (= :ref (first x)) (string? (second x))))

(defn- resolve-type
  "The schema of row `n` with every type-ref and variant replaced. No type of
  schema.json refers to itself."
  [table n]
  (letfn [(row [n] (or (get table n) (throw (ex-info "unknown ACP v2 type" {:type n}))))
          (expand [x]
            (walk/prewalk
             (fn [v]
               (cond
                 (type-ref? v) (expand (row (second v)))
                 (and (vector? v) (= ::variant (first v)))
                 (let [[_ base entries] v]
                   (add-fields (expand (if (string? base) (row base) base)) entries))
                 :else v))
             x))]
    (expand (row n))))

(def ^:private types
  (into {} (map (fn [n] [n (resolve-type rows n)])) (keys rows)))

(def ^:private schemas
  (into {}
        (for [[_ method-group] method-rows
              [_ wire-name params result] method-group]
          [wire-name (cond-> {:params (types params)}
                       result (assoc :result (types result)))])))

;; ---------------------------------------------------------------------------
;; Capabilities

(defn- serves? [handlers wire-name]
  (and (map? handlers) (some? (get handlers wire-name))))

(def ^:private session-baseline
  ["session/new" "session/list" "session/resume" "session/close" "session/prompt" "session/cancel"])

(defn- agent-capabilities-v2 [handlers]
  (let [marker (fn [caps k wire-name] (cond-> caps (serves? handlers wire-name) (assoc k {})))]
    (cond-> {}
      (every? #(serves? handlers %) session-baseline)
      (assoc :session (-> {}
                          (marker :delete "session/delete")
                          (marker :options "session/options")
                          (marker :title "session/set_title")))
      (serves? handlers "auth/status")
      (assoc :auth {:status {}}))))

(defn- client-capabilities-v2 [handlers]
  (cond-> {}
    (serves? handlers "elicitation/create") (assoc :elicitation {:form {}})))

;; ---------------------------------------------------------------------------
;; Registration

(defmethod versions/method-schemas 2 [_] schemas)
(defmethod versions/type-schemas 2 [_] types)
(defmethod versions/agent-capabilities 2 [_ handlers] (agent-capabilities-v2 handlers))
(defmethod versions/client-capabilities 2 [_ handlers] (client-capabilities-v2 handlers))

(defmethod versions/select-version 2 [supported requested]
  (last (sort (filter #(<= % requested) supported))))

;; Last: versions/known-versions lists a version by its method table.
(defmethod versions/method-table 2 [_] methods-v2)
