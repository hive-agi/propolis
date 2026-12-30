(ns propolis.acp.sdk.agent
  "Thin adapter: a propolis.acp.v1 agent implementation (the role ports) ->
  an AcpAsyncAgent of the official java-sdk (acp-core 0.84.0). JVM only;
  lives under the :sdk alias. This is what hive-agent calls.

  API:
    (build-agent impl opts)  -> AcpAsyncAgent (not started)
    (stdio-transport)        -> StdioAcpAgentTransport over System/in, out
    (run-stdio! impl opts)   -> builds, starts, blocks until stdin EOF

  opts: {:transport t                ; required for build-agent
         :agent-info {:name :version :title?}
         :mapper AcpJsonMapper       ; default AcpJsonMapper/createDefault
         :executor Scheduler         ; where port calls run, default boundedElastic
         :cancel-grace-ms 5000}      ; a cancelled turn whose port ignores cancel answers cancelled after this

  What the adapter owns (the SDK does not):
  - the initialized? gate: every request before initialize answers -32600;
  - the session set: session/prompt for an id that was never created,
    loaded or resumed answers -32002, unless the impl's IAcpSessionDirectory
    says it exists;
  - honest capabilities: agentCapabilities come from the ports the impl
    satisfies (propolis.capability/acp-agent-capabilities); a handler is
    registered with the SDK only for a port the impl implements, so an
    unimplemented method answers -32601 from the SDK itself. acp-core 0.84.0
    can route neither session/options, session/set_title nor auth/status, so
    IAcpSessionOptions, IAcpSessionTitler and IAcpAuthStatus are neither
    served nor advertised here;
  - cancel: session/cancel reaches the turn through PromptContext.whenCancelled,
    which calls the impl's IAcpPrompter cancel; a turn that was cancelled
    always answers stopReason cancelled, whatever the impl returned.

  Ports are synchronous and may block; the adapter runs every port call on
  :executor, never on the SDK's single inbound thread. emit! blocks until the
  SDK accepted the update, so updates keep their order. An error value from
  a port becomes AcpProtocolException with its code; a thrown exception
  becomes -32603."
  (:require [propolis.acp.sdk.codec :as c]
            [propolis.acp.v1.ports :as ports]
            [propolis.capability :as capability]
            [propolis.core.errors :as errors])
  (:import (com.agentclientprotocol.sdk.agent AcpAgent AcpAgent$AsyncAgentBuilder
                                              AcpAgent$AuthenticateHandler AcpAgent$CloseSessionHandler
                                              AcpAgent$DeleteSessionHandler AcpAgent$InitializeHandler
                                              AcpAgent$ListSessionsHandler AcpAgent$LoadSessionHandler
                                              AcpAgent$LogoutHandler AcpAgent$NewSessionHandler
                                              AcpAgent$PromptHandler AcpAgent$ResumeSessionHandler
                                              AcpAgent$SetSessionConfigOptionHandler
                                              AcpAgent$SetSessionModeHandler AcpAsyncAgent PromptContext)
           (com.agentclientprotocol.sdk.agent.transport StdioAcpAgentTransport)
           (com.agentclientprotocol.sdk.error AcpProtocolException)
           (com.agentclientprotocol.sdk.json AcpJsonMapper)
           (com.agentclientprotocol.sdk.spec AcpAgentTransport AcpSchema
                                             AcpSchema$AuthenticateResponse AcpSchema$CloseSessionRequest
                                             AcpSchema$CloseSessionResponse AcpSchema$DeleteSessionRequest
                                             AcpSchema$DeleteSessionResponse AcpSchema$InitializeRequest
                                             AcpSchema$ListSessionsResponse AcpSchema$LoadSessionRequest
                                             AcpSchema$LoadSessionResponse AcpSchema$LogoutResponse
                                             AcpSchema$NewSessionRequest AcpSchema$PromptRequest
                                             AcpSchema$PromptResponse AcpSchema$ResumeSessionRequest
                                             AcpSchema$ResumeSessionResponse
                                             AcpSchema$SetSessionConfigOptionResponse
                                             AcpSchema$SetSessionModeResponse)
           (java.util.concurrent ConcurrentHashMap)
           (java.util.concurrent.atomic AtomicBoolean)
           (java.util.function Supplier)
           (reactor.core.publisher Mono)
           (reactor.core.scheduler Scheduler Schedulers)))

