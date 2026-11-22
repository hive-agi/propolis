(ns propolis.a2a.sdk.codec
  "Pure codecs between A2A 1.0 wire maps and a2a-java 1.5.1.Final spec records
  (org.a2aproject.sdk.spec). JVM only; lives under the :sdk alias.

  Maps have the shape the propolis.a2a.v1 ports use: the wire's camelCase
  keyword keys (Message, Part, Task, TaskStatus, Artifact, AgentCard, the
  stream events). Records are built ONLY through the SDK's own builders and
  canonical constructors, so the SDK's validation runs on every encode. No
  ProtoJSON is written here: the SDK's ProtoUtils / JSONRPCUtils / JsonUtil own
  the wire. No I/O.

  Direction names: `->x` builds an SDK record from a map, `x->map` reads one.

  Normalisations (what a round trip map -> record -> ProtoJSON -> record -> map
  does NOT preserve, because proto3 or the SDK cannot):
  - Absent and empty are one value: nil, \"\", [], {} and false optional fields
    are dropped on decode (proto3 has no presence for them).
  - google.protobuf.Struct / Value content (metadata, Part.data, extension
    params, signature header): numbers come back as doubles, map keys come
    back as strings. Encoding accepts keyword or string keys.
  - Map-of fields (securitySchemes, SecurityRequirement.schemes) decode with
    string keys.
  - TaskStatus.timestamp: the SDK stamps `now` when it is absent; decoded
    timestamps are canonical ISO-8601 UTC instants (Instant/toString). The
    epoch (1970-01-01T00:00:00Z) is the proto default and decodes as absent.
  - Text and data parts have no filename in the SDK: Part.filename is kept for
    raw and url parts only. Raw parts need mediaType and filename in the SDK;
    absent ones are sent as \"\" and decode as absent.
  - Task.contextId is required by the SDK (optional in the proto).
  - Message.role ROLE_UNSPECIFIED and empty parts are refused by the SDK.
  - AgentCard: 0.3 legacy fields (url, preferredTransport,
    additionalInterfaces) are not mapped. oauth2SecurityScheme is not mapped
    yet (refused with :propolis/unsupported).

  Errors: an encode of an invalid map throws (the SDK's IllegalArgumentException
  or an ex-info carrying an interop error value). `encode` wraps any `->x` and
  returns the propolis.core.errors value instead, for the edge."
  (:require [propolis.core.content :as content]
            [propolis.core.errors :as errors])
  (:import (java.time Instant OffsetDateTime ZoneOffset)
           (java.util ArrayList LinkedHashMap List Map)
           (org.a2aproject.sdk.spec AgentCapabilities AgentCard AgentCardSignature
                                    AgentExtension AgentInterface AgentProvider AgentSkill
                                    APIKeySecurityScheme APIKeySecurityScheme$Location
                                    Artifact DataPart FilePart FileWithBytes FileWithUri
                                    HTTPAuthSecurityScheme Message Message$Role
                                    MutualTLSSecurityScheme OpenIdConnectSecurityScheme
                                    SecurityRequirement Task TaskArtifactUpdateEvent
                                    TaskState TaskStatus TaskStatusUpdateEvent TextPart)))

(set! *warn-on-reflection* true)

;; ---------------------------------------------------------------------------
;; Leaves: Struct/Value content, strings, lists

(defn- k->s [k] (if (keyword? k) (subs (str k) 1) (str k)))

(defn ->json-value
  "Clojure JSON-ish value -> Java value the SDK's Struct conversion accepts:
  string-keyed maps, lists, numbers, strings, booleans, nil."
  [v]
  (cond
    (map? v) (let [m (LinkedHashMap.)]
               (doseq [[k x] v] (.put m (k->s k) (->json-value x)))
               m)
    (or (vector? v) (seq? v) (set? v)) (ArrayList. ^java.util.Collection (mapv ->json-value v))
    (keyword? v) (k->s v)
    :else v))

(defn json-value->clj
  "Java value from a record -> Clojure value: maps (string keys), vectors."
  [v]
  (cond
    (instance? Map v) (into {} (map (fn [[k x]] [(str k) (json-value->clj x)])) v)
    (instance? List v) (mapv json-value->clj v)
    :else v))

