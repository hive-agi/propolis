(ns propolis.acp.sdk.agent
  "Thin adapter: a propolis.acp.v1 agent implementation (the role ports) ->
  an AcpAsyncAgent of the official java-sdk (acp-core 0.81.0). JVM only;
  lives under the :sdk alias. This is what hive-agent calls.

  API:
    (build-agent impl opts)  -> AcpAsyncAgent (not started)
    (stdio-transport)        -> StdioAcpAgentTransport over System/in, out
    (run-stdio! impl opts)   -> builds, starts, blocks until stdin EOF

  opts: {:transport t                ; required for build-agent
         :agent-info {:name :version :title?}
         :mapper AcpJsonMapper       ; default AcpJsonMapper/createDefault
         :executor Scheduler}        ; where port calls run, default boundedElastic

  What the adapter owns (the SDK does not):
  - the initialized? gate: every request before initialize answers -32600;
  - the session set: session/prompt for an id that was never created,
    loaded or resumed answers -32002, unless the impl's IAcpSessionDirectory
    says it exists;
  - honest capabilities: agentCapabilities come from the ports the impl
    satisfies (propolis.capability/acp-agent-capabilities); a handler is
    registered with the SDK only for a port the impl implements, so an
    unimplemented method answers -32601 from the SDK itself;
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
  the impl's own initialize claims for them."
  [impl claimed]
  (let [derived (capability/acp-agent-capabilities impl)
        sc (:sessionCapabilities derived)]
    (cond-> (merge claimed (select-keys derived [:loadSession]))
      (seq sc) (assoc :sessionCapabilities sc)
      (empty? sc) (dissoc :sessionCapabilities))))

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

;; CONTINUED-BELOW