(set! *warn-on-reflection* true)

;; ---------------------------------------------------------------------------
;; Pure helpers

(defn negotiate-version
  "ACP: answer the client's version when supported, else our latest (1)."
  [requested]
  (if (= requested AcpSchema/LATEST_PROTOCOL_VERSION) requested AcpSchema/LATEST_PROTOCOL_VERSION))

(defn agent-capabilities
  "impl -> AgentCapabilities map: the port-derived flags win over anything
  the impl's own initialize claims for them. Only what this adapter serves is
  advertised: never options, title or auth.status, which acp-core 0.84.0
  cannot route, and auth.logout only when impl satisfies IAcpAuthenticator."
  [impl claimed]
  (let [derived (capability/acp-agent-capabilities impl)
        sc (dissoc (:sessionCapabilities derived) :options :title)
        auth (cond-> (dissoc (:auth claimed) :status)
               (not (satisfies? ports/IAcpAuthenticator impl)) (dissoc :logout))]
    (cond-> (merge claimed (select-keys derived [:loadSession]))
      (seq sc) (assoc :sessionCapabilities sc)
      (empty? sc) (dissoc :sessionCapabilities)
      (seq auth) (assoc :auth auth)
      (empty? auth) (dissoc :auth))))

(defn initialize-response
  "InitializeRequest map -> InitializeResponse map, honest by construction."
  [impl req]
  (let [own (when (satisfies? ports/IAcpInitializer impl) (ports/initialize impl req))]
    (if (errors/error? own)
      own
      (-> (merge {:authMethods []} own)
          (assoc :protocolVersion (negotiate-version (:protocolVersion req)))
          (assoc :agentCapabilities (agent-capabilities impl (:agentCapabilities own)))))))

(defn final-stop-reason
  "A cancelled turn answers cancelled (ACP-CANCEL-002), else the impl's."
  [cancelled? response]
  (if cancelled? {:stopReason "cancelled"} response))

;; ---------------------------------------------------------------------------
;; Mono plumbing

(defn- ->error ^Throwable [err] (c/->protocol-exception err))

(defn- not-initialized ^Mono [method]
  (Mono/error (->error (errors/error :jsonrpc/invalid-request {:message (str method " sent before initialize")}))))

(defn- unknown-session ^Mono [sid]
  (Mono/error (->error (errors/error :acp/resource-not-found {:message (str "Unknown session: " sid)
                                                              :data [{:sessionId sid}]}))))

(defn- answer
  "Run the port call `thunk` on `sched`; error value -> Mono/error, thrown ->
  -32603, else (encode result)."
  ^Mono [^Scheduler sched thunk encode]
  (-> (Mono/fromCallable
       (fn []
         (let [r (try (thunk)
                      (catch AcpProtocolException e (throw e))
                      (catch Throwable t
                        (errors/error :jsonrpc/internal-error {:message (str (.getName (class t)) ": " (ex-message t))})))]
           (if (errors/error? r) (throw (->error r)) (encode r)))))
      (.subscribeOn sched)))

;; ---------------------------------------------------------------------------
;; Session set + initialize gate

(defn- session-known? [impl ^ConcurrentHashMap sessions sid]
  (boolean (or (and sid (.containsKey sessions sid))
               (and sid (satisfies? ports/IAcpSessionDirectory impl)
                    (ports/session-exists? impl sid)))))

(defn- remember! [^ConcurrentHashMap sessions sid]
  (when sid (.put sessions sid true))
  nil)

(defn- forget! [^ConcurrentHashMap sessions sid]
  (when sid (.remove sessions sid))
  nil)

