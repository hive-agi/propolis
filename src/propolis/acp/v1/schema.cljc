(ns propolis.acp.v1.schema
  "ACP protocol-v1 wire shapes as malli schemas: the decoded maps the
  propolis.acp.v1 ports take and return (camelCase keyword keys, string enum
  values, `:_meta` for the schema's _meta). Hand-written from the ACP v1
  schema (schema/v1/schema.json, release schema-v1.39.1); the java-sdk
  records (acp-core 0.84.0) are the oracle in test-sdk, and
  test/golden/acp-upstream holds the upstream property and required sets the
  shape test compares against.

  Closed vocabularies are data (session-update-kinds, content-block-types,
  tool-kinds, ...), so a dispatcher or a generator never retypes them. Where
  upstream types an enum as open (`anyOf` the named values plus any string:
  notice severity, compaction status, system prompt mode, subagent state,
  auth state, config option category),
  the schema accepts any string and the named values are what a generator
  picks. JSON payloads with no fixed shape (_meta, rawInput, rawOutput) are
  string-keyed maps of JSON values. No SDK, no I/O.

  Sections: leaves; ContentBlock; tool calls, plans, commands, config
  options; SessionUpdate and SessionNotification; initialize and
  capabilities; session setup (new, load, resume, list, close, delete,
  set_mode, set_config_option, options, set_title); prompt and cancel;
  authenticate, logout and auth status;
  the client methods an agent calls (session/request_permission, fs/*,
  terminal/*, elicitation/*); $/cancel_request.")

;; ---------------------------------------------------------------------------
;; Closed vocabularies

(def session-update-kinds
  "SessionUpdate discriminators (the `sessionUpdate` member), in the order of
  schema.json SessionUpdate.oneOf (release schema-v1.39.1)."
  ["user_message_chunk" "agent_message_chunk" "agent_thought_chunk"
   "tool_call" "tool_call_update" "plan" "plan_update" "plan_removed"
   "available_commands_update" "current_mode_update" "config_option_update"
   "session_info_update" "usage_update" "notice" "compaction_update"
   "compaction_summary_chunk" "subagent_update" "session_message"
   "session_message_chunk"])

(def content-block-types ["text" "image" "audio" "resource_link" "resource"])
(def tool-kinds ["read" "edit" "delete" "move" "search" "execute" "think" "fetch" "switch_mode" "other"])
(def tool-call-statuses ["pending" "in_progress" "completed" "failed"])
(def tool-call-content-types ["content" "diff" "terminal"])
(def plan-entry-priorities ["high" "medium" "low"])
(def plan-entry-statuses ["pending" "in_progress" "completed"])
(def plan-update-types "PlanUpdateContent discriminators (`type`)." ["items" "markdown"])
(def roles ["assistant" "user"])
(def stop-reasons
  "Same five strings as propolis.core.lifecycle/acp-stop-reasons."
  ["end_turn" "max_tokens" "max_turn_requests" "refusal" "cancelled"])
(def permission-option-kinds ["allow_once" "allow_always" "reject_once" "reject_always"])
(def permission-outcomes "RequestPermissionOutcome discriminators (`outcome`)." ["cancelled" "selected"])
(def elicitation-modes "CreateElicitationRequest modes upstream names; others are open." ["form" "url"])
(def elicitation-actions "CreateElicitationResponse actions upstream names; others are open." ["accept" "decline" "cancel"])
(def elicitation-property-types
  "ElicitationPropertySchema discriminators (`type`) upstream names; others are open."
  ["string" "number" "integer" "boolean" "array"])
(def string-formats "StringPropertySchema.format (closed)." ["email" "uri" "date" "date-time"])

;; Open vocabularies: named values of an `anyOf [const..., {title other}]`.
(def notice-severities ["info" "warning" "error"])
(def compaction-statuses ["in_progress" "completed" "failed" "cancelled"])
(def system-prompt-modes ["append" "override"])
(def subagent-states "StateUpdate discriminators (`state`) of subagent_update." ["running" "idle" "requires_action" "unknown"])
(def idle-stop-reasons "IdleStateUpdate.stopReason named values: the five StopReasons and \"error\"." (conj stop-reasons "error"))
(def config-option-categories
  "SessionConfigOptionCategory named values. A client must not need one to
  work; a name that begins with _ is free for custom use."
  ["mode" "model" "model_config" "speed" "thought_level"])
(def auth-states
  "AuthState named values. A client treats a value it does not know as
  \"unknown\"."
  ["authenticated" "unauthenticated" "not_required" "unknown"])

;; ---------------------------------------------------------------------------
;; Leaves

(def JsonKey
  "The key of a JSON payload map: a string, or the keyword a keywordizing
  decoder (`:key-fn keyword`) makes of it, so both kinds of consumer
  validate. Generated as a string: what the SDK codec writes and reads."
  [:or {:gen/schema :string} :string :keyword])

(def Json
  "A JSON value as Clojure data: maps keyed by JsonKey, vectors, scalars."
  [:schema {:registry {::json [:or :string :boolean :int
                               [:double {:gen/NaN? false :gen/infinite? false}] :nil
                               [:vector {:gen/max 3} [:ref ::json]]
                               [:map-of {:gen/max 3} JsonKey [:ref ::json]]]}}
   [:ref ::json]])

(def Meta [:map-of {:gen/max 3} JsonKey Json])
(def JsonObject [:map-of {:gen/max 3} JsonKey Json])

(def ^:private dbl [:double {:gen/NaN? false :gen/infinite? false}])
(def ^:private uint32 [:int {:min 0 :max 4294967295 :gen/max 100000}])
(def ^:private uint64 [:int {:min 0 :gen/max 1000000}])
(def ^:private meta-entry [:_meta {:optional true} Meta])

(defn- open-enum
  "An upstream open enum: any string validates; a generator picks a named one."
  [named]
  [:string {:gen/elements named}])

(def Present
  "A capability object whose presence advertises it: {} or {:_meta ..}."
  [:map meta-entry])

(def EmptyResponse
  "A response with no members of its own (upstream: properties _meta only)."
  [:map meta-entry])

(def RequestId
  "JSON-RPC request id: null, an integer or a string."
  [:or :nil :int :string])

(def ErrorObject
  "schema.json Error: a JSON-RPC error object. The code is any integer
  (ErrorCode names eight, then `Other`)."
  [:map [:code :int] [:message :string] [:data {:optional true} Json]])

(def Annotations
  [:map
   [:audience {:optional true} [:vector {:gen/max 2} (into [:enum] roles)]]
   [:priority {:optional true} dbl]
   [:lastModified {:optional true} :string]
   meta-entry])

(def ^:private block-common [[:annotations {:optional true} Annotations] meta-entry])

;; ---------------------------------------------------------------------------
;; ContentBlock

(def TextResourceContents
  [:map [:uri :string] [:text :string] [:mimeType {:optional true} :string] meta-entry])
(def BlobResourceContents
  [:map [:uri :string] [:blob :string] [:mimeType {:optional true} :string] meta-entry])

(def ContentBlock
  [:multi {:dispatch :type}
   ["text" (into [:map [:type [:= "text"]] [:text :string]] block-common)]
   ["image" (into [:map [:type [:= "image"]] [:data :string] [:mimeType :string]
                   [:uri {:optional true} :string]] block-common)]
   ["audio" (into [:map [:type [:= "audio"]] [:data :string] [:mimeType :string]] block-common)]
   ["resource_link" (into [:map [:type [:= "resource_link"]] [:name :string] [:uri :string]
                           [:title {:optional true} :string] [:description {:optional true} :string]
                           [:mimeType {:optional true} :string] [:size {:optional true} [:int {:min 0}]]]
                          block-common)]
   ["resource" (into [:map [:type [:= "resource"]]
                      [:resource [:or TextResourceContents BlobResourceContents]]] block-common)]])

(def ^:private content-blocks [:vector {:gen/max 2} ContentBlock])

;; ---------------------------------------------------------------------------
;; Tool calls, plans, commands, config options

(def ToolCallContent
  [:multi {:dispatch :type}
   ["content" [:map [:type [:= "content"]] [:content ContentBlock]]]
   ["diff" [:map [:type [:= "diff"]] [:path :string] [:oldText {:optional true} :string] [:newText :string]]]
   ["terminal" [:map [:type [:= "terminal"]] [:terminalId :string]]]])

(def ToolCallLocation [:map [:path :string] [:line {:optional true} [:int {:min 0 :max 1000000}]]])

(def ^:private tool-call-fields
  [[:name {:optional true} :string]
   [:kind {:optional true} (into [:enum] tool-kinds)]
   [:status {:optional true} (into [:enum] tool-call-statuses)]
   [:content {:optional true} [:vector {:gen/max 2} ToolCallContent]]
   [:locations {:optional true} [:vector {:gen/max 2} ToolCallLocation]]
   [:rawInput {:optional true} JsonObject]
   [:rawOutput {:optional true} JsonObject]
   meta-entry])

(def ToolCallUpdate
  "schema.json ToolCallUpdate: the tool call a session/request_permission names
  (no sessionUpdate member); only toolCallId is required."
  (into [:map [:toolCallId :string] [:title {:optional true} :string]] tool-call-fields))

(def PlanEntry
  [:map [:content :string] [:priority (into [:enum] plan-entry-priorities)]
   [:status (into [:enum] plan-entry-statuses)]])

(def PlanUpdateContent
  "schema.json PlanUpdateContent: a whole plan, as items or as markdown."
  [:multi {:dispatch :type}
   ["items" [:map [:type [:= "items"]] [:planId :string]
             [:entries [:vector {:gen/max 3} PlanEntry]] meta-entry]]
   ["markdown" [:map [:type [:= "markdown"]] [:planId :string] [:content :string]
                [:path {:optional true} :string] meta-entry]]])

(def AvailableCommand
  [:map [:name :string] [:description :string] [:input {:optional true} [:map [:hint :string]]]])

(def SessionConfigSelectOption
  [:map [:value :string] [:name :string] [:description {:optional true} :string]])

(def SessionConfigOption
  [:multi {:dispatch :type}
   ["select" [:map [:type [:= "select"]] [:id :string] [:name :string]
              [:description {:optional true} :string] [:category {:optional true} (open-enum config-option-categories)]
              [:currentValue :string]
              [:options [:or
                         [:vector {:gen/max 2} SessionConfigSelectOption]
                         [:vector {:gen/min 1 :gen/max 2}
                          [:map [:group :string] [:name :string]
                           [:options [:vector {:gen/max 2} SessionConfigSelectOption]]]]]]]]
   ["boolean" [:map [:type [:= "boolean"]] [:id :string] [:name :string]
               [:description {:optional true} :string] [:category {:optional true} (open-enum config-option-categories)]
               [:currentValue :boolean]]]])

;; ---------------------------------------------------------------------------
;; SessionUpdate and SessionNotification

(defn- message-chunk [kind]
  [:map [:sessionUpdate [:= kind]] [:content ContentBlock]
   [:messageId {:optional true} :string] meta-entry])

(defn- update-of
  "One SessionUpdate variant: the discriminator, then `fields`, then _meta."
  [kind & fields]
  (-> [:map [:sessionUpdate [:= kind]]] (into fields) (conj meta-entry)))

(def SubagentSessionCapabilities [:map [:cancel {:optional true} Present] meta-entry])

(def StateUpdate
  "schema.json StateUpdate, the `state` of a subagent_update. Open: a state
  upstream does not name validates as {:state <string>}."
  [:multi {:dispatch :state}
   ["running" [:map [:state [:= "running"]] meta-entry]]
   ["idle" [:map [:state [:= "idle"]]
            [:stopReason {:optional true} (open-enum idle-stop-reasons)]
            [:error {:optional true} ErrorObject]
            meta-entry]]
   ["requires_action" [:map [:state [:= "requires_action"]] meta-entry]]
   ["unknown" [:map [:state [:= "unknown"]] meta-entry]]
   [:malli.core/default [:map [:state [:string {:gen/elements ["x_future_state"]}]]]]])

(def SessionUpdate
  [:multi {:dispatch :sessionUpdate}
   ["user_message_chunk" (message-chunk "user_message_chunk")]
   ["agent_message_chunk" (message-chunk "agent_message_chunk")]
   ["agent_thought_chunk" (message-chunk "agent_thought_chunk")]
   ["tool_call" (into [:map [:sessionUpdate [:= "tool_call"]] [:toolCallId :string] [:title :string]]
                      tool-call-fields)]
   ["tool_call_update" (into [:map [:sessionUpdate [:= "tool_call_update"]] [:toolCallId :string]
                              [:title {:optional true} :string]]
                             tool-call-fields)]
   ["plan" (update-of "plan" [:entries [:vector {:gen/max 3} PlanEntry]])]
   ["plan_update" (update-of "plan_update" [:plan PlanUpdateContent])]
   ["plan_removed" (update-of "plan_removed" [:planId :string])]
   ["available_commands_update" (update-of "available_commands_update"
                                           [:availableCommands [:vector {:gen/max 3} AvailableCommand]])]
   ["current_mode_update" (update-of "current_mode_update" [:currentModeId :string])]
   ["config_option_update" (update-of "config_option_update"
                                      [:configOptions [:vector {:gen/max 2} SessionConfigOption]])]
   ["session_info_update" (update-of "session_info_update"
                                     [:title {:optional true} :string] [:updatedAt {:optional true} :string])]
   ["usage_update" (update-of "usage_update"
                              [:used [:int {:min 0}]] [:size [:int {:min 0}]]
                              [:cost {:optional true} [:map [:amount dbl] [:currency :string]]])]
   ["notice" (update-of "notice"
                        [:severity (open-enum notice-severities)]
                        [:title [:string {:min 1}]]
                        [:description {:optional true} :string])]
   ["compaction_update" (update-of "compaction_update"
                                   [:compactionId :string]
                                   [:status (open-enum compaction-statuses)]
                                   [:summary {:optional true} content-blocks]
                                   [:error {:optional true} :string])]
   ["compaction_summary_chunk" (update-of "compaction_summary_chunk"
                                          [:compactionId :string] [:content ContentBlock])]
   ["subagent_update" (update-of "subagent_update"
                                 [:sessionId :string]
                                 [:title {:optional true} :string]
                                 [:description {:optional true} :string]
                                 [:capabilities {:optional true} SubagentSessionCapabilities]
                                 [:state {:optional true} StateUpdate]
                                 [:cwd {:optional true} :string]
                                 [:additionalDirectories {:optional true} [:vector {:gen/max 2} :string]])]
   ["session_message" (update-of "session_message"
                                 [:messageId :string]
                                 [:senderSessionId {:optional true} :string]
                                 [:recipientSessionId {:optional true} :string]
                                 [:senderMessageId {:optional true} :string]
                                 [:recipientMessageId {:optional true} :string]
                                 [:content {:optional true} content-blocks])]
   ["session_message_chunk" (update-of "session_message_chunk"
                                       [:messageId :string] [:content ContentBlock])]])

(def OpenSessionUpdate
  "SessionUpdate for a CLIENT reading an agent it did not build: every kind
  upstream names validates strictly, and a kind it does not name validates as
  {:sessionUpdate <string>} so a newer agent's update can be ignored rather
  than refused. Upstream's SessionUpdate is closed; this openness is the
  reader's forward-compatibility policy, not the wire contract."
  (conj SessionUpdate [:malli.core/default [:map [:sessionUpdate [:string {:gen/elements ["x_future_update"]}]]]]))

(def SessionNotification
  "The params of a session/update notification."
  [:map [:sessionId :string] [:update SessionUpdate] meta-entry])

(def OpenSessionNotification
  "SessionNotification over OpenSessionUpdate: what a client validates inbound."
  [:map [:sessionId :string] [:update OpenSessionUpdate] meta-entry])

;; ---------------------------------------------------------------------------
;; initialize and capabilities

(def Implementation
  [:map [:name :string] [:version :string] [:title {:optional true} :string]])

(def ElicitationCapabilities
  "Which elicitation modes the client serves; each present member is Present."
  [:map [:form {:optional true} Present] [:url {:optional true} Present] meta-entry])

(def ClientSessionCapabilities
  [:map
   [:compaction {:optional true} [:map]]
   [:configOptions {:optional true} [:map [:boolean {:optional true} Present] meta-entry]]
   [:notices {:optional true} [:map]]
   meta-entry])

(def ClientCapabilities
  [:map
   [:fs {:optional true} [:map [:readTextFile {:optional true} :boolean]
                          [:writeTextFile {:optional true} :boolean]
                          meta-entry]]
   [:terminal {:optional true} :boolean]
   [:session {:optional true} ClientSessionCapabilities]
   [:subagents {:optional true} Present]
   [:plan {:optional true} Present]
   [:auth {:optional true} [:map [:terminal {:optional true} :boolean] meta-entry]]
   [:elicitation {:optional true} ElicitationCapabilities]
   meta-entry])

(def InitializeRequest
  [:map [:protocolVersion [:int {:min 0 :max 65535}]]
   [:clientCapabilities {:optional true} ClientCapabilities]
   [:clientInfo {:optional true} Implementation]
   meta-entry])

(def ^:private nullable-meta [:_meta {:optional true} [:maybe Meta]])
(def ^:private capability [:map nullable-meta])

(def SessionOptionsCapabilities "An object advertises session/options." capability)

(def SessionTitleCapabilities "An object advertises session/set_title." capability)

(def AuthStatusCapabilities "An object advertises auth/status." capability)

(def AgentAuthCapabilities
  "AgentCapabilities.auth: status advertises auth/status, logout advertises
  logout. A null member means the same as an absent one: not supported."
  [:map
   [:status {:optional true} [:maybe AuthStatusCapabilities]]
   [:logout {:optional true} [:maybe capability]]
   nullable-meta])

(def SessionCapabilities
  "A member that is an object advertises it; for additionalDirectories,
  systemPrompt, options and title null means the same as absent: not
  supported. fork is unstable upstream. An agent that advertises options
  serves session/options and accepts configOptions on every session setup
  method it supports."
  (let [present [:map {:closed true}]]
    [:map
     [:list {:optional true} present] [:close {:optional true} present]
     [:resume {:optional true} present] [:delete {:optional true} present]
     [:fork {:optional true} present]
     [:additionalDirectories {:optional true} [:maybe capability]]
     [:systemPrompt {:optional true} [:maybe capability]]
     [:options {:optional true} [:maybe SessionOptionsCapabilities]]
     [:title {:optional true} [:maybe SessionTitleCapabilities]]
     nullable-meta]))

(def AgentCapabilities
  [:map
   [:loadSession {:optional true} :boolean]
   [:promptCapabilities {:optional true}
    [:map [:image {:optional true} :boolean] [:audio {:optional true} :boolean]
     [:embeddedContext {:optional true} :boolean]]]
   [:mcpCapabilities {:optional true}
    [:map [:http {:optional true} :boolean] [:sse {:optional true} :boolean]]]
   [:sessionCapabilities {:optional true} SessionCapabilities]
   [:auth {:optional true} [:maybe AgentAuthCapabilities]]
   meta-entry])

(def AuthMethod
  [:or
   [:map [:id :string] [:name :string] [:description {:optional true} :string]]
   [:map [:type [:= "terminal"]] [:id :string] [:name :string] [:description {:optional true} :string]
    [:args {:optional true} [:vector {:gen/max 2} :string]]
    [:env {:optional true} [:map-of {:gen/max 2} :string :string]]]])

(def InitializeResponse
  [:map [:protocolVersion [:int {:min 0 :max 65535}]]
   [:agentCapabilities {:optional true} AgentCapabilities]
   [:authMethods {:optional true} [:vector {:gen/max 2} AuthMethod]]
   [:agentInfo {:optional true} Implementation]
   meta-entry])

;; ---------------------------------------------------------------------------
;; Session setup: new, load, resume, list, close, delete, set_mode,
;; set_config_option, options, set_title

(def NameValue [:map [:name :string] [:value :string]])
(def EnvVariable [:map [:name :string] [:value :string] meta-entry])

(def McpServer
  [:or
   [:map [:name :string] [:command :string] [:args [:vector {:gen/max 2} :string]]
    [:env [:vector {:gen/max 2} NameValue]]]
   [:map [:type [:enum "http" "sse"]] [:name :string] [:url :string]
    [:headers [:vector {:gen/max 2} NameValue]]]])

(def ^:private mcp-servers [:vector {:gen/max 2} McpServer])
(def ^:private directories [:vector {:gen/max 2} :string])

(def SystemPrompt
  "A client-provided system prompt (stabilized RFD): appended to, or
  overriding, the agent's own."
  [:map [:mode (open-enum system-prompt-modes)] [:content content-blocks] meta-entry])

(def InitialSessionConfigOption
  "One initial config option value of a session setup request: the params of
  session/set_config_option without sessionId. An agent ignores an entry it
  cannot apply and answers -32602 when two entries name the same configId."
  [:multi {:dispatch #(if (= "boolean" (:type %)) :boolean :value-id)}
   [:boolean [:map [:configId :string] [:type [:= "boolean"]] [:value :boolean] nullable-meta]]
   [:value-id [:map [:configId :string] [:value :string] nullable-meta]]])

(def ^:private initial-options
  "Sent only to an agent that advertises sessionCapabilities.options."
  [:configOptions {:optional true} [:vector {:gen/max 2} InitialSessionConfigOption]])

(def NewSessionRequest
  [:map [:cwd :string] [:mcpServers mcp-servers]
   [:additionalDirectories {:optional true} directories]
   [:systemPrompt {:optional true} SystemPrompt]
   initial-options
   meta-entry])

(def SessionModeState
  [:map [:currentModeId :string]
   [:availableModes [:vector {:gen/max 2} [:map [:id :string] [:name :string]
                                           [:description {:optional true} :string]]]]])

(def NewSessionResponse
  [:map [:sessionId :string]
   [:modes {:optional true} SessionModeState]
   [:configOptions {:optional true} [:vector {:gen/max 2} SessionConfigOption]]
   meta-entry])

(def LoadSessionRequest
  [:map [:sessionId :string] [:cwd :string] [:mcpServers mcp-servers]
   [:additionalDirectories {:optional true} directories]
   [:systemPrompt {:optional true} SystemPrompt]
   initial-options
   meta-entry])

(def ^:private restored-session
  [:map [:modes {:optional true} SessionModeState]
   [:configOptions {:optional true} [:vector {:gen/max 2} SessionConfigOption]]
   meta-entry])

(def LoadSessionResponse restored-session)

(def ResumeSessionRequest
  "session/resume: unlike load, mcpServers is optional."
  [:map [:sessionId :string] [:cwd :string]
   [:mcpServers {:optional true} mcp-servers]
   [:additionalDirectories {:optional true} directories]
   [:systemPrompt {:optional true} SystemPrompt]
   initial-options
   meta-entry])

(def ResumeSessionResponse restored-session)

(def ListSessionsRequest
  "session/list: an optional cwd filter and an opaque pagination cursor."
  [:map [:cwd {:optional true} :string] [:cursor {:optional true} :string] meta-entry])

(def SessionInfo
  [:map [:sessionId :string] [:cwd :string]
   [:additionalDirectories {:optional true} directories]
   [:title {:optional true} :string] [:updatedAt {:optional true} :string]
   meta-entry])

(def ListSessionsResponse
  "nextCursor absent means the last page."
  [:map [:sessions [:vector {:gen/max 3} SessionInfo]]
   [:nextCursor {:optional true} :string]
   meta-entry])

(def ^:private session-request [:map [:sessionId :string] meta-entry])

(def CloseSessionRequest session-request)
(def CloseSessionResponse EmptyResponse)
(def DeleteSessionRequest session-request)
(def DeleteSessionResponse EmptyResponse)

(def SetSessionModeRequest [:map [:sessionId :string] [:modeId :string] meta-entry])
(def SetSessionModeResponse EmptyResponse)

(def SetSessionConfigOptionRequest
  "Either a boolean option ({:type \"boolean\" :value bool}) or a select value
  id ({:value string}, :type absent or anything but \"boolean\")."
  [:multi {:dispatch #(if (= "boolean" (:type %)) :boolean :value-id)}
   [:boolean [:map [:sessionId :string] [:configId :string]
              [:type [:= "boolean"]] [:value :boolean] meta-entry]]
   [:value-id [:map [:sessionId :string] [:configId :string] [:value :string] meta-entry]]])

(def SetSessionConfigOptionResponse
  [:map [:configOptions [:vector {:gen/max 2} SessionConfigOption]] meta-entry])

(def SessionOptionsRequest
  "session/options: which config options a session would start with. sessionId
  names an existing session and is sent only when the agent supports
  session/load or session/resume."
  [:map [:cwd :string]
   [:additionalDirectories {:optional true} directories]
   [:sessionId {:optional true} :string]
   meta-entry])

(def SessionOptionsResponse
  "A snapshot: the setup response has the values a session really starts with."
  restored-session)

(def SetSessionTitleRequest [:map [:sessionId :string] [:title :string] meta-entry])

(def SetSessionTitleResponse
  "title is the one the agent stored, which can differ from the one sent."
  [:map [:title :string] meta-entry])

;; ---------------------------------------------------------------------------
;; session/prompt, session/cancel

(def PromptRequest
  [:map [:sessionId :string] [:prompt [:vector {:gen/max 3} ContentBlock]] meta-entry])

(def PromptResponse
  [:map [:stopReason (into [:enum] stop-reasons)] meta-entry])

(def CancelNotification [:map [:sessionId :string] meta-entry])

;; ---------------------------------------------------------------------------
;; authenticate, logout, auth/status, auth/status_update

(def AuthenticateRequest [:map [:methodId :string] meta-entry])
(def AuthenticateResponse EmptyResponse)
(def LogoutRequest [:map meta-entry])
(def LogoutResponse EmptyResponse)

(def AuthAccount
  "An account or credential the agent has configured, for display only: no
  member may hold a secret or serve as a stable identifier."
  [:map [:label :string]
   [:description {:optional true} :string]
   [:active {:optional true} :boolean]
   [:name {:optional true} :string]
   [:email {:optional true} :string]
   [:organization {:optional true} :string]
   meta-entry])

(def AuthStatusRequest [:map meta-entry])

(def AuthStatusResponse
  "Whether the user must sign in before a session can start. Absent and empty
  accounts mean the same."
  [:map [:state (open-enum auth-states)]
   [:accounts {:optional true} [:vector {:gen/max 2} AuthAccount]]
   meta-entry])

(def AuthStatusUpdateNotification
  "auth/status_update, agent to client: the whole new status."
  AuthStatusResponse)

;; ---------------------------------------------------------------------------
;; Client methods: session/request_permission

(def PermissionOption
  [:map [:optionId :string] [:name :string] [:kind (into [:enum] permission-option-kinds)] meta-entry])

(def RequestPermissionRequest
  [:map [:sessionId :string] [:toolCall ToolCallUpdate]
   [:options [:vector {:gen/max 3} PermissionOption]] meta-entry])

(def RequestPermissionOutcome
  [:multi {:dispatch :outcome}
   ["cancelled" [:map [:outcome [:= "cancelled"]]]]
   ["selected" [:map [:outcome [:= "selected"]] [:optionId :string] meta-entry]]])

(def RequestPermissionResponse [:map [:outcome RequestPermissionOutcome] meta-entry])

;; ---------------------------------------------------------------------------
;; Client methods: fs/*

(def ReadTextFileRequest
  "path absolute; line 1-based; limit a line count."
  [:map [:sessionId :string] [:path :string]
   [:line {:optional true} uint32] [:limit {:optional true} uint32] meta-entry])

(def ReadTextFileResponse [:map [:content :string] meta-entry])

(def WriteTextFileRequest [:map [:sessionId :string] [:path :string] [:content :string] meta-entry])
(def WriteTextFileResponse EmptyResponse)

;; ---------------------------------------------------------------------------
;; Client methods: terminal/*

(def CreateTerminalRequest
  [:map [:sessionId :string] [:command :string]
   [:args {:optional true} [:vector {:gen/max 2} :string]]
   [:env {:optional true} [:vector {:gen/max 2} EnvVariable]]
   [:cwd {:optional true} :string]
   [:outputByteLimit {:optional true} uint64]
   meta-entry])

(def CreateTerminalResponse [:map [:terminalId :string] meta-entry])

(def ^:private terminal-request [:map [:sessionId :string] [:terminalId :string] meta-entry])

(def TerminalExitStatus
  [:map [:exitCode {:optional true} uint32] [:signal {:optional true} :string] meta-entry])

(def TerminalOutputRequest terminal-request)
(def TerminalOutputResponse
  [:map [:output :string] [:truncated :boolean]
   [:exitStatus {:optional true} TerminalExitStatus] meta-entry])

(def WaitForTerminalExitRequest terminal-request)
(def WaitForTerminalExitResponse TerminalExitStatus)

(def KillTerminalRequest terminal-request)
(def KillTerminalResponse EmptyResponse)

(def ReleaseTerminalRequest terminal-request)
(def ReleaseTerminalResponse EmptyResponse)

;; ---------------------------------------------------------------------------
;; Client methods: elicitation/create, elicitation/complete

(def EnumOption
  [:map [:const :string] [:title :string] [:description {:optional true} :string] meta-entry])

(defn- property-of
  "One ElicitationPropertySchema variant: type, title, description, `fields`, _meta."
  [type & fields]
  (-> [:map [:type [:= type]] [:title {:optional true} :string] [:description {:optional true} :string]]
      (into fields)
      (conj meta-entry)))

(def MultiSelectItems
  "Either plain string values ({:type \"string\" :enum [..]}) or titled ones
  ({:anyOf [EnumOption ..]})."
  [:or
   [:map [:type [:= "string"]] [:enum [:vector {:gen/max 3} :string]] meta-entry]
   [:map [:anyOf [:vector {:gen/max 3} EnumOption]] meta-entry]])

(def ElicitationPropertySchema
  "Open: a property type upstream does not name validates as {:type <string>}."
  [:multi {:dispatch :type}
   ["string" (property-of "string"
                          [:minLength {:optional true} uint32] [:maxLength {:optional true} uint32]
                          [:pattern {:optional true} :string]
                          [:format {:optional true} (into [:enum] string-formats)]
                          [:default {:optional true} :string]
                          [:enum {:optional true} [:vector {:gen/max 3} :string]]
                          [:oneOf {:optional true} [:vector {:gen/max 3} EnumOption]])]
   ["number" (property-of "number" [:minimum {:optional true} dbl] [:maximum {:optional true} dbl]
                          [:default {:optional true} dbl])]
   ["integer" (property-of "integer" [:minimum {:optional true} :int] [:maximum {:optional true} :int]
                           [:default {:optional true} :int])]
   ["boolean" (property-of "boolean" [:default {:optional true} :boolean])]
   ["array" (property-of "array" [:minItems {:optional true} uint64] [:maxItems {:optional true} uint64]
                         [:items MultiSelectItems]
                         [:default {:optional true} [:vector {:gen/max 3} :string]])]
   [:malli.core/default [:map [:type [:string {:gen/elements ["x_future_type"]}]]]]])

(def ElicitationSchema
  "The form a form-mode elicitation asks for: a flat object of properties
  keyed by property name (string keys: the names are data)."
  [:map
   [:type {:optional true} [:= "object"]]
   [:title {:optional true} :string]
   [:description {:optional true} :string]
   [:properties {:optional true} [:map-of {:gen/max 3} JsonKey ElicitationPropertySchema]]
   [:required {:optional true} [:vector {:gen/max 3} :string]]
   meta-entry])

(defn- elicitation-dispatch
  "[mode scope] of an elicitation/create params map: mode is \"form\", \"url\"
  or :other; scope is :request when it names a pending requestId, else :session."
  [x]
  [(get #{"form" "url"} (:mode x) :other) (if (contains? x :requestId) :request :session)])

(def CreateElicitationRequest
  "elicitation/create: form mode asks for requestedSchema, url mode sends the
  user to url and later reports elicitation/complete; a mode upstream does not
  name validates with its scope and message only. Every request is scoped to
  a session (sessionId, optional toolCallId) or to a pending request
  (requestId)."
  (let [session [[:sessionId :string] [:toolCallId {:optional true} :string]]
        request [[:requestId RequestId]]
        form [[:mode [:= "form"]] [:requestedSchema ElicitationSchema]]
        url [[:mode [:= "url"]] [:elicitationId :string] [:url :string]]
        other [[:mode [:string {:gen/elements ["x_future_mode"]}]]]
        shape (fn [scope mode] (-> [:map] (into scope) (into mode) (conj [:message :string] meta-entry)))]
    [:multi {:dispatch elicitation-dispatch}
     [["form" :session] (shape session form)]
     [["form" :request] (shape request form)]
     [["url" :session] (shape session url)]
     [["url" :request] (shape request url)]
     [[:other :session] (shape session other)]
     [[:other :request] (shape request other)]]))

(def ElicitationContentValue [:or :string :int dbl :boolean [:vector {:gen/max 3} :string]])

(def CreateElicitationResponse
  "Open on action: an action upstream does not name validates as {:action <string>}."
  [:multi {:dispatch :action}
   ["accept" [:map [:action [:= "accept"]]
              [:content {:optional true} [:map-of {:gen/max 3} JsonKey ElicitationContentValue]]
              meta-entry]]
   ["decline" [:map [:action [:= "decline"]] meta-entry]]
   ["cancel" [:map [:action [:= "cancel"]] meta-entry]]
   [:malli.core/default [:map [:action [:string {:gen/elements ["x_future_action"]}]] meta-entry]]])

(def CompleteElicitationNotification [:map [:elicitationId :string] meta-entry])

;; ---------------------------------------------------------------------------
;; $/cancel_request (either peer)

(def CancelRequestNotification
  "Ask the peer to cancel the request with this JSON-RPC id. Best effort: a
  cancelled request is answered with -32800 (:acp/request-cancelled)."
  [:map [:requestId RequestId] meta-entry])

;; ---------------------------------------------------------------------------
;; Method -> schemas

(def method-schemas
  "Wire method -> {:params schema :result schema}; :result is absent for a
  notification. Every method of propolis.acp.v1.methods with a stable v1
  schema; session/fork and providers/* are unstable upstream and absent."
  {"initialize"                 {:params InitializeRequest :result InitializeResponse}
   "authenticate"               {:params AuthenticateRequest :result AuthenticateResponse}
   "logout"                     {:params LogoutRequest :result LogoutResponse}
   "session/new"                {:params NewSessionRequest :result NewSessionResponse}
   "session/load"               {:params LoadSessionRequest :result LoadSessionResponse}
   "session/resume"             {:params ResumeSessionRequest :result ResumeSessionResponse}
   "session/list"               {:params ListSessionsRequest :result ListSessionsResponse}
   "session/close"              {:params CloseSessionRequest :result CloseSessionResponse}
   "session/delete"             {:params DeleteSessionRequest :result DeleteSessionResponse}
   "session/prompt"             {:params PromptRequest :result PromptResponse}
   "session/set_mode"           {:params SetSessionModeRequest :result SetSessionModeResponse}
   "session/set_config_option"  {:params SetSessionConfigOptionRequest :result SetSessionConfigOptionResponse}
   "session/options"            {:params SessionOptionsRequest :result SessionOptionsResponse}
   "session/set_title"          {:params SetSessionTitleRequest :result SetSessionTitleResponse}
   "auth/status"                {:params AuthStatusRequest :result AuthStatusResponse}
   "auth/status_update"         {:params AuthStatusUpdateNotification}
   "session/cancel"             {:params CancelNotification}
   "session/update"             {:params SessionNotification}
   "session/request_permission" {:params RequestPermissionRequest :result RequestPermissionResponse}
   "fs/read_text_file"          {:params ReadTextFileRequest :result ReadTextFileResponse}
   "fs/write_text_file"         {:params WriteTextFileRequest :result WriteTextFileResponse}
   "terminal/create"            {:params CreateTerminalRequest :result CreateTerminalResponse}
   "terminal/output"            {:params TerminalOutputRequest :result TerminalOutputResponse}
   "terminal/wait_for_exit"     {:params WaitForTerminalExitRequest :result WaitForTerminalExitResponse}
   "terminal/kill"              {:params KillTerminalRequest :result KillTerminalResponse}
   "terminal/release"           {:params ReleaseTerminalRequest :result ReleaseTerminalResponse}
   "elicitation/create"         {:params CreateElicitationRequest :result CreateElicitationResponse}
   "elicitation/complete"       {:params CompleteElicitationNotification}
   "$/cancel_request"           {:params CancelRequestNotification}})