(defn- struct-> ^Map [m] (when (seq m) (->json-value m)))
(defn- ->struct [^Map m] (when (seq m) (json-value->clj m)))

(defn- jlist ^List [xs] (when (seq xs) (ArrayList. ^java.util.Collection (vec xs))))
(defn- strs [^List xs] (when (seq xs) (vec xs)))
(defn- blank->nil [s] (when-not (= "" s) s))

(defn- present
  "Drop absent / empty values: the decode side of the normalisation."
  [m]
  (into {} (remove (fn [[_ v]] (or (nil? v) (= "" v) (false? v) (and (coll? v) (empty? v))))) m))

(defn- refuse [kind data]
  (throw (ex-info (str "a2a codec: " (name kind))
                  {:propolis/error (errors/error :jsonrpc/invalid-params
                                                {:message (str "a2a codec: " (name kind) " " (pr-str data))})
                   :kind kind :data data})))

;; ---------------------------------------------------------------------------
;; Enums and timestamps

(defn ->task-state ^TaskState [s]
  (try (TaskState/valueOf ^String s) (catch Exception _ (refuse :unknown-task-state s))))
(defn task-state->str [^TaskState s] (.name s))

(defn ->role
  "ROLE_UNSPECIFIED is refused here: the SDK builder takes it, but its own
  ProtoJSON decoder rejects it (-32602), so it can never cross the wire."
  ^Message$Role [s]
  (when (= "ROLE_UNSPECIFIED" s) (refuse :unspecified-role s))
  (try (Message$Role/valueOf ^String s) (catch Exception _ (refuse :unknown-role s))))
(defn role->str [^Message$Role r] (.name r))

(defn ->timestamp ^OffsetDateTime [s]
  (when s (OffsetDateTime/ofInstant (Instant/parse s) ZoneOffset/UTC)))
(defn timestamp->str [^OffsetDateTime t]
  (when t (str (.toInstant t))))

;; ---------------------------------------------------------------------------
;; Part: exactly one of text | raw | url | data (propolis.core.content)

