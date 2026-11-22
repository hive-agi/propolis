(ns propolis.acp.v1.schema
  "ACP protocol-v1 wire shapes as malli schemas: the decoded maps the
  propolis.acp.v1 ports take and return (camelCase keyword keys, string enum
  values, `:_meta` for the schema's _meta). Hand-written from the ACP v1
  schema; the java-sdk records (acp-core 0.81.0) are the oracle in test-sdk.

  Closed vocabularies are data (session-update-kinds, content-block-types,
  tool-kinds, ...), so a dispatcher or a generator never retypes them.
  JSON payloads with no fixed shape (_meta, rawInput, rawOutput) are
  string-keyed maps of JSON values. No SDK, no I/O.")

;; ---------------------------------------------------------------------------
;; Closed vocabularies

(def session-update-kinds
  "SessionUpdate discriminators (the `sessionUpdate` member), schema order."
  ["user_message_chunk" "agent_message_chunk" "agent_thought_chunk"
   "tool_call" "tool_call_update" "plan" "available_commands_update"
   "current_mode_update" "config_option_update" "session_info_update"
   "usage_update"])

(def content-block-types ["text" "image" "audio" "resource_link" "resource"])
(def tool-kinds ["read" "edit" "delete" "move" "search" "execute" "think" "fetch" "switch_mode" "other"])
(def tool-call-statuses ["pending" "in_progress" "completed" "failed"])
(def tool-call-content-types ["content" "diff" "terminal"])
(def plan-entry-priorities ["high" "medium" "low"])
(def plan-entry-statuses ["pending" "in_progress" "completed"])
(def roles ["assistant" "user"])
(def stop-reasons
  "Same five strings as propolis.core.lifecycle/acp-stop-reasons."
  ["end_turn" "max_tokens" "max_turn_requests" "refusal" "cancelled"])

;; ---------------------------------------------------------------------------
;; Leaves

(def Json
  "A JSON value as Clojure data: string-keyed maps, vectors, scalars."
  [:schema {:registry {::json [:or :string :boolean :int
                               [:double {:gen/NaN? false :gen/infinite? false}] :nil
                               [:vector {:gen/max 3} [:ref ::json]]
                               [:map-of {:gen/max 3} :string [:ref ::json]]]}}
   [:ref ::json]])

(def Meta [:map-of {:gen/max 3} :string Json])
(def JsonObject [:map-of {:gen/max 3} :string Json])

(def Annotations
  [:map
   [:audience {:optional true} [:vector {:gen/max 2} (into [:enum] roles)]]
   [:priority {:optional true} [:double {:gen/NaN? false :gen/infinite? false}]]
   [:lastModified {:optional true} :string]
   [:_meta {:optional true} Meta]])

(def ^:private block-common [[:annotations {:optional true} Annotations] [:_meta {:optional true} Meta]])

;; ---------------------------------------------------------------------------
;; ContentBlock

(def TextResourceContents
  [:map [:uri :string] [:text :string] [:mimeType {:optional true} :string] [:_meta {:optional true} Meta]])
(def BlobResourceContents
  [:map [:uri :string] [:blob :string] [:mimeType {:optional true} :string] [:_meta {:optional true} Meta]])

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

;; ---------------------------------------------------------------------------
;; Tool calls, plans, commands, config options

(def ToolCallContent
  [:multi {:dispatch :type}
   ["content" [:map [:type [:= "content"]] [:content ContentBlock]]]
   ["diff" [:map [:type [:= "diff"]] [:path :string] [:oldText {:optional true} :string] [:newText :string]]]
   ["terminal" [:map [:type [:= "terminal"]] [:terminalId :string]]]])

(def ToolCallLocation [:map [:path :string] [:line {:optional true} [:int {:min 0 :max 1000000}]]])

(def ^:private tool-call-fields
  [[:kind {:optional true} (into [:enum] tool-kinds)]
   [:status {:optional true} (into [:enum] tool-call-statuses)]
   [:content {:optional true} [:vector {:gen/max 2} ToolCallContent]]
   [:locations {:optional true} [:vector {:gen/max 2} ToolCallLocation]]
   [:rawInput {:optional true} JsonObject]
   [:rawOutput {:optional true} JsonObject]
   [:_meta {:optional true} Meta]])

(def PlanEntry
  [:map [:content :string] [:priority (into [:enum] plan-entry-priorities)]
   [:status (into [:enum] plan-entry-statuses)]])

(def AvailableCommand
  [:map [:name :string] [:description :string] [:input {:optional true} [:map [:hint :string]]]])

(def SessionConfigSelectOption
  [:map [:value :string] [:name :string] [:description {:optional true} :string]])

(def SessionConfigOption
  [:multi {:dispatch :type}
   ["select" [:map [:type [:= "select"]] [:id :string] [:name :string]
              [:description {:optional true} :string] [:category {:optional true} :string]
              [:currentValue :string]
              [:options [:or
                         [:vector {:gen/max 2} SessionConfigSelectOption]
                         [:vector {:gen/min 1 :gen/max 2}
                          [:map [:group :string] [:name :string]
                           [:options [:vector {:gen/max 2} SessionConfigSelectOption]]]]]]]]
   ["boolean" [:map [:type [:= "boolean"]] [:id :string] [:name :string]
               [:description {:optional true} :string] [:category {:optional true} :string]
               [:currentValue :boolean]]]])

;; ---------------------------------------------------------------------------
;; SessionUpdate and SessionNotification

(defn- message-chunk [kind]
  [:map [:sessionUpdate [:= kind]] [:content ContentBlock]
   [:messageId {:optional true} :string] [:_meta {:optional true} Meta]])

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
   ["plan" [:map [:sessionUpdate [:= "plan"]] [:entries [:vector {:gen/max 3} PlanEntry]]]]
   ["available_commands_update" [:map [:sessionUpdate [:= "available_commands_update"]]
                                 [:availableCommands [:vector {:gen/max 3} AvailableCommand]]]]
   ["current_mode_update" [:map [:sessionUpdate [:= "current_mode_update"]] [:currentModeId :string]]]
   ["config_option_update" [:map [:sessionUpdate [:= "config_option_update"]]
                            [:configOptions [:vector {:gen/max 2} SessionConfigOption]]]]
   ["session_info_update" [:map [:sessionUpdate [:= "session_info_update"]]
                           [:title {:optional true} :string] [:updatedAt {:optional true} :string]]]
   ["usage_update" [:map [:sessionUpdate [:= "usage_update"]]
                    [:used [:int {:min 0}]] [:size [:int {:min 0}]]
                    [:cost {:optional true}
                     [:map [:amount [:double {:gen/NaN? false :gen/infinite? false}]] [:currency :string]]]]]])