(defmacro ^:private gated
  "Answer -32600 for `method` until initialize has succeeded, else body (a Mono)."
  [initialized? method & body]
  `(if (.get ~(with-meta initialized? {:tag 'java.util.concurrent.atomic.AtomicBoolean}))
     (do ~@body)
     (not-initialized ~method)))

;; ---------------------------------------------------------------------------
;; Prompt turn

(defn- on-complete
  "Subscribe to `m` (a Mono<Void>) and run `f` once it completes."
  [^Mono m f]
  (.subscribe m
              (reify java.util.function.Consumer (accept [_ _] nil))
              (reify java.util.function.Consumer (accept [_ _] nil))
              (reify Runnable (run [_] (f)))))

(defn prompt-turn
  "One session/prompt turn. The port runs on `sched`; emit! hands each
  SessionNotification map ({:sessionId .. :update ..}, or a bare update map)
  to the SDK and blocks until it is sent, so updates keep their order.
  session/cancel reaches the port through PromptContext.whenCancelled; a
  cancelled turn answers stopReason cancelled, and a port that ignores the
  cancel is answered cancelled anyway after :cancel-grace-ms (default 5000)."
  ^Mono [impl ^Scheduler sched {:keys [cancel-grace-ms] :or {cancel-grace-ms 5000}} m ^PromptContext ctx]
  (let [cancelled? (AtomicBoolean. false)
        emit!      (fn [notif]
                     (let [u (if (contains? notif :update) (:update notif) notif)]
                       (.block (.sendSessionUpdate ctx (c/->session-update u)))
                       nil))
        _          (on-complete (.whenCancelled ctx)
                                (fn []
                                  (.set cancelled? true)
                                  (try (ports/cancel impl {:sessionId (:sessionId m)})
                                       (catch Throwable _ nil))))
        turn       (-> (Mono/fromCallable
                        (fn []
                          (try (ports/prompt impl m emit!)
                               (catch Throwable t
                                 (if (.get cancelled?)
                                   {:stopReason "cancelled"}
                                   (errors/error :jsonrpc/internal-error
                                                 {:message (str (.getName (class t)) ": " (ex-message t))}))))))
                       (.subscribeOn sched))
        forced     (-> (.whenCancelled ctx)
                       (.then (Mono/delay (java.time.Duration/ofMillis (long cancel-grace-ms))))
                       (.thenReturn {:stopReason "cancelled"}))]
    (-> (Mono/firstWithSignal ^"[Lreactor.core.publisher.Mono;" (into-array Mono [turn forced]))
        (.flatMap (reify java.util.function.Function
                    (apply [_ r]
                      (if (errors/error? r)
                        (Mono/error (->error r))
                        (Mono/just (c/->prompt-response (final-stop-reason (.get cancelled?) r))))))))))

;; ---------------------------------------------------------------------------
;; build-agent

(defn- generic
  "A handler body for a method with no dedicated codec: request record ->
  map, port call on `sched`, map -> response record of `cls`."
  ^Mono [^AcpJsonMapper mapper ^Scheduler sched req thunk ^Class cls after]
  (let [m (c/record->map mapper req)]
    (answer sched #(let [r (thunk m)] (when-not (errors/error? r) (after m r)) r)
            #(c/map->record mapper (or % {}) cls))))

(defn build-agent
  "impl (propolis.acp.v1 agent ports) -> AcpAsyncAgent, not started. See the
  ns doc for opts. A method is registered with the SDK only when impl
  satisfies its port; anything else is the SDK's own -32601."
  ^AcpAsyncAgent [impl {:keys [transport agent-info mapper executor] :as opts}]
  (let [^AcpJsonMapper mapper (or mapper (AcpJsonMapper/createDefault))
        ^Scheduler sched (or executor (Schedulers/boundedElastic))
        initialized? (AtomicBoolean. false)
        sessions (ConcurrentHashMap.)
        agent-ref (promise)
        known? #(session-known? impl sessions %)
        ^AcpAgent$AsyncAgentBuilder b
        (AcpAgent/async ^AcpAgentTransport transport)]
    (.initializeHandler
     b (reify AcpAgent$InitializeHandler
         (handle [_ req]
           (let [m (c/initialize-request->map req)
                 finish (fn [r]
                          (.set initialized? true)
                          (c/->initialize-response
                           (cond-> r agent-info (update :agentInfo (fnil identity agent-info)))))]
             (answer sched #(initialize-response impl m) finish)))))
    (when (satisfies? ports/IAcpSessions impl)
      (.newSessionHandler
       b (reify AcpAgent$NewSessionHandler
           (handle [_ req]
             (gated initialized? "session/new"
                    (answer sched
                            #(let [r (ports/new-session impl (c/new-session-request->map req))]
                               (when-not (errors/error? r) (remember! sessions (:sessionId r)))
                               r)
                            c/->new-session-response))))))
    (when (satisfies? ports/IAcpPrompter impl)
      (.promptHandler
       b (reify AcpAgent$PromptHandler
           (handle [_ req ctx]
             (gated initialized? "session/prompt"
                    (let [m (c/prompt-request->map req)]
                      (if (known? (:sessionId m))
                        (prompt-turn impl sched opts m ctx)
                        (unknown-session (:sessionId m)))))))))
    (when (satisfies? ports/IAcpSessionRestore impl)
      (.loadSessionHandler
       b (reify AcpAgent$LoadSessionHandler
           (handle [_ req]
             (gated initialized? "session/load"
                    (let [m (c/record->map mapper req)
                          sid (:sessionId m)
                          emit! (fn [notif]
                                  (let [u (if (contains? notif :update) (:update notif) notif)]
                                    (.block (.sendSessionUpdate ^AcpAsyncAgent @agent-ref ^String sid
                                                                (c/->session-update u)))
                                    nil))]
                      (answer sched
                              #(let [r (ports/load-session impl m emit!)]
                                 (when-not (errors/error? r) (remember! sessions sid))
                                 r)
                              (fn [r] (c/map->record mapper (or r {}) AcpSchema$LoadSessionResponse))))))))
      (.resumeSessionHandler
       b (reify AcpAgent$ResumeSessionHandler
           (handle [_ req]
             (gated initialized? "session/resume"
                    (generic mapper sched req #(ports/resume-session impl %) AcpSchema$ResumeSessionResponse
                             (fn [m _] (remember! sessions (:sessionId m)))))))))
    (when (satisfies? ports/IAcpSessionCatalog impl)
      (.listSessionsHandler
       b (reify AcpAgent$ListSessionsHandler
           (handle [_ req]
             (gated initialized? "session/list"
                    (generic mapper sched req #(ports/list-sessions impl %) AcpSchema$ListSessionsResponse
                             (fn [_ _] nil))))))
      (.closeSessionHandler
       b (reify AcpAgent$CloseSessionHandler
           (handle [_ req]
             (gated initialized? "session/close"
                    (generic mapper sched req #(ports/close-session impl %) AcpSchema$CloseSessionResponse
                             (fn [m _] (forget! sessions (:sessionId m))))))))
      (.deleteSessionHandler
       b (reify AcpAgent$DeleteSessionHandler
           (handle [_ req]
             (gated initialized? "session/delete"
                    (generic mapper sched req #(ports/delete-session impl %) AcpSchema$DeleteSessionResponse
                             (fn [m _] (forget! sessions (:sessionId m)))))))))
    (when (satisfies? ports/IAcpConfigurable impl)
      (.setSessionModeHandler
       b (reify AcpAgent$SetSessionModeHandler
           (handle [_ req]
             (gated initialized? "session/set_mode"
                    (generic mapper sched req #(ports/set-mode impl %) AcpSchema$SetSessionModeResponse
                             (fn [_ _] nil))))))
      (.setSessionConfigOptionHandler
       b (reify AcpAgent$SetSessionConfigOptionHandler
           (handle [_ req]
             (gated initialized? "session/set_config_option"
                    (generic mapper sched req #(ports/set-config-option impl %)
                             AcpSchema$SetSessionConfigOptionResponse (fn [_ _] nil)))))))
    (when (satisfies? ports/IAcpAuthenticator impl)
      (.authenticateHandler
       b (reify AcpAgent$AuthenticateHandler
           (handle [_ req]
             (generic mapper sched req #(ports/authenticate impl %) AcpSchema$AuthenticateResponse
                      (fn [_ _] nil)))))
      (.logoutHandler
       b (reify AcpAgent$LogoutHandler
           (handle [_ req]
             (gated initialized? "logout"
                    (generic mapper sched req #(ports/logout impl %) AcpSchema$LogoutResponse
                             (fn [_ _] nil)))))))
    (let [a (.build b)]
      (deliver agent-ref a)
      a)))

;; ---------------------------------------------------------------------------
;; stdio

(defn stdio-transport
  "StdioAcpAgentTransport over System/in and System/out."
  (^StdioAcpAgentTransport [] (stdio-transport (AcpJsonMapper/createDefault)))
  (^StdioAcpAgentTransport [^AcpJsonMapper mapper] (StdioAcpAgentTransport. mapper)))

(defn run-stdio!
  "Build the agent over stdio, start it and block until the client closes
  stdin. Returns nil."
  [impl opts]
  (let [mapper (or (:mapper opts) (AcpJsonMapper/createDefault))
        a (build-agent impl (assoc opts :mapper mapper :transport (stdio-transport mapper)))]
    (.block (.start a))
    (.block (.awaitTermination a))
    nil))