(defn ->part
  "A2A 1.0 Part map -> TextPart | FilePart | DataPart."
  [part]
  (let [members (filterv #(contains? part %) content/a2a-part-members)
        {:keys [metadata mediaType filename]} part]
    (when-not (= 1 (count members)) (refuse :part-not-exactly-one-member part))
    (case (first members)
      :text (TextPart. ^String (:text part) (struct-> metadata) ^String mediaType)
      :data (DataPart. (->json-value (:data part)) (struct-> metadata) ^String mediaType)
      :raw  (let [^String mime (or mediaType "") ^String fname (or filename "") ^String raw (:raw part)]
              (FilePart. (FileWithBytes. mime fname raw) (struct-> metadata)))
      :url  (FilePart. (FileWithUri. ^String mediaType ^String filename ^String (:url part))
                       (struct-> metadata)))))

(defn part->map [p]
  (condp instance? p
    TextPart (let [^TextPart p p]
               (merge {:text (.text p)}
                      (present {:metadata (->struct (.metadata p)) :mediaType (.mediaType p)})))
    DataPart (let [^DataPart p p]
               (merge {:data (json-value->clj (.data p))}
                      (present {:metadata (->struct (.metadata p)) :mediaType (.mediaType p)})))
    FilePart (let [^FilePart p p
                   f (.file p)
                   common (fn [mime name] (present {:metadata (->struct (.metadata p))
                                                    :mediaType (blank->nil mime)
                                                    :filename (blank->nil name)}))]
               (condp instance? f
                 FileWithBytes (let [^FileWithBytes f f] (merge {:raw (.bytes f)} (common (.mimeType f) (.name f))))
                 FileWithUri (let [^FileWithUri f f] (merge {:url (.uri f)} (common (.mimeType f) (.name f))))))))

(defn- parts-> ^List [parts] (ArrayList. ^java.util.Collection (mapv ->part parts)))
(defn- ->parts [^List ps] (mapv part->map ps))

;; ---------------------------------------------------------------------------
;; Message, Artifact, TaskStatus, Task

(defn ->message ^Message [{:keys [messageId contextId taskId role parts metadata extensions referenceTaskIds]}]
  (-> (Message/builder)
      (.messageId messageId)
      (.contextId contextId)
      (.taskId taskId)
      (.role (->role role))
      (.parts (parts-> parts))
      (.metadata (struct-> metadata))
      (.extensions (jlist extensions))
      (.referenceTaskIds (jlist referenceTaskIds))
      (.build)))

(defn message->map [^Message m]
  (merge {:messageId (.messageId m) :role (role->str (.role m)) :parts (->parts (.parts m))}
         (present {:contextId (.contextId m) :taskId (.taskId m)
                   :metadata (->struct (.metadata m))
                   :extensions (strs (.extensions m))
                   :referenceTaskIds (strs (.referenceTaskIds m))})))

(defn ->artifact ^Artifact [{:keys [artifactId name description parts metadata extensions]}]
  (-> (Artifact/builder)
      (.artifactId artifactId)
      (.name name)
      (.description description)
      (.parts (parts-> parts))
      (.metadata (struct-> metadata))
      (.extensions (jlist extensions))
      (.build)))

(defn artifact->map [^Artifact a]
  (merge {:artifactId (.artifactId a) :parts (->parts (.parts a))}
         (present {:name (.name a) :description (.description a)
                   :metadata (->struct (.metadata a)) :extensions (strs (.extensions a))})))

(defn ->task-status ^TaskStatus [{:keys [state message timestamp]}]
  (TaskStatus. (->task-state state) (some-> message ->message) (->timestamp timestamp)))

(defn task-status->map [^TaskStatus s]
  (merge {:state (task-state->str (.state s))}
         (present {:message (some-> (.message s) message->map)
                   :timestamp (timestamp->str (.timestamp s))})))

(defn ->task ^Task [{:keys [id contextId status artifacts history metadata]}]
  (-> (Task/builder)
      (.id id)
      (.contextId contextId)
      (.status (->task-status status))
      (.artifacts (ArrayList. ^java.util.Collection (mapv ->artifact artifacts)))
      (.history (ArrayList. ^java.util.Collection (mapv ->message history)))
      (.metadata (struct-> metadata))
      (.build)))

(defn task->map [^Task t]
  (merge {:id (.id t) :status (task-status->map (.status t))}
         (present {:contextId (.contextId t)
                   :artifacts (some->> (.artifacts t) (mapv artifact->map))
                   :history (some->> (.history t) (mapv message->map))
                   :metadata (->struct (.metadata t))})))

;; ---------------------------------------------------------------------------
;; Streaming events

(defn ->status-update ^TaskStatusUpdateEvent [{:keys [taskId contextId status metadata]}]
  (-> (TaskStatusUpdateEvent/builder)
      (.taskId taskId)
      (.contextId contextId)
      (.status (->task-status status))
      (.metadata (struct-> metadata))
      (.build)))

(defn status-update->map [^TaskStatusUpdateEvent e]
  (merge {:taskId (.taskId e) :contextId (.contextId e) :status (task-status->map (.status e))}
         (present {:metadata (->struct (.metadata e))})))

(defn ->artifact-update ^TaskArtifactUpdateEvent [{:keys [taskId contextId artifact append lastChunk metadata]}]
  (-> (TaskArtifactUpdateEvent/builder)
      (.taskId taskId)
      (.contextId contextId)
      (.artifact (->artifact artifact))
      (.append (some-> append boolean))
      (.lastChunk (some-> lastChunk boolean))
      (.metadata (struct-> metadata))
      (.build)))

(defn artifact-update->map [^TaskArtifactUpdateEvent e]
  (merge {:taskId (.taskId e) :contextId (.contextId e) :artifact (artifact->map (.artifact e))}
         (present {:append (.append e) :lastChunk (.lastChunk e)
                   :metadata (->struct (.metadata e))})))

(defn ->stream-event
  "StreamResponse map ({:task} | {:message} | {:statusUpdate} | {:artifactUpdate})
  -> the SDK StreamingEventKind record."
  [sr]
  (let [ks (filterv #(contains? sr %) [:task :message :statusUpdate :artifactUpdate])]
    (when-not (= 1 (count ks)) (refuse :stream-response-not-exactly-one-member sr))
    (case (first ks)
      :task (->task (:task sr))
      :message (->message (:message sr))
      :statusUpdate (->status-update (:statusUpdate sr))
      :artifactUpdate (->artifact-update (:artifactUpdate sr)))))

(defn stream-event->map
  "SDK StreamingEventKind / EventKind record -> StreamResponse (or
  SendMessageResponse) map."
  [e]
  (condp instance? e
    Task {:task (task->map e)}
    Message {:message (message->map e)}
    TaskStatusUpdateEvent {:statusUpdate (status-update->map e)}
    TaskArtifactUpdateEvent {:artifactUpdate (artifact-update->map e)}))

;; ---------------------------------------------------------------------------
;; AgentCard

(defn- ->security-requirement ^SecurityRequirement [{:keys [schemes]}]
  (SecurityRequirement. (let [m (LinkedHashMap.)]
                          (doseq [[k v] schemes] (.put m (k->s k) (ArrayList. ^java.util.Collection (vec (:list v)))))
                          m)))

(defn- security-requirement->map [^SecurityRequirement r]
  (present {:schemes (into {} (map (fn [[k v]] [(str k) (present {:list (strs v)})])) (.schemes r))}))

(defn- sec-reqs-> ^List [xs] (jlist (map ->security-requirement xs)))
(defn- ->sec-reqs [^List xs] (some->> xs seq (mapv security-requirement->map)))

(defn- ->security-scheme [s]
  (let [[k v] (first s)]
    (when-not (= 1 (count s)) (refuse :security-scheme-not-exactly-one-member s))
    (case k
      :httpAuthSecurityScheme (HTTPAuthSecurityScheme. (:bearerFormat v) (:scheme v) (:description v))
      :apiKeySecurityScheme (APIKeySecurityScheme. (APIKeySecurityScheme$Location/fromString (:location v))
                                                   (:name v) (:description v))
      :openIdConnectSecurityScheme (OpenIdConnectSecurityScheme. (:openIdConnectUrl v) (:description v))
      :mtlsSecurityScheme (MutualTLSSecurityScheme. (:description v))
      (throw (ex-info "a2a codec: unsupported security scheme" {:propolis/unsupported k})))))

(defn- security-scheme->map [s]
  (condp instance? s
    HTTPAuthSecurityScheme (let [^HTTPAuthSecurityScheme s s]
                             {:httpAuthSecurityScheme (present {:scheme (.scheme s) :bearerFormat (.bearerFormat s) :description (.description s)})})
    APIKeySecurityScheme (let [^APIKeySecurityScheme s s]
                           {:apiKeySecurityScheme (present {:location (.asString (.location s)) :name (.name s) :description (.description s)})})
    OpenIdConnectSecurityScheme (let [^OpenIdConnectSecurityScheme s s]
                                  {:openIdConnectSecurityScheme (present {:openIdConnectUrl (.openIdConnectUrl s) :description (.description s)})})
    MutualTLSSecurityScheme {:mtlsSecurityScheme (present {:description (.description ^MutualTLSSecurityScheme s)})}
    (throw (ex-info "a2a codec: unsupported security scheme" {:propolis/unsupported (class s)}))))

(defn- ->interface ^AgentInterface [{:keys [url protocolBinding tenant protocolVersion]}]
  (AgentInterface. ^String protocolBinding ^String url ^String tenant ^String protocolVersion))

(defn- interface->map [^AgentInterface i]
  (merge {:url (.url i) :protocolBinding (.protocolBinding i) :protocolVersion (.protocolVersion i)}
         (present {:tenant (.tenant i)})))

(defn- ->extension ^AgentExtension [{:keys [uri description required params]}]
  ;; ProtoUtils$ToProto NPEs on a null description, so absent goes as "".
  (AgentExtension. (or description "") (struct-> params) (boolean required) uri))

(defn- extension->map [^AgentExtension x]
  (present {:uri (.uri x) :description (.description x) :required (.required x)
            :params (->struct (.params x))}))

(defn- ->skill ^AgentSkill [{:keys [id name description tags examples inputModes outputModes securityRequirements]}]
  (-> (AgentSkill/builder)
      (.id id) (.name name) (.description description)
      (.tags (jlist tags))
      (.examples (jlist examples))
      (.inputModes (jlist inputModes))
      (.outputModes (jlist outputModes))
      (.securityRequirements (sec-reqs-> securityRequirements))
      (.build)))

(defn- skill->map [^AgentSkill s]
  (merge {:id (.id s) :name (.name s) :description (.description s) :tags (vec (.tags s))}
         (present {:examples (strs (.examples s)) :inputModes (strs (.inputModes s))
                   :outputModes (strs (.outputModes s))
                   :securityRequirements (->sec-reqs (.securityRequirements s))})))

(defn- ->signature ^AgentCardSignature [{:keys [header signature] :as sig}]
  (AgentCardSignature. (struct-> header) (get sig :protected) signature))

(defn- signature->map [^AgentCardSignature s]
  (merge {:protected (.protectedHeader s) :signature (.signature s)}
         (present {:header (->struct (.header s))})))

(defn ->agent-card ^AgentCard
  [{:keys [name description supportedInterfaces provider version documentationUrl capabilities
           securitySchemes securityRequirements defaultInputModes defaultOutputModes skills
           signatures iconUrl]}]
  (-> (AgentCard/builder)
      (.name name)
      (.description description)
      (.supportedInterfaces (jlist (map ->interface supportedInterfaces)))
      (.provider (when provider (AgentProvider. (:organization provider) (:url provider))))
      (.version version)
      (.documentationUrl documentationUrl)
      (.capabilities (AgentCapabilities. (boolean (:streaming capabilities))
                                         (boolean (:pushNotifications capabilities))
                                         (boolean (:extendedAgentCard capabilities))
                                         (jlist (map ->extension (:extensions capabilities)))))
      (.securitySchemes (when (seq securitySchemes)
                          (let [m (LinkedHashMap.)]
                            (doseq [[k v] securitySchemes] (.put m (k->s k) (->security-scheme v)))
                            m)))
      (.securityRequirements (sec-reqs-> securityRequirements))
      (.defaultInputModes (jlist defaultInputModes))
      (.defaultOutputModes (jlist defaultOutputModes))
      (.skills (jlist (map ->skill skills)))
      (.signatures (jlist (map ->signature signatures)))
      (.iconUrl iconUrl)
      (.build)))

(defn agent-card->map [^AgentCard c]
  (let [caps (.capabilities c)]
    (merge {:name (.name c) :description (.description c) :version (.version c)
            :supportedInterfaces (mapv interface->map (.supportedInterfaces c))
            :capabilities (present {:streaming (.streaming caps)
                                    :pushNotifications (.pushNotifications caps)
                                    :extendedAgentCard (.extendedAgentCard caps)
                                    :extensions (some->> (.extensions caps) seq (mapv extension->map))})
            :defaultInputModes (vec (.defaultInputModes c))
            :defaultOutputModes (vec (.defaultOutputModes c))
            :skills (mapv skill->map (.skills c))}
           (present {:provider (when-let [p (.provider c)] {:organization (.organization p) :url (.url p)})
                     :documentationUrl (.documentationUrl c)
                     :securitySchemes (some->> (.securitySchemes c) seq
                                               (into {} (map (fn [[k v]] [(str k) (security-scheme->map v)]))))
                     :securityRequirements (->sec-reqs (.securityRequirements c))
                     :signatures (some->> (.signatures c) seq (mapv signature->map))
                     :iconUrl (.iconUrl c)}))))

;; ---------------------------------------------------------------------------
;; Edge helper

(defn encode
  "Run an `->x` encoder; return the record, or an propolis.core.errors value
  (:jsonrpc/invalid-params) when the map is refused by the codec or the SDK."
  [f m]
  (try (f m)
       (catch clojure.lang.ExceptionInfo e
         (or (:propolis/error (ex-data e))
             (errors/error :jsonrpc/invalid-params {:message (ex-message e)})))
       (catch IllegalArgumentException e
         (errors/error :jsonrpc/invalid-params {:message (ex-message e)}))
       (catch org.a2aproject.sdk.spec.A2AError e
         (errors/error :jsonrpc/invalid-params {:message (ex-message e)}))))
