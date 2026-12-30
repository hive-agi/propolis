(ns propolis.acp.sdk.codec
  "Pure codecs between ACP v1 wire maps (propolis.acp.v1.schema) and the
  official java-sdk records (acp-core 0.84.0, AcpSchema$*). JVM only; lives
  under the :sdk alias.

  Maps use the wire's camelCase keyword keys and string enum values; the
  schema's _meta is the key :_meta. Records are built ONLY through the SDK's
  own canonical constructors and factories (StopReason/of, ToolKind/of,
  SessionConfigSelectOptions/grouped ...). No JSON is written here: the SDK's
  AcpJsonMapper owns the wire. No I/O.

  Direction names: `->x` builds an SDK record from a map, `x->map` reads one.

  Normalisations (what map -> record -> JSON -> record -> map does not keep):
  - nil and absent are one value: absent members decode as absent.
  - JSON payloads (_meta, rawInput, rawOutput, unknown-variant fields, error
    data) decode with string keys and Jackson numbers (whole numbers as
    Integer or Long, which = the input longs; fractions as Double).
  - An unknown ContentBlock type or SessionUpdate kind round-trips as the
    SDK's Unknown* record: its members come back with keyword keys at the
    top level and string keys below.
  - SessionCapabilities members are presence flags: any value decodes as {}.
  - AgentCapabilities is built through AgentCapabilities/builder, which fills
    the baseline: an absent loadSession decodes as false, an absent
    mcpCapabilities as {:http false :sse false} and an absent
    promptCapabilities as {:image false :audio false :embeddedContext false}.
  - Methods with no hand codec here (session/load, session/resume,
    session/list, session/close, session/delete, session/set_mode,
    session/set_config_option, authenticate, logout) cross through
    `record->map` / `map->record`, i.e. the SDK's own AcpJsonMapper
    convertValue: every key comes back a keyword, _meta included.

  Not carried, because acp-core 0.84.0 has no member for them: systemPrompt
  and configOptions of a session setup request, the agent capabilities
  auth.status and sessionCapabilities options, title and systemPrompt. They
  are dropped in both directions.

  Errors: an encode of an invalid map throws. `encode` wraps any `->x` and
  returns a propolis.core.errors value (-32602) instead, for the edge."
  (:require [propolis.core.errors :as errors])
  (:import (java.util ArrayList HashMap LinkedHashMap List Map)
           (com.agentclientprotocol.sdk.error AcpErrorCodes AcpProtocolException)
           (com.agentclientprotocol.sdk.json AcpJsonMapper)
           (com.agentclientprotocol.sdk.spec
            AcpSchema$AgentAuthCapabilities AcpSchema$LogoutCapabilities
            AcpSchema$AgentCapabilities AcpSchema$AgentMessageChunk AcpSchema$AgentThoughtChunk
            AcpSchema$Annotations AcpSchema$AudioContent AcpSchema$AuthCapabilities AcpSchema$AuthMethodAgent
            AcpSchema$ElicitationCapabilities AcpSchema$ElicitationFormCapabilities AcpSchema$ElicitationUrlCapabilities
            AcpSchema$AuthMethodTerminal AcpSchema$AvailableCommand AcpSchema$AvailableCommandInput
            AcpSchema$AvailableCommandsUpdate AcpSchema$BlobResourceContents AcpSchema$CancelNotification
            AcpSchema$ClientCapabilities AcpSchema$ConfigOptionUpdate AcpSchema$Cost
            AcpSchema$CurrentModeUpdate AcpSchema$EnvVariable AcpSchema$FileSystemCapability
            AcpSchema$GroupedSelectOptions AcpSchema$HttpHeader AcpSchema$ImageContent
            AcpSchema$Implementation AcpSchema$InitializeRequest AcpSchema$InitializeResponse
            AcpSchema$McpCapabilities AcpSchema$McpServerHttp AcpSchema$McpServerSse
            AcpSchema$McpServerStdio AcpSchema$NewSessionRequest AcpSchema$NewSessionResponse
            AcpSchema$Plan AcpSchema$PlanEntry AcpSchema$PlanEntryPriority AcpSchema$PlanEntryStatus
            AcpSchema$PromptCapabilities AcpSchema$PromptRequest AcpSchema$PromptResponse
            AcpSchema$Resource AcpSchema$ResourceLink AcpSchema$Role AcpSchema$SessionCapabilities
            AcpSchema$SessionConfigBoolean AcpSchema$SessionConfigSelect AcpSchema$SessionConfigSelectGroup
            AcpSchema$SessionConfigSelectOption AcpSchema$SessionConfigSelectOptions
            AcpSchema$SessionInfoUpdate AcpSchema$SessionMode AcpSchema$SessionModeState
            AcpSchema$SessionNotification AcpSchema$StopReason AcpSchema$TextContent
            AcpSchema$TextResourceContents AcpSchema$ToolCall AcpSchema$ToolCallContentBlock
            AcpSchema$ToolCallDiff AcpSchema$ToolCallLocation AcpSchema$ToolCallStatus
            AcpSchema$ToolCallTerminal AcpSchema$ToolCallUpdateNotification AcpSchema$ToolKind
            AcpSchema$UngroupedSelectOptions AcpSchema$UnknownContentBlock AcpSchema$UnknownSessionUpdate
            AcpSchema$UnknownToolCallContent AcpSchema$UsageUpdate AcpSchema$UserMessageChunk)))