(def SessionNotification
  "The params of a session/update notification."
  [:map [:sessionId :string] [:update SessionUpdate] [:_meta {:optional true} Meta]])

;; ---------------------------------------------------------------------------
;; initialize

(def Implementation
  [:map [:name :string] [:version :string] [:title {:optional true} :string]])

(def ClientCapabilities
  [:map
   [:fs {:optional true} [:map [:readTextFile {:optional true} :boolean]
                          [:writeTextFile {:optional true} :boolean]]]
   [:terminal {:optional true} :boolean]
   [:_meta {:optional true} Meta]])

(def InitializeRequest
  [:map [:protocolVersion [:int {:min 0 :max 65535}]]
   [:clientCapabilities {:optional true} ClientCapabilities]
   [:clientInfo {:optional true} Implementation]
   [:_meta {:optional true} Meta]])

(def SessionCapabilities
  "Each present member is an (empty) object: presence advertises it."
  (let [present [:map {:closed true}]]
    [:map
     [:list {:optional true} present] [:close {:optional true} present]
     [:resume {:optional true} present] [:delete {:optional true} present]
     [:fork {:optional true} present]]))

(def AgentCapabilities
  [:map
   [:loadSession {:optional true} :boolean]
   [:promptCapabilities {:optional true}
    [:map [:image {:optional true} :boolean] [:audio {:optional true} :boolean]
     [:embeddedContext {:optional true} :boolean]]]
   [:mcpCapabilities {:optional true}
    [:map [:http {:optional true} :boolean] [:sse {:optional true} :boolean]]]
   [:sessionCapabilities {:optional true} SessionCapabilities]
   [:_meta {:optional true} Meta]])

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
   [:_meta {:optional true} Meta]])

;; ---------------------------------------------------------------------------
;; session/new, session/prompt, session/cancel

(def NameValue [:map [:name :string] [:value :string]])

(def McpServer
  [:or
   [:map [:name :string] [:command :string] [:args [:vector {:gen/max 2} :string]]
    [:env [:vector {:gen/max 2} NameValue]]]
   [:map [:type [:enum "http" "sse"]] [:name :string] [:url :string]
    [:headers [:vector {:gen/max 2} NameValue]]]])

(def NewSessionRequest
  [:map [:cwd :string] [:mcpServers [:vector {:gen/max 2} McpServer]]
   [:additionalDirectories {:optional true} [:vector {:gen/max 2} :string]]
   [:_meta {:optional true} Meta]])

(def SessionModeState
  [:map [:currentModeId :string]
   [:availableModes [:vector {:gen/max 2} [:map [:id :string] [:name :string]
                                           [:description {:optional true} :string]]]]])

(def NewSessionResponse
  [:map [:sessionId :string]
   [:modes {:optional true} SessionModeState]
   [:configOptions {:optional true} [:vector {:gen/max 2} SessionConfigOption]]
   [:_meta {:optional true} Meta]])

(def PromptRequest
  [:map [:sessionId :string] [:prompt [:vector {:gen/max 3} ContentBlock]] [:_meta {:optional true} Meta]])

(def PromptResponse
  [:map [:stopReason (into [:enum] stop-reasons)] [:_meta {:optional true} Meta]])

(def CancelNotification [:map [:sessionId :string] [:_meta {:optional true} Meta]])
