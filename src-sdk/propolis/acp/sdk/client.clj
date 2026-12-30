(ns propolis.acp.sdk.client
  "Thin adapter: the propolis.acp.v1 CLIENT ports (and caller-supplied fns) ->
  an AcpAsyncClient of the official java-sdk (acp-core 0.84.0). The mirror of
  propolis.acp.sdk.agent: that one serves an editor, this one IS the editor
  that drives an agent child process. JVM only; lives under the :sdk alias.
  No hive deps.

  API:
    (stdio-transport opts)   -> StdioAcpClientTransport that spawns the child
    (build-client impl opts) -> Client (the SDK connects and spawns on build)
    (initialize! client)     -> InitializeResponse map
    (authenticate! client req)
    (new-session! client req) (load-session! client req) (resume-session! client req)
    (list-sessions! client req) (close-session! client sid) (delete-session! client sid)
    (set-mode! client req) (set-config-option! client req)
    (prompt! client req [signal]) -> PromptResponse map, _meta included
    (cancel! client sid)     -> session/cancel, a notification
    (close! client)          -> graceful close: session, then transport
    (cancellation-signal) (cancel-signal! signal) ; cancel a prompt turn
    (channel-sink ch)        -> an :on-update handler putting on a core.async channel

  Every operation BLOCKS and returns the wire map (propolis.acp.v1.schema's
  camelCase keyword keys) or a propolis.core.errors value. Nothing throws on
  the wire: an SDK AcpProtocolException keeps its ACP code (errors/kind-of
  :acp), a codec or SDK refusal of a request map is -32602, and any other
  failure is -32603.

  opts:
    :transport t                    ; required for build-client
    :client-info {:name :version :title?}  ; clientInfo in initialize
    :mapper AcpJsonMapper           ; default AcpJsonMapper/createDefault
    :request-timeout-ms             ; every request but session/prompt
    :prompt-timeout-ms              ; a prompt turn's own timeout
    :capabilities {...}             ; explicit ClientCapabilities (see below)
    :on-update (fn [notification])  ; session/update streaming, in order
    :channel ch                     ; or a core.async channel (channel-sink)
    :on-auth-status (fn [status])   ; auth/status_update, the whole new status
    :request-permission (fn [req])  ; session/request_permission: THE HIVE-GUARD HOOK POINT
    :read-text-file (fn [req]) :write-text-file (fn [req])
    :create-terminal :terminal-output :release-terminal :wait-for-exit :kill-terminal

  `impl` (may be nil) is a value satisfying the propolis.acp.v1 client ports
  (IAcpPermissionGate, IAcpFileSystem, IAcpTerminals, IAcpElicitor,
  IAcpAuthStatusListener); a caller fn wins over the port of the same name.

  acp-core 0.84.0 cannot send session/options, session/set_title or
  auth/status, has no member for systemPrompt or configOptions on a session
  setup request, and drops the agent capabilities that announce them, so
  there is no operation for them here.

  What the adapter owns (the SDK does not):
  - honest capabilities: every fs / terminal / elicitation flag is derived
    from the port the impl satisfies (propolis.capability/acp-client-capabilities)
    or from the handler fn supplied, and a handler is registered with the SDK
    only for a port or fn that exists (ACP-CLIENTCAP-001..003). terminal needs
    all five terminal handlers, the SDK's own rule;
  - one handler path: an agent -> client request is decoded to a propolis
    wire map, answered by the port or fn, and its response map or error value
    becomes the SDK record or AcpProtocolException;
  - session/update: every kind crosses propolis.acp.sdk.codec (an unknown
    kind arrives as the SDK's UnknownSessionUpdate) and reaches :on-update /
    :channel on the SDK's inbound thread, synchronously, so updates keep
    their order;
  - PromptResponse: decoded through propolis.acp.v1.schema/PromptResponse,
    _meta included (a string-keyed JSON payload a keywordizing reader would
    refuse). A response the schema refuses is an error value, never a map
    with members silently dropped.

  A caller-supplied :capabilities map is sent as given; the SDK refuses, at
  build, a capability advertised without its handler."
  (:require [clojure.string :as str]
            [malli.core :as m]
            [propolis.acp.sdk.codec :as c]
            [propolis.acp.v1.methods :as methods]
            [propolis.acp.v1.ports :as ports]
            [propolis.acp.v1.schema :as schema]
            [propolis.capability :as capability]
            [propolis.core.errors :as errors])
  (:import (com.agentclientprotocol.sdk.client AcpAsyncClient AcpClient AcpClient$AsyncSpec
                                              CancellationSignal)
           (com.agentclientprotocol.sdk.client.transport AgentParameters AgentParameters$Builder
                                                        StdioAcpClientTransport)
           (com.agentclientprotocol.sdk.error AcpCapabilityException AcpConnectionException
                                              AcpException AcpProtocolException AcpTimeoutException
                                              AcpVersionException)
           (com.agentclientprotocol.sdk.json AcpJsonMapper TypeRef)
           (com.agentclientprotocol.sdk.spec AcpClientSession$NotificationHandler
                                             AcpClientTransport AcpError AcpSchema$AuthenticateRequest
                                             AcpSchema$CancelNotification AcpSchema$CloseSessionRequest
                                             AcpSchema$CreateElicitationResponse
                                             AcpSchema$CreateTerminalResponse AcpSchema$DeleteSessionRequest
                                             AcpSchema$InitializeResponse AcpSchema$KillTerminalCommandResponse
                                             AcpSchema$ListSessionsRequest AcpSchema$LoadSessionRequest
                                             AcpSchema$NewSessionRequest AcpSchema$PromptRequest
                                             AcpSchema$PromptResponse AcpSchema$ReadTextFileResponse
                                             AcpSchema$ReleaseTerminalResponse
                                             AcpSchema$RequestPermissionResponse
                                             AcpSchema$ResumeSessionRequest
                                             AcpSchema$SessionNotification
                                             AcpSchema$SetSessionConfigOptionRequest
                                             AcpSchema$SetSessionModeRequest AcpSchema$TerminalOutputResponse
                                             AcpSchema$WaitForTerminalExitResponse
                                             AcpSchema$WriteTextFileResponse)
           (java.time Duration)
           (java.util ArrayList Collection List Map)
           (java.util.function Function)
           (reactor.core.publisher Mono)))

(set! *warn-on-reflection* true)

;; ---------------------------------------------------------------------------
;; Pure helpers

(def ^:private handler-flags
  "The opts keys whose presence is a capability: fs, then the five terminal
  handlers a client must all serve to advertise terminal."
  {:fs [:read-text-file :write-text-file]
   :terminal [:create-terminal :terminal-output :release-terminal :wait-for-exit :kill-terminal]})

(defn client-capabilities
  "The ClientCapabilities map `build-client` advertises: the port-derived part
  (propolis.capability/acp-client-capabilities of `impl`) plus one flag per
  handler fn the caller supplied. Honest by construction: a flag is never
  advertised without its port or its fn (ACP-CLIENTCAP-001..003). terminal
  needs all five terminal handlers, the SDK's own rule."
  [impl opts]
  (let [derived (if (some? impl) (capability/acp-client-capabilities impl) {})
        fs (cond-> (:fs derived)
             (:read-text-file opts) (assoc :readTextFile true)
             (:write-text-file opts) (assoc :writeTextFile true))
        terminal? (or (true? (:terminal derived))
                      (every? #(some? (get opts %)) (:terminal handler-flags)))]
    (cond-> derived
      (seq fs) (assoc :fs fs)
      terminal? (assoc :terminal true))))

(defn prompt-response
  "AcpSchema$PromptResponse -> the wire map {:stopReason .. :_meta?}, decoded
  through propolis.acp.v1.schema/PromptResponse with _meta included. A
  response the schema refuses is a propolis error value (-32603), never a map
  with members silently dropped."
  [rec]
  (let [m (c/prompt-response->map rec)]
    (if (m/validate schema/PromptResponse m)
      m
      (errors/error :jsonrpc/internal-error
                    {:message (str "session/prompt: the agent answered a response that is not an ACP v1 PromptResponse: "
                                   (pr-str (dissoc m :_meta)))
                     :data [{:members (vec (keys m))}]}))))

(defn- present
  "Drop absent (nil) members: the codec's normalisation (nil and absent are
  one value)."
  [m]
  (into {} (remove (comp nil? val)) m))

;; ---------------------------------------------------------------------------
;; Errors and blocking

(defn- acp-cause
  "The first ACP SDK exception in `t`'s cause chain, or nil."
  ^Throwable [t]
  (loop [t t, n 0]
    (cond
      (nil? t) nil
      (instance? AcpException t) t
      (> n 16) nil
      :else (recur (ex-cause t) (inc n)))))

(defn sdk-error
  "Throwable from a client call -> propolis error value. An SDK protocol error
  or JSON-RPC error response keeps its ACP code; a missing negotiated
  capability is method-not-found; a timeout, a version mismatch or a dead
  connection is a local failure (-32603)."
  [^Throwable t]
  (let [e (acp-cause t)]
    (cond
      (instance? AcpProtocolException e) (c/protocol-exception->error e)
      (instance? AcpError e)
      (let [^AcpError e e
            code (.getCode e)
            kind (or (errors/kind-of :acp code) :jsonrpc/internal-error)]
        (cond-> {:propolis/error kind :code code :message (ex-message e)}
          (some? (.getData e)) (assoc :data (c/json->clj (.getData e)))))
      (instance? AcpCapabilityException e) (errors/error :jsonrpc/method-not-found
                                                         {:message (str "ACP capability not negotiated: " (.getCapability ^AcpCapabilityException e))})
      (instance? AcpTimeoutException e) (errors/error :jsonrpc/internal-error
                                                      {:message "ACP request timed out"})
      (instance? AcpVersionException e) (errors/error :jsonrpc/internal-error
                                                      {:message (str "ACP protocol version mismatch: agent "
                                                                     (.getAgentVersion ^AcpVersionException e)
                                                                     ", client "
                                                                     (.getClientVersion ^AcpVersionException e))})
      (instance? AcpConnectionException e) (errors/error :jsonrpc/internal-error
                                                         {:message (str "ACP connection: " (ex-message e))})
      :else (errors/error :jsonrpc/internal-error
                          {:message (str (.getName (class (or e t))) ": " (or (ex-message (or e t)) "ACP client call failed"))}))))

(defn- block-on
  "Block on a Mono: its value (nil for Mono<Void>), or an error value when it
  fails."
  [^Mono m]
  (try (.block m)
       (catch Throwable t (sdk-error t))))

;; ---------------------------------------------------------------------------
;; Agent -> client handlers

(defn- handler
  "One agent -> client request port `f` (wire map -> wire response map, or an
  error value) as the SDK's Function<Request, Mono<Response>>: the request
  record is decoded to a wire map, a thrown exception becomes -32603, an error
  value becomes AcpProtocolException with its code, and the answer becomes the
  record of `cls`."
  [^AcpJsonMapper mapper f ^Class cls]
  (reify Function
    (apply [_ req]
      (let [m (c/record->map mapper req)
            r (try (f m)
                   (catch AcpProtocolException e (throw e))
                   (catch Throwable t
                     (errors/error :jsonrpc/internal-error
                                   {:message (str (.getName (class t)) ": " (ex-message t))})))]
        (if (errors/error? r)
          (Mono/error (c/->protocol-exception r))
          (let [rec (c/encode #(c/map->record mapper (present (or % {})) cls) (or r {}))]
            (if (errors/error? rec)
              (Mono/error (c/->protocol-exception rec))
              (Mono/just rec))))))))

(defn- update-handler
  "The SDK's sessionUpdateHandler: decode each SessionNotification through the
  propolis codec and hand it to `sink` right here, so updates keep their
  order. A sink that throws fails the notification, which the SDK logs; it
  never takes the connection down."
  [sink]
  (reify Function
    (apply [_ notif]
      (sink (c/session-notification->map notif))
      (Mono/empty))))

(defn- readable-accounts
  "The accounts of an auth status as upstream reads them: nil when the value is
  no array, an entry without a label skipped, a malformed member of an entry
  dropped."
  [accounts]
  (when (sequential? accounts)
    (let [readable? (fn [[k v]] (m/validate schema/AuthAccount (assoc {:label ""} k v)))]
      (into [] (comp (filter map?) (map #(into {} (filter readable?) %)) (filter :label)) accounts))))

(defn- auth-status-handler
  "The handler of auth/status_update, which the SDK has no record for: the raw
  params become a wire map (null members absent, accounts as
  readable-accounts gives them) and go to `sink` on the delivering thread, in
  order with the session updates."
  [mapper sink]
  (reify AcpClientSession$NotificationHandler
    (handle [_ params]
      (sink (present (update (or (c/record->map mapper params) {}) :accounts readable-accounts)))
      (Mono/empty))))

(defn channel-sink
  "An :on-update handler that puts every SessionNotification map (in order) on
  the core.async channel `ch`. core.async is resolved at run time, so propolis
  carries no core.async dependency: require clojure.core.async in your own
  program before building a client with a channel."
  [ch]
  (let [put! (requiring-resolve 'clojure.core.async/put!)]
    (when-not put!
      (throw (ex-info "clojure.core.async is not on the classpath" {})))
    (fn [notification] (put! ch notification))))

;; ---------------------------------------------------------------------------
;; stdio transport

(defn agent-parameters
  "Spawn spec -> AgentParameters: {:command (required) :args :env
  :inherit-environment? (default true)}."
  ^AgentParameters [{:keys [command args env inherit-environment?] :as opts}]
  (when-not (and (string? command) (not (str/blank? command)))
    (throw (ex-info "stdio-transport needs a :command" {:opts (dissoc opts :env)})))
  (let [^AgentParameters$Builder b (AgentParameters/builder ^String command)]
    (when (seq args)
      (.args b ^List (ArrayList. ^Collection (mapv str args))))
    (when (seq env)
      (.env b ^Map (into {} (map (fn [[k v]] [(if (keyword? k) (name k) (str k)) (str v)])) env)))
    (.inheritEnvironment b (if (contains? opts :inherit-environment?) (boolean inherit-environment?) true))
    (.build b)))

(defn stdio-transport
  "StdioAcpClientTransport that spawns the agent child process: opts
  {:command :args? :env? :inherit-environment?} and :mapper (default
  AcpJsonMapper/createDefault)."
  (^StdioAcpClientTransport [opts] (stdio-transport opts (AcpJsonMapper/createDefault)))
  (^StdioAcpClientTransport [opts ^AcpJsonMapper mapper]
   (StdioAcpClientTransport. (agent-parameters opts) mapper)))

;; ---------------------------------------------------------------------------
;; build-client

(defrecord Client [sdk mapper capabilities])

(defn build-client
  "impl (propolis.acp.v1 client ports, may be nil) + opts -> Client. See the
  ns doc for opts. The SDK's session connects on construction, so with a stdio
  transport the agent child process starts here. A handler is registered with
  the SDK only when its port or caller fn exists, and the advertised
  capabilities are exactly the ones that have a handler."
  ^Client [impl {:keys [transport client-info mapper request-timeout-ms prompt-timeout-ms
                        capabilities on-update channel on-auth-status request-permission
                        read-text-file write-text-file
                        create-terminal terminal-output release-terminal wait-for-exit kill-terminal]
                 :as opts}]
  (let [^AcpJsonMapper mapper (or mapper (AcpJsonMapper/createDefault))
        ^AcpClientTransport transport transport
        _ (when-not transport (throw (ex-info "build-client needs a :transport" {})))
        caps (or capabilities (client-capabilities impl opts))
        _ (when-not (m/validate schema/ClientCapabilities caps)
            (throw (ex-info "build-client: clientCapabilities do not validate" {:capabilities caps})))
        fs-port (satisfies? ports/IAcpFileSystem impl)
        term-port (satisfies? ports/IAcpTerminals impl)
        fn-of (fn [supplied port-fn cls]
                (when-let [f (or supplied port-fn)] (handler mapper f cls)))
        perm (fn-of request-permission
                    (when (satisfies? ports/IAcpPermissionGate impl) #(ports/request-permission impl %))
                    AcpSchema$RequestPermissionResponse)
        rtf (fn-of read-text-file (when fs-port #(ports/read-text-file impl %)) AcpSchema$ReadTextFileResponse)
        wtf (fn-of write-text-file (when fs-port #(ports/write-text-file impl %)) AcpSchema$WriteTextFileResponse)
        terms (when (or term-port create-terminal)
                [(fn-of create-terminal (when term-port #(ports/create-terminal impl %)) AcpSchema$CreateTerminalResponse)
                 (fn-of terminal-output (when term-port #(ports/terminal-output impl %)) AcpSchema$TerminalOutputResponse)
                 (fn-of release-terminal (when term-port #(ports/release-terminal impl %)) AcpSchema$ReleaseTerminalResponse)
                 (fn-of wait-for-exit (when term-port #(ports/wait-for-exit impl %)) AcpSchema$WaitForTerminalExitResponse)
                 (fn-of kill-terminal (when term-port #(ports/kill-terminal impl %)) AcpSchema$KillTerminalCommandResponse)])
        terms (when (every? some? terms) terms)
        elicit (fn-of nil (when (satisfies? ports/IAcpElicitor impl) #(ports/elicit impl %))
                      AcpSchema$CreateElicitationResponse)
        sink (or on-update (when channel (channel-sink channel)))
        auth-sink (or on-auth-status
                      (when (satisfies? ports/IAcpAuthStatusListener impl) #(ports/auth-status-changed impl %)))
        ^AcpClient$AsyncSpec spec (AcpClient/async transport)
        spec (cond-> spec
               client-info (.clientInfo (c/->implementation client-info))
               request-timeout-ms (.requestTimeout (Duration/ofMillis (long request-timeout-ms)))
               prompt-timeout-ms (.promptTimeout (Duration/ofMillis (long prompt-timeout-ms)))
               true (.clientCapabilities (c/->client-capabilities caps))
               perm (.requestPermissionHandler perm)
               rtf (.readTextFileHandler rtf)
               wtf (.writeTextFileHandler wtf)
               terms (.createTerminalHandler ^java.util.function.Function (nth terms 0))
               terms (.terminalOutputHandler ^java.util.function.Function (nth terms 1))
               terms (.releaseTerminalHandler ^java.util.function.Function (nth terms 2))
               terms (.waitForTerminalExitHandler ^java.util.function.Function (nth terms 3))
               terms (.killTerminalHandler ^java.util.function.Function (nth terms 4))
               elicit (.createElicitationHandler elicit)
               sink (.sessionUpdateHandler (update-handler sink))
               auth-sink (.notificationHandler (methods/method-name :auth/status-update)
                                               (auth-status-handler mapper auth-sink)))
        sdk (.build spec)]
    (->Client sdk mapper caps)))

;; ---------------------------------------------------------------------------
;; Client -> agent requests

(defn- ->record
  "Wire map -> an SDK record of `cls` through the mapper (the codec's generic
  path); a propolis error value when the codec or the SDK refuses the map."
  [^AcpJsonMapper mapper m ^Class cls]
  (c/encode #(c/map->record mapper (present (or % {})) cls) (or m {})))

(defn- wire
  "Response record -> wire map through the mapper, absent members dropped."
  [^AcpJsonMapper mapper rec]
  (present (or (c/record->map mapper rec) {})))

(defn- params!
  "Validate an outgoing request map against the ACP v1 schema for `method` at
  the edge: an invalid map is -32602 here, never a malformed frame on the wire."
  [method req]
  (let [sch (get-in schema/method-schemas [method :params])]
    (cond
      (not (map? req))
      (errors/error :jsonrpc/invalid-params {:message (str method ": params must be a map")})
      (and sch (not (m/validate sch req)))
      (errors/error :jsonrpc/invalid-params
                    {:message (str method ": params do not validate against the ACP v1 schema")
                     :data [{:method method
                             :errors (vec (take 4 (map #(select-keys % [:in :type])
                                                       (:errors (m/explain sch req)))))}]})
      :else req)))

(defn- request
  "method + wire map -> the SDK record of `cls`, or an error value: the map is
  validated against the ACP v1 schema at the edge (-32602), then encoded."
  [client method req ^Class cls]
  (let [p (params! method req)]
    (if (errors/error? p) p (->record (:mapper client) p cls))))

(defn- reply!
  "Send `rec` (a record, or an error value from the codec) through the
  blocking SDK call `call` and decode its response with `decode`."
  [rec call decode]
  (if (errors/error? rec)
    rec
    (let [r (block-on (call rec))]
      (if (errors/error? r) r (decode r)))))

(defn initialize!
  "initialize (ACP-INIT-*): returns the InitializeResponse map. The protocol
  version defaults to propolis.acp.v1.methods/protocol-version."
  (^Client [^Client client] (initialize! client methods/protocol-version))
  (^Client [^Client client protocol-version]
   (let [r (block-on (.initialize ^AcpAsyncClient (:sdk client) (int protocol-version) nil))]
     (if (errors/error? r) r (c/initialize-response->map r)))))

(defn authenticate!
  "authenticate: req {:methodId \"login\"} (or the agent's own auth method id)."
  [^Client client req]
  (reply! (request client "authenticate" req AcpSchema$AuthenticateRequest)
          #(.authenticate ^AcpAsyncClient (:sdk client) ^AcpSchema$AuthenticateRequest %)
          #(wire (:mapper client) %)))

(defn new-session!
  "session/new (ACP-SESSION-*): req {:cwd (absolute) :mcpServers [...]} or an
  error value from the codec; returns the NewSessionResponse map."
  [^Client client req]
  (reply! (request client "session/new" req AcpSchema$NewSessionRequest)
          #(.newSession ^AcpAsyncClient (:sdk client) ^AcpSchema$NewSessionRequest %)
          c/new-session-response->map))

(defn load-session!
  "session/load (ACP-LOAD-*): req {:sessionId :cwd :mcpServers [...]}: the
  agent replays the history as session/update before answering."
  [^Client client req]
  (reply! (request client "session/load" req AcpSchema$LoadSessionRequest)
          #(.loadSession ^AcpAsyncClient (:sdk client) ^AcpSchema$LoadSessionRequest %)
          #(wire (:mapper client) %)))

(defn resume-session!
  "session/resume (ACP-RESUME-*): reattach to a session at its tip, no replay."
  [^Client client req]
  (reply! (request client "session/resume" req AcpSchema$ResumeSessionRequest)
          #(.resumeSession ^AcpAsyncClient (:sdk client) ^AcpSchema$ResumeSessionRequest %)
          #(wire (:mapper client) %)))

(defn list-sessions!
  "session/list (ACP-LIST-*): req {:cwd? :cursor?}."
  [^Client client req]
  (reply! (request client "session/list" req AcpSchema$ListSessionsRequest)
          #(.listSessions ^AcpAsyncClient (:sdk client) ^AcpSchema$ListSessionsRequest %)
          #(wire (:mapper client) %)))

(defn close-session!
  "session/close (ACP-CLOSE-*): cancels an in-flight turn and frees the session."
  [^Client client session-id]
  (reply! (request client "session/close" {:sessionId session-id} AcpSchema$CloseSessionRequest)
          #(.closeSession ^AcpAsyncClient (:sdk client) ^AcpSchema$CloseSessionRequest %)
          #(wire (:mapper client) %)))

(defn delete-session!
  "session/delete (ACP-DELETE-*)."
  [^Client client session-id]
  (reply! (request client "session/delete" {:sessionId session-id} AcpSchema$DeleteSessionRequest)
          #(.deleteSession ^AcpAsyncClient (:sdk client) ^AcpSchema$DeleteSessionRequest %)
          #(wire (:mapper client) %)))

(defn set-mode!
  "session/set_mode (ACP-MODES-*): req {:sessionId :modeId}."
  [^Client client req]
  (reply! (request client "session/set_mode" req AcpSchema$SetSessionModeRequest)
          #(.setSessionMode ^AcpAsyncClient (:sdk client) ^AcpSchema$SetSessionModeRequest %)
          #(wire (:mapper client) %)))

(defn set-config-option!
  "session/set_config_option (ACP-CONFIG-*): req {:sessionId :configId
  :value string-or-boolean} (a :type \"boolean\" selects the boolean form)."
  [^Client client req]
  (reply! (request client "session/set_config_option" req AcpSchema$SetSessionConfigOptionRequest)
          #(.setSessionConfigOption ^AcpAsyncClient (:sdk client) ^AcpSchema$SetSessionConfigOptionRequest %)
          #(wire (:mapper client) %)))

(defn prompt!
  "session/prompt (ACP-PROMPT-*): one turn. session/update notifications
  stream to :on-update / :channel as the agent emits them; the answer is the
  PromptResponse map, _meta included. With `signal` (see cancellation-signal)
  a cancelled signal sends session/cancel for this turn and stops waiting."
  ([^Client client req] (prompt! client req nil))
  ([^Client client req ^CancellationSignal signal]
   (let [p (params! "session/prompt" req)]
     (if (errors/error? p)
       p
       (let [rec (c/encode c/->prompt-request p)]
         (if (errors/error? rec)
           rec
           (let [m (if signal
                     (.prompt ^AcpAsyncClient (:sdk client) ^AcpSchema$PromptRequest rec signal)
                     (.prompt ^AcpAsyncClient (:sdk client) ^AcpSchema$PromptRequest rec))
                 r (block-on m)]
             (if (errors/error? r) r (prompt-response r)))))))))

(defn cancel!
  "session/cancel: a notification, never answered (ACP-CANCEL-*). The
  in-flight session/prompt still settles. Returns nil or an error value."
  [^Client client session-id]
  (block-on (.cancel ^AcpAsyncClient (:sdk client)
                  ^AcpSchema$CancelNotification (c/->cancel-notification {:sessionId session-id}))))

(defn close!
  "Close the connection gracefully: the session stops, then the transport,
  which ends the agent child process. Blocks; returns nil or an error value."
  [^Client client]
  (block-on (.closeGracefully ^AcpAsyncClient (:sdk client))))

(defn cancellation-signal
  "A fresh SDK CancellationSignal for the signal arity of prompt!."
  ^CancellationSignal [] (CancellationSignal.))

(defn cancel-signal!
  "Cancel a signal: session/cancel for the prompt it drives, and prompt! stops
  waiting. Returns nil."
  [^CancellationSignal signal]
  (.cancel signal)
  nil)