(set! *warn-on-reflection* true)

;; ---------------------------------------------------------------------------
;; Leaves: JSON payloads, lists, absent members

(defn- k->s [k] (if (keyword? k) (subs (str k) 1) (str k)))

(defn ->json
  "Clojure JSON-ish value -> Java value Jackson writes: string-keyed
  LinkedHashMaps, ArrayLists, scalars."
  [v]
  (cond
    (map? v) (let [m (LinkedHashMap.)] (doseq [[k x] v] (.put m (k->s k) (->json x))) m)
    (or (vector? v) (seq? v) (set? v)) (ArrayList. ^java.util.Collection (mapv ->json v))
    (keyword? v) (k->s v)
    :else v))

(defn json->clj
  "Java value from a record -> Clojure value (string-keyed maps, vectors)."
  [v]
  (cond
    (instance? Map v) (into {} (map (fn [[k x]] [(str k) (json->clj x)])) v)
    (instance? List v) (mapv json->clj v)
    :else v))

(defn- jmap ^Map [m] (when (some? m) (->json m)))
(defn- jlist ^List [f xs] (when (some? xs) (ArrayList. ^java.util.Collection (mapv f xs))))
(defn- strs ^List [xs] (jlist identity xs))
(defn- vecs [f ^List xs] (when (some? xs) (mapv f xs)))
(defn- long* ^Long [x] (when (some? x) (Long/valueOf (long x))))
(defn- int* ^Integer [x] (when (some? x) (Integer/valueOf (int x))))
(defn- double* ^Double [x] (when (some? x) (Double/valueOf (double x))))

(defn- present
  "Drop absent (nil) members: the decode side of the normalisation."
  [m]
  (into {} (remove (comp nil? val)) m))

(defn- with-meta* [m meta] (present (assoc m :_meta (some-> meta json->clj))))

(defn- refuse [kind data]
  (throw (ex-info (str "acp codec: " (name kind))
                  {:propolis/error (errors/error :jsonrpc/invalid-params
                                                 {:message (str "acp codec: " (name kind) " " (pr-str data))})
                   :kind kind :data data})))

(defn- unknown-fields ^Map [m discriminator]
  (->json (dissoc m discriminator)))

(defn- unknown->map [discriminator type ^Map fields]
  (into {discriminator type}
        (map (fn [[k v]] [(keyword (str k)) (json->clj v)]))
        fields))

;; ---------------------------------------------------------------------------
;; Annotations and ContentBlock (text image audio resource_link resource)

(defn ->annotations ^AcpSchema$Annotations [a]
  (when a
    (AcpSchema$Annotations. (jlist #(AcpSchema$Role/of ^String %) (:audience a))
                            (double* (:priority a)) ^String (:lastModified a) (jmap (:_meta a)))))

(defn annotations->map [^AcpSchema$Annotations a]
  (when a
    (with-meta* {:audience (vecs #(.value ^AcpSchema$Role %) (.audience a))
                 :priority (.priority a) :lastModified (.lastModified a)}
      (.meta a))))

(defn ->embedded-resource [{:keys [uri text blob mimeType _meta] :as r}]
  (cond
    (contains? r :blob) (AcpSchema$BlobResourceContents. ^String blob ^String uri ^String mimeType (jmap _meta))
    (contains? r :text) (AcpSchema$TextResourceContents. ^String text ^String uri ^String mimeType (jmap _meta))
    :else (refuse :embedded-resource-needs-text-or-blob r)))

(defn embedded-resource->map [r]
  (condp instance? r
    AcpSchema$TextResourceContents
    (let [^AcpSchema$TextResourceContents r r]
      (with-meta* {:uri (.uri r) :text (.text r) :mimeType (.mimeType r)} (.meta r)))
    AcpSchema$BlobResourceContents
    (let [^AcpSchema$BlobResourceContents r r]
      (with-meta* {:uri (.uri r) :blob (.blob r) :mimeType (.mimeType r)} (.meta r)))))

(defn ->content-block
  "ACP ContentBlock map -> AcpSchema$ContentBlock record. An unknown :type
  becomes the SDK's UnknownContentBlock (forward compatibility)."
  [{:keys [type annotations _meta] :as b}]
  (let [ann (->annotations annotations) meta (jmap _meta)]
    (case type
      "text" (AcpSchema$TextContent. "text" ^String (:text b) ann meta)
      "image" (AcpSchema$ImageContent. "image" ^String (:data b) ^String (:mimeType b) ^String (:uri b) ann meta)
      "audio" (AcpSchema$AudioContent. "audio" ^String (:data b) ^String (:mimeType b) ann meta)
      "resource_link" (AcpSchema$ResourceLink. "resource_link" ^String (:name b) ^String (:uri b)
                                               ^String (:title b) ^String (:description b)
                                               ^String (:mimeType b) (long* (:size b)) ann meta)
      "resource" (AcpSchema$Resource. "resource" (->embedded-resource (:resource b)) ann meta)
      (if (string? type)
        (AcpSchema$UnknownContentBlock. type (unknown-fields b :type))
        (refuse :content-block-without-type b)))))

(defn content-block->map [b]
  (condp instance? b
    AcpSchema$TextContent
    (let [^AcpSchema$TextContent b b]
      (with-meta* {:type "text" :text (.text b) :annotations (annotations->map (.annotations b))} (.meta b)))
    AcpSchema$ImageContent
    (let [^AcpSchema$ImageContent b b]
      (with-meta* {:type "image" :data (.data b) :mimeType (.mimeType b) :uri (.uri b)
                   :annotations (annotations->map (.annotations b))} (.meta b)))
    AcpSchema$AudioContent
    (let [^AcpSchema$AudioContent b b]
      (with-meta* {:type "audio" :data (.data b) :mimeType (.mimeType b)
                   :annotations (annotations->map (.annotations b))} (.meta b)))
    AcpSchema$ResourceLink
    (let [^AcpSchema$ResourceLink b b]
      (with-meta* {:type "resource_link" :name (.name b) :uri (.uri b) :title (.title b)
                   :description (.description b) :mimeType (.mimeType b) :size (.size b)
                   :annotations (annotations->map (.annotations b))} (.meta b)))
    AcpSchema$Resource
    (let [^AcpSchema$Resource b b]
      (with-meta* {:type "resource" :resource (embedded-resource->map (.resource b))
                   :annotations (annotations->map (.annotations b))} (.meta b)))
    AcpSchema$UnknownContentBlock
    (let [^AcpSchema$UnknownContentBlock b b] (unknown->map :type (.type b) (.fields b)))))

(defn- blocks-> ^List [bs] (jlist ->content-block bs))

;; ---------------------------------------------------------------------------
;; Tool calls

(defn ->tool-call-content [{:keys [type _meta] :as c}]
  (case type
    "content" (AcpSchema$ToolCallContentBlock. "content" (->content-block (:content c)) (jmap _meta))
    "diff" (AcpSchema$ToolCallDiff. "diff" ^String (:path c) ^String (:oldText c) ^String (:newText c) (jmap _meta))
    "terminal" (AcpSchema$ToolCallTerminal. "terminal" ^String (:terminalId c) (jmap _meta))
    (if (string? type)
      (AcpSchema$UnknownToolCallContent. type (unknown-fields c :type))
      (refuse :tool-call-content-without-type c))))

(defn tool-call-content->map [c]
  (condp instance? c
    AcpSchema$ToolCallContentBlock
    (let [^AcpSchema$ToolCallContentBlock c c]
      (with-meta* {:type "content" :content (content-block->map (.content c))} (.meta c)))
    AcpSchema$ToolCallDiff
    (let [^AcpSchema$ToolCallDiff c c]
      (with-meta* {:type "diff" :path (.path c) :oldText (.oldText c) :newText (.newText c)} (.meta c)))
    AcpSchema$ToolCallTerminal
    (let [^AcpSchema$ToolCallTerminal c c]
      (with-meta* {:type "terminal" :terminalId (.terminalId c)} (.meta c)))
    AcpSchema$UnknownToolCallContent
    (let [^AcpSchema$UnknownToolCallContent c c] (unknown->map :type (.type c) (.fields c)))))

(defn- ->location ^AcpSchema$ToolCallLocation [{:keys [path line _meta]}]
  (AcpSchema$ToolCallLocation. ^String path (int* line) (jmap _meta)))

(defn- location->map [^AcpSchema$ToolCallLocation l]
  (with-meta* {:path (.path l) :line (some-> (.line l) long)} (.meta l)))

(defn- ->tool-kind ^AcpSchema$ToolKind [s] (when s (AcpSchema$ToolKind/of ^String s)))
(defn- ->tool-status ^AcpSchema$ToolCallStatus [s] (when s (AcpSchema$ToolCallStatus/of ^String s)))

(defn- tool-call-args
  "The ten members ToolCall and ToolCallUpdateNotification share, in
  constructor order after sessionUpdate."
  [{:keys [toolCallId title name kind status content locations rawInput rawOutput _meta]}]
  [toolCallId title name (->tool-kind kind) (->tool-status status)
   (jlist ->tool-call-content content) (jlist ->location locations)
   (some-> rawInput ->json) (some-> rawOutput ->json) (jmap _meta)])

(defn- tool-call-map [kind id title name ^AcpSchema$ToolKind k ^AcpSchema$ToolCallStatus s
                      content locations raw-in raw-out meta]
  (with-meta* {:sessionUpdate kind :toolCallId id :title title :name name
               :kind (some-> k .value) :status (some-> s .value)
               :content (vecs tool-call-content->map content)
               :locations (vecs location->map locations)
               :rawInput (some-> raw-in json->clj) :rawOutput (some-> raw-out json->clj)}
    meta))

;; ---------------------------------------------------------------------------
;; Plans, commands, modes, config options

(defn- ->plan-entry ^AcpSchema$PlanEntry [{:keys [content priority status _meta]}]
  (AcpSchema$PlanEntry. ^String content (AcpSchema$PlanEntryPriority/of ^String priority)
                        (AcpSchema$PlanEntryStatus/of ^String status) (jmap _meta)))

(defn- plan-entry->map [^AcpSchema$PlanEntry e]
  (with-meta* {:content (.content e) :priority (some-> (.priority e) .value)
               :status (some-> (.status e) .value)} (.meta e)))

(defn- ->command ^AcpSchema$AvailableCommand [{:keys [name description input _meta]}]
  (AcpSchema$AvailableCommand. ^String name ^String description
                               (when input (AcpSchema$AvailableCommandInput. ^String (:hint input) (jmap (:_meta input))))
                               (jmap _meta)))

(defn- command->map [^AcpSchema$AvailableCommand c]
  (with-meta* {:name (.name c) :description (.description c)
               :input (when-let [i (.input c)] (with-meta* {:hint (.hint i)} (.meta i)))}
    (.meta c)))

(defn- ->select-option ^AcpSchema$SessionConfigSelectOption [{:keys [value name description _meta]}]
  (AcpSchema$SessionConfigSelectOption. ^String value ^String name ^String description (jmap _meta)))

(defn- select-option->map [^AcpSchema$SessionConfigSelectOption o]
  (with-meta* {:value (.value o) :name (.name o) :description (.description o)} (.meta o)))

(defn- ->select-options ^AcpSchema$SessionConfigSelectOptions [opts]
  (if (some #(contains? % :group) opts)
    (AcpSchema$SessionConfigSelectOptions/grouped
     (jlist (fn [{:keys [group name options _meta]}]
              (AcpSchema$SessionConfigSelectGroup. ^String group ^String name
                                                   (jlist ->select-option options) (jmap _meta)))
            opts))
    (AcpSchema$SessionConfigSelectOptions/ungrouped (jlist ->select-option opts))))

(defn- select-options->map [o]
  (condp instance? o
    AcpSchema$UngroupedSelectOptions (mapv select-option->map (.options ^AcpSchema$UngroupedSelectOptions o))
    AcpSchema$GroupedSelectOptions
    (mapv (fn [^AcpSchema$SessionConfigSelectGroup g]
            (with-meta* {:group (.group g) :name (.name g) :options (mapv select-option->map (.options g))} (.meta g)))
          (.groups ^AcpSchema$GroupedSelectOptions o))))

(defn ->config-option [{:keys [type id name description category currentValue options _meta] :as o}]
  (case type
    "select" (AcpSchema$SessionConfigSelect. "select" ^String id ^String name ^String description ^String category
                                             ^String currentValue (->select-options options) (jmap _meta))
    "boolean" (AcpSchema$SessionConfigBoolean. "boolean" ^String id ^String name ^String description
                                               ^String category (some-> currentValue boolean) (jmap _meta))
    (refuse :unknown-config-option-type o)))

(defn config-option->map [o]
  (condp instance? o
    AcpSchema$SessionConfigSelect
    (let [^AcpSchema$SessionConfigSelect o o]
      (with-meta* {:type "select" :id (.id o) :name (.name o) :description (.description o)
                   :category (.category o) :currentValue (.currentValue o)
                   :options (select-options->map (.options o))} (.meta o)))
    AcpSchema$SessionConfigBoolean
    (let [^AcpSchema$SessionConfigBoolean o o]
      (with-meta* {:type "boolean" :id (.id o) :name (.name o) :description (.description o)
                   :category (.category o) :currentValue (.currentValue o)} (.meta o)))))

(defn ->mode-state ^AcpSchema$SessionModeState [{:keys [currentModeId availableModes _meta] :as s}]
  (when s
    (AcpSchema$SessionModeState.
     ^String currentModeId
     (jlist (fn [{:keys [id name description _meta]}] (AcpSchema$SessionMode. ^String id ^String name ^String description (jmap _meta)))
            availableModes)
     (jmap _meta))))

(defn mode-state->map [^AcpSchema$SessionModeState s]
  (when s
    (with-meta* {:currentModeId (.currentModeId s)
                 :availableModes (vecs (fn [^AcpSchema$SessionMode m]
                                         (with-meta* {:id (.id m) :name (.name m) :description (.description m)} (.meta m)))
                                       (.availableModes s))}
      (.meta s))))

;; SessionUpdate (every subtype) and SessionNotification

(defn ->session-update
  "SessionUpdate map (dispatch on :sessionUpdate) -> AcpSchema$SessionUpdate.
  An unknown kind becomes UnknownSessionUpdate."
  [{kind :sessionUpdate :keys [content messageId _meta] :as u}]
  (let [meta (jmap _meta)]
    (case kind
      "user_message_chunk" (AcpSchema$UserMessageChunk. kind (->content-block content) ^String messageId meta)
      "agent_message_chunk" (AcpSchema$AgentMessageChunk. kind (->content-block content) ^String messageId meta)
      "agent_thought_chunk" (AcpSchema$AgentThoughtChunk. kind (->content-block content) ^String messageId meta)
      "tool_call" (let [[a b c d e f g h i j] (tool-call-args u)]
                    (AcpSchema$ToolCall. kind a b c d e f g h i j))
      "tool_call_update" (let [[a b c d e f g h i j] (tool-call-args u)]
                           (AcpSchema$ToolCallUpdateNotification. kind a b c d e f g h i j))
      "plan" (AcpSchema$Plan. kind (jlist ->plan-entry (:entries u)) meta)
      "available_commands_update" (AcpSchema$AvailableCommandsUpdate. kind (jlist ->command (:availableCommands u)) meta)
      "current_mode_update" (AcpSchema$CurrentModeUpdate. kind ^String (:currentModeId u) meta)
      "config_option_update" (AcpSchema$ConfigOptionUpdate. kind (jlist ->config-option (:configOptions u)) meta)
      "session_info_update" (AcpSchema$SessionInfoUpdate. kind ^String (:title u) ^String (:updatedAt u) meta)
      "usage_update" (AcpSchema$UsageUpdate. kind (long* (:used u)) (long* (:size u))
                                             (when-let [c (:cost u)]
                                               (AcpSchema$Cost. (double* (:amount c)) ^String (:currency c) (jmap (:_meta c))))
                                             meta)
      (if (string? kind)
        (AcpSchema$UnknownSessionUpdate. kind (unknown-fields u :sessionUpdate))
        (refuse :session-update-without-kind u)))))

(defn- chunk->map [kind content message-id meta]
  (with-meta* {:sessionUpdate kind :content (content-block->map content) :messageId message-id} meta))

(defn session-update->map [u]
  (condp instance? u
    AcpSchema$UserMessageChunk (let [^AcpSchema$UserMessageChunk u u] (chunk->map "user_message_chunk" (.content u) (.messageId u) (.meta u)))
    AcpSchema$AgentMessageChunk (let [^AcpSchema$AgentMessageChunk u u] (chunk->map "agent_message_chunk" (.content u) (.messageId u) (.meta u)))
    AcpSchema$AgentThoughtChunk (let [^AcpSchema$AgentThoughtChunk u u] (chunk->map "agent_thought_chunk" (.content u) (.messageId u) (.meta u)))
    AcpSchema$ToolCall
    (let [^AcpSchema$ToolCall u u]
      (tool-call-map "tool_call" (.toolCallId u) (.title u) (.name u) (.kind u) (.status u)
                     (.content u) (.locations u) (.rawInput u) (.rawOutput u) (.meta u)))
    AcpSchema$ToolCallUpdateNotification
    (let [^AcpSchema$ToolCallUpdateNotification u u]
      (tool-call-map "tool_call_update" (.toolCallId u) (.title u) (.name u) (.kind u) (.status u)
                     (.content u) (.locations u) (.rawInput u) (.rawOutput u) (.meta u)))
    AcpSchema$Plan (let [^AcpSchema$Plan u u]
                     (with-meta* {:sessionUpdate "plan" :entries (vecs plan-entry->map (.entries u))} (.meta u)))
    AcpSchema$AvailableCommandsUpdate
    (let [^AcpSchema$AvailableCommandsUpdate u u]
      (with-meta* {:sessionUpdate "available_commands_update"
                   :availableCommands (vecs command->map (.availableCommands u))} (.meta u)))
    AcpSchema$CurrentModeUpdate
    (let [^AcpSchema$CurrentModeUpdate u u]
      (with-meta* {:sessionUpdate "current_mode_update" :currentModeId (.currentModeId u)} (.meta u)))
    AcpSchema$ConfigOptionUpdate
    (let [^AcpSchema$ConfigOptionUpdate u u]
      (with-meta* {:sessionUpdate "config_option_update" :configOptions (vecs config-option->map (.configOptions u))} (.meta u)))
    AcpSchema$SessionInfoUpdate
    (let [^AcpSchema$SessionInfoUpdate u u]
      (with-meta* {:sessionUpdate "session_info_update" :title (.title u) :updatedAt (.updatedAt u)} (.meta u)))
    AcpSchema$UsageUpdate
    (let [^AcpSchema$UsageUpdate u u]
      (with-meta* {:sessionUpdate "usage_update" :used (.used u) :size (.size u)
                   :cost (when-let [c (.cost u)] (with-meta* {:amount (.amount c) :currency (.currency c)} (.meta c)))}
        (.meta u)))
    AcpSchema$UnknownSessionUpdate
    (let [^AcpSchema$UnknownSessionUpdate u u] (unknown->map :sessionUpdate (.sessionUpdate u) (.fields u)))))

(defn ->session-notification ^AcpSchema$SessionNotification [{:keys [sessionId update _meta]}]
  (AcpSchema$SessionNotification. ^String sessionId (->session-update update) (jmap _meta)))

(defn session-notification->map [^AcpSchema$SessionNotification n]
  (with-meta* {:sessionId (.sessionId n) :update (session-update->map (.update n))} (.meta n)))

;; ---------------------------------------------------------------------------
;; initialize

(defn ->implementation
  "Implementation map ({:name :version :title?}) -> the SDK record. Public for
  the client adapter, which spells one as clientInfo."
  ^AcpSchema$Implementation [i]
  (when i (AcpSchema$Implementation. ^String (:name i) ^String (:version i) ^String (:title i) (jmap (:_meta i)))))

(defn- implementation->map [^AcpSchema$Implementation i]
  (when i (with-meta* {:name (.name i) :version (.version i) :title (.title i)} (.meta i))))

(defn- ->elicitation-capabilities ^AcpSchema$ElicitationCapabilities [{:keys [form url _meta] :as e}]
  (when e
    (AcpSchema$ElicitationCapabilities.
     (when form (AcpSchema$ElicitationFormCapabilities. (jmap (:_meta form))))
     (when url (AcpSchema$ElicitationUrlCapabilities. (jmap (:_meta url))))
     (jmap _meta))))

(defn- elicitation-capabilities->map [^AcpSchema$ElicitationCapabilities e]
  (when e
    (with-meta* {:form (when-let [f (.form e)] (with-meta* {} (.meta f)))
                 :url (when-let [u (.url e)] (with-meta* {} (.meta u)))}
      (.meta e))))

(defn ->client-capabilities
  "ClientCapabilities map -> record. acp-core 0.84.0 models fs, terminal,
  session (configOptions only), auth and elicitation; this codec encodes fs,
  terminal, auth and elicitation. session, subagents and plan are not
  encoded; the last two have no record member."
  ^AcpSchema$ClientCapabilities [{:keys [fs terminal auth elicitation _meta] :as c}]
  (when c
    (AcpSchema$ClientCapabilities.
     (when fs (AcpSchema$FileSystemCapability. (some-> (:readTextFile fs) boolean) (some-> (:writeTextFile fs) boolean) (jmap (:_meta fs))))
     (some-> terminal boolean)
     nil
     (when auth (AcpSchema$AuthCapabilities. (some-> (:terminal auth) boolean) (jmap (:_meta auth))))
     (->elicitation-capabilities elicitation)
     (jmap _meta))))

(defn- client-capabilities->map [^AcpSchema$ClientCapabilities c]
  (when c
    (with-meta* {:fs (when-let [f (.fs c)] (with-meta* {:readTextFile (.readTextFile f) :writeTextFile (.writeTextFile f)} (.meta f)))
                 :terminal (.terminal c)
                 :auth (when-let [a (.auth c)] (with-meta* {:terminal (.terminal a)} (.meta a)))
                 :elicitation (elicitation-capabilities->map (.elicitation c))}
      (.meta c))))

(defn ->initialize-request ^AcpSchema$InitializeRequest [{:keys [protocolVersion clientCapabilities clientInfo _meta]}]
  (AcpSchema$InitializeRequest. (int* protocolVersion) (->client-capabilities clientCapabilities)
                                (->implementation clientInfo) (jmap _meta)))

(defn initialize-request->map [^AcpSchema$InitializeRequest r]
  (with-meta* {:protocolVersion (some-> (.protocolVersion r) long)
               :clientCapabilities (client-capabilities->map (.clientCapabilities r))
               :clientInfo (implementation->map (.clientInfo r))}
    (.meta r)))

(def ^:private session-capability-keys [:list :close :resume :delete :additionalDirectories :fork])

(defn- ->session-capabilities ^AcpSchema$SessionCapabilities [s]
  (when s
    (let [flag #(when (contains? s %) (HashMap.))]
      ;; record order: list close resume delete additionalDirectories fork meta
      (AcpSchema$SessionCapabilities. (flag :list) (flag :close) (flag :resume) (flag :delete)
                                      (when (some? (:additionalDirectories s)) (HashMap.)) (flag :fork) (jmap (:_meta s))))))

(defn- session-capabilities->map [^AcpSchema$SessionCapabilities s]
  (when s
    (with-meta* (zipmap session-capability-keys
                        (map #(when (some? %) {}) [(.list s) (.close s) (.resume s) (.delete s)
                                                  (.additionalDirectories s) (.fork s)]))
      (.meta s))))

(defn- ->auth-capabilities
  "nil when the only claim is status, which the SDK record cannot carry."
  ^AcpSchema$AgentAuthCapabilities [{:keys [logout _meta]}]
  (when (or logout _meta)
    (AcpSchema$AgentAuthCapabilities. (when logout (AcpSchema$LogoutCapabilities. (jmap (:_meta logout))))
                                      (jmap _meta))))

(defn- auth-capabilities->map [^AcpSchema$AgentAuthCapabilities a]
  (when a
    (with-meta* {:logout (when-let [l (.logout a)] (with-meta* {} (.meta l)))} (.meta a))))

(defn ->agent-capabilities
  "AgentCapabilities map -> record, through AgentCapabilities/builder."
  ^AcpSchema$AgentCapabilities [{:keys [loadSession promptCapabilities mcpCapabilities sessionCapabilities auth _meta]}]
  (cond-> (AcpSchema$AgentCapabilities/builder)
    (some? loadSession) (.loadSession (boolean loadSession))
    promptCapabilities (.promptCapabilities
                        (AcpSchema$PromptCapabilities. (some-> (:audio promptCapabilities) boolean)
                                                       (some-> (:embeddedContext promptCapabilities) boolean)
                                                       (some-> (:image promptCapabilities) boolean)
                                                       (jmap (:_meta promptCapabilities))))
    mcpCapabilities (.mcpCapabilities
                     (AcpSchema$McpCapabilities. (some-> (:http mcpCapabilities) boolean)
                                                 (some-> (:sse mcpCapabilities) boolean)
                                                 (jmap (:_meta mcpCapabilities))))
    sessionCapabilities (.sessionCapabilities (->session-capabilities sessionCapabilities))
    auth (.auth (->auth-capabilities auth))
    _meta (.meta (jmap _meta))
    true (.build)))

(defn agent-capabilities->map [^AcpSchema$AgentCapabilities c]
  (when c
    (with-meta* {:loadSession (.loadSession c)
                 :promptCapabilities (when-let [p (.promptCapabilities c)]
                                       (with-meta* {:image (.image p) :audio (.audio p) :embeddedContext (.embeddedContext p)} (.meta p)))
                 :mcpCapabilities (when-let [m (.mcpCapabilities c)] (with-meta* {:http (.http m) :sse (.sse m)} (.meta m)))
                 :sessionCapabilities (session-capabilities->map (.sessionCapabilities c))
                 :auth (auth-capabilities->map (.auth c))}
      (.meta c))))

(defn- ->auth-method [{:keys [type id name description args env _meta] :as a}]
  (case type
    "terminal" (AcpSchema$AuthMethodTerminal. ^String id ^String name ^String description (strs args)
                                              (when env (->json env)) (jmap _meta))
    nil (AcpSchema$AuthMethodAgent. ^String id ^String name ^String description (jmap _meta))
    (refuse :unknown-auth-method-type a)))

(defn- auth-method->map [a]
  (condp instance? a
    AcpSchema$AuthMethodAgent (let [^AcpSchema$AuthMethodAgent a a]
                                (with-meta* {:id (.id a) :name (.name a) :description (.description a)} (.meta a)))
    AcpSchema$AuthMethodTerminal (let [^AcpSchema$AuthMethodTerminal a a]
                                   (with-meta* {:type "terminal" :id (.id a) :name (.name a) :description (.description a)
                                                :args (some-> (.args a) vec) :env (some-> (.env a) json->clj)}
                                     (.meta a)))))

(defn ->initialize-response ^AcpSchema$InitializeResponse
  [{:keys [protocolVersion agentCapabilities authMethods agentInfo _meta]}]
  (AcpSchema$InitializeResponse. (int* protocolVersion)
                                 (some-> agentCapabilities ->agent-capabilities)
                                 (jlist ->auth-method authMethods)
                                 (->implementation agentInfo) (jmap _meta)))

(defn initialize-response->map [^AcpSchema$InitializeResponse r]
  (with-meta* {:protocolVersion (some-> (.protocolVersion r) long)
               :agentCapabilities (agent-capabilities->map (.agentCapabilities r))
               :authMethods (vecs auth-method->map (.authMethods r))
               :agentInfo (implementation->map (.agentInfo r))}
    (.meta r)))

;; session/new

(defn- ->headers ^List [hs] (jlist (fn [{:keys [name value _meta]}] (AcpSchema$HttpHeader. ^String name ^String value (jmap _meta))) hs))

(defn- name-value->map [n v meta] (with-meta* {:name n :value v} meta))

(defn ->mcp-server [{:keys [type name command args env url headers _meta] :as s}]
  (case type
    nil (AcpSchema$McpServerStdio. ^String name ^String command (strs args)
                                   (jlist (fn [{:keys [name value _meta]}] (AcpSchema$EnvVariable. ^String name ^String value (jmap _meta))) env)
                                   (jmap _meta))
    "http" (AcpSchema$McpServerHttp. ^String name ^String url (->headers headers) (jmap _meta))
    "sse" (AcpSchema$McpServerSse. ^String name ^String url (->headers headers) (jmap _meta))
    (refuse :unknown-mcp-server-type s)))

(defn mcp-server->map [s]
  (let [headers (fn [hs] (vecs (fn [^AcpSchema$HttpHeader h] (name-value->map (.name h) (.value h) (.meta h))) hs))]
    (condp instance? s
      AcpSchema$McpServerStdio
      (let [^AcpSchema$McpServerStdio s s]
        (with-meta* {:name (.name s) :command (.command s) :args (some-> (.args s) vec)
                     :env (vecs (fn [^AcpSchema$EnvVariable e] (name-value->map (.name e) (.value e) (.meta e))) (.env s))}
          (.meta s)))
      AcpSchema$McpServerHttp
      (let [^AcpSchema$McpServerHttp s s]
        (with-meta* {:type "http" :name (.name s) :url (.url s) :headers (headers (.headers s))} (.meta s)))
      AcpSchema$McpServerSse
      (let [^AcpSchema$McpServerSse s s]
        (with-meta* {:type "sse" :name (.name s) :url (.url s) :headers (headers (.headers s))} (.meta s))))))

(defn ->new-session-request ^AcpSchema$NewSessionRequest [{:keys [cwd mcpServers additionalDirectories _meta]}]
  (AcpSchema$NewSessionRequest. ^String cwd (jlist ->mcp-server mcpServers) (strs additionalDirectories) (jmap _meta)))

(defn new-session-request->map [^AcpSchema$NewSessionRequest r]
  (with-meta* {:cwd (.cwd r) :mcpServers (vecs mcp-server->map (.mcpServers r))
               :additionalDirectories (some-> (.additionalDirectories r) vec)}
    (.meta r)))

(defn ->new-session-response ^AcpSchema$NewSessionResponse [{:keys [sessionId modes configOptions _meta]}]
  (AcpSchema$NewSessionResponse. ^String sessionId (->mode-state modes) (jlist ->config-option configOptions) (jmap _meta)))

(defn new-session-response->map [^AcpSchema$NewSessionResponse r]
  (with-meta* {:sessionId (.sessionId r) :modes (mode-state->map (.modes r))
               :configOptions (vecs config-option->map (.configOptions r))}
    (.meta r)))

;; ---------------------------------------------------------------------------
;; session/prompt, session/cancel

(defn ->prompt-request ^AcpSchema$PromptRequest [{:keys [sessionId prompt _meta]}]
  (AcpSchema$PromptRequest. ^String sessionId (blocks-> (or prompt [])) (jmap _meta)))

(defn prompt-request->map [^AcpSchema$PromptRequest r]
  (with-meta* {:sessionId (.sessionId r) :prompt (or (vecs content-block->map (.prompt r)) [])} (.meta r)))

(defn ->stop-reason ^AcpSchema$StopReason [s]
  (if (string? s) (AcpSchema$StopReason/of s) (refuse :stop-reason-not-a-string s)))

(defn stop-reason->str [^AcpSchema$StopReason s] (.value s))

(defn ->prompt-response ^AcpSchema$PromptResponse [{:keys [stopReason _meta]}]
  (AcpSchema$PromptResponse. (->stop-reason stopReason) (jmap _meta)))

(defn prompt-response->map [^AcpSchema$PromptResponse r]
  (with-meta* {:stopReason (some-> (.stopReason r) stop-reason->str)} (.meta r)))

(defn ->cancel-notification ^AcpSchema$CancelNotification [{:keys [sessionId _meta]}]
  (AcpSchema$CancelNotification. ^String sessionId (jmap _meta)))

(defn cancel-notification->map [^AcpSchema$CancelNotification n]
  (with-meta* {:sessionId (.sessionId n)} (.meta n)))

;; ---------------------------------------------------------------------------
;; Errors: AcpErrorCodes <-> propolis.core.errors

(def error-codes
  "propolis error kind -> the SDK's AcpErrorCodes constant. Golden-tested
  against propolis.core.errors so the two tables cannot drift."
  {:jsonrpc/parse-error      AcpErrorCodes/PARSE_ERROR
   :jsonrpc/invalid-request  AcpErrorCodes/INVALID_REQUEST
   :jsonrpc/method-not-found AcpErrorCodes/METHOD_NOT_FOUND
   :jsonrpc/invalid-params   AcpErrorCodes/INVALID_PARAMS
   :jsonrpc/internal-error   AcpErrorCodes/INTERNAL_ERROR
   :acp/auth-required        AcpErrorCodes/AUTHENTICATION_REQUIRED
   :acp/resource-not-found   AcpErrorCodes/RESOURCE_NOT_FOUND
   :acp/request-cancelled    AcpErrorCodes/REQUEST_CANCELLED})

(defn ->protocol-exception
  "propolis.core.errors value -> AcpProtocolException (what an SDK handler
  signals with Mono/error). :data goes as JSON."
  ^AcpProtocolException [{:keys [code message data]}]
  (AcpProtocolException. (int code) ^String message (some-> data ->json)))

(defn protocol-exception->error
  "AcpProtocolException -> propolis.core.errors value (ACP code table)."
  [^AcpProtocolException e]
  (let [code (.getCode e)
        kind (or (errors/kind-of :acp code) :jsonrpc/internal-error)]
    (cond-> {:propolis/error kind :code code :message (.getErrorMessage e)}
      (some? (.getData e)) (assoc :data (json->clj (.getData e))))))

;; ---------------------------------------------------------------------------
;; Generic path for the methods with no hand codec, through the SDK mapper

(defn- keywordize [v]
  (cond (instance? Map v) (into {} (map (fn [[k x]] [(keyword (str k)) (keywordize x)])) v)
        (instance? List v) (mapv keywordize v)
        :else v))

(defn record->map
  "Any AcpSchema record -> wire map (keyword keys), via the SDK's own
  AcpJsonMapper convertValue."
  [^AcpJsonMapper mapper rec]
  (when rec (keywordize (.convertValue mapper rec Map))))

(defn map->record
  "Wire map -> an instance of the AcpSchema record class `cls`, via
  AcpJsonMapper convertValue."
  [^AcpJsonMapper mapper m ^Class cls]
  (.convertValue mapper (->json m) cls))

;; ---------------------------------------------------------------------------
;; Edge helper

(defn encode
  "Run an `->x` encoder; return the record, or a propolis.core.errors value
  (:jsonrpc/invalid-params) when the codec or the SDK refuses the map."
  [f m]
  (try (f m)
       (catch clojure.lang.ExceptionInfo e
         (or (:propolis/error (ex-data e))
             (errors/error :jsonrpc/invalid-params {:message (ex-message e)})))
       (catch IllegalArgumentException e
         (errors/error :jsonrpc/invalid-params {:message (ex-message e)}))
       (catch NullPointerException e
         (errors/error :jsonrpc/invalid-params {:message (str "acp codec: missing required member " (ex-message e))}))))
