(ns hive-a2a.server
  "The A2A v1 JSON-RPC server: a2a-java's DefaultRequestHandler wired by hand
   (no Quarkus, no CDI container) and served over Ring/Aleph.

   Ported from the int-sp1 spike (vendor-study/interop/spike-a2a-java
   src/spike/sut.clj, signed fb42cbe), which passes a2a-tck MUST over JSONRPC:
   - `config-provider` replaces MicroProfile Config (seam 4);
   - the push URL validator's @Inject field is set by reflection (seam 5);
   - JsonRpcTransportMetadata + META-INF/services make AgentCardValidator
     see the JSONRPC transport (seam 6), with the thread context class loader
     bound around the SDK calls;
   - `jsonrpc-handler*` is the Ring port of A2AServerRoutes, SSE over a
     manifold stream (seam 7).
   hive's part comes in as port values: an IA2AExecutor (+ canceller) and an
   IA2ATaskReader + IA2ATaskWriter, wrapped by propolis.a2a.sdk.adapter.

   In front of the SDK sit the two hive gates from hive-a2a.config: the client
   allow-list (every route) and the bearer token (every JSON-RPC call; the
   card stays public, as A2A discovery needs)."
  (:require [aleph.http :as http]
            [aleph.netty :as netty]
            [clojure.string :as str]
            [hive-a2a.card :as card]
            [hive-a2a.config :as cfg]
            [hive-dsl.result :as r]
            [manifold.stream :as s]
            [propolis.a2a.sdk.adapter :as ad]
            [propolis.a2a.sdk.codec :as codec])
  (:import (java.util HashMap List Map Optional Properties)
           (java.util.concurrent ExecutorService Executors Flow$Publisher Flow$Subscriber Flow$Subscription)
           (java.util.concurrent.atomic AtomicLong)
           (org.a2aproject.sdk.server ServerCallContext AgentCardCacheMetadata)
           (org.a2aproject.sdk.server.auth UnauthenticatedUser TaskOperation)
           (org.a2aproject.sdk.server.config A2AConfigProvider)
           (org.a2aproject.sdk.server.events InMemoryQueueManager MainEventBus MainEventBusProcessor)
           (org.a2aproject.sdk.server.extensions A2AExtensions)
           (org.a2aproject.sdk.server.requesthandlers DefaultRequestHandler)
           (org.a2aproject.sdk.server.tasks InMemoryPushNotificationConfigStore
                                            BasePushNotificationSender
                                            DefaultPushNotificationUrlValidator)
           (org.a2aproject.sdk.server.util.sse SseFormatter)
           (org.a2aproject.sdk.spec A2AError AgentCard TransportProtocol JSONParseError
                                    InvalidParamsError MethodNotFoundError InvalidRequestError
                                    UnsupportedOperationError ContentTypeNotSupportedError
                                    MessageSendParams TaskIdParams)
           (org.a2aproject.sdk.grpc.utils JSONRPCUtils ProtoUtils$ToProto)
           (org.a2aproject.sdk.jsonrpc.common.json JsonUtil IdJsonMappingException
                                                   InvalidParamsJsonMappingException
                                                   MethodNotFoundJsonMappingException
                                                   JsonMappingException JsonProcessingException)
           (org.a2aproject.sdk.jsonrpc.common.wrappers A2AErrorResponse A2AResponse A2ARequest
                                                       NonStreamingJSONRPCRequest
                                                       GetTaskRequest CancelTaskRequest ListTasksRequest
                                                       CreateTaskPushNotificationConfigRequest
                                                       GetTaskPushNotificationConfigRequest
                                                       ListTaskPushNotificationConfigsRequest
                                                       DeleteTaskPushNotificationConfigRequest
                                                       GetExtendedAgentCardRequest SendMessageRequest
                                                       SendStreamingMessageRequest SubscribeToTaskRequest
                                                       GetTaskResponse CancelTaskResponse SendMessageResponse
                                                       ListTasksResponse
                                                       CreateTaskPushNotificationConfigResponse
                                                       GetTaskPushNotificationConfigResponse
                                                       ListTaskPushNotificationConfigsResponse
                                                       DeleteTaskPushNotificationConfigResponse
                                                       GetExtendedAgentCardResponse
                                                       SendStreamingMessageResponse)
           (org.a2aproject.sdk.transport.jsonrpc.handler JSONRPCHandler)
           (com.google.gson JsonSyntaxException)))

;; SPDX-License-Identifier: LicenseRef-MITNC-1.1

(set! *warn-on-reflection* true)

;; ---------------------------------------------------------------------------
;; Seam 6: transport discovery

;; AgentCardValidator discovers transports via ServiceLoader<TransportMetadata>;
;; a2a-java ships the JSONRPC one only in its Quarkus reference module.
;; resources/META-INF/services/org.a2aproject.sdk.server.TransportMetadata
;; names this field-less deftype (public no-arg ctor).
(deftype JsonRpcTransportMetadata []
  org.a2aproject.sdk.server.TransportMetadata
  (getTransportProtocol [_] (.asString TransportProtocol/JSONRPC)))

(def ^ClassLoader dyn-loader
  "The loader that can see the deftype above. ServiceLoader uses the thread
   context loader, and Aleph worker threads do not carry it."
  (.getClassLoader JsonRpcTransportMetadata))

(defn- with-loader* [f]
  (let [t (Thread/currentThread) old (.getContextClassLoader t)]
    (.setContextClassLoader t dyn-loader)
    (try (f) (finally (.setContextClassLoader t old)))))

;; ---------------------------------------------------------------------------
;; Seam 4: config (MicroProfile Config replacement)

(def sdk-overrides
  {"a2a.authorization.required" "false"
   "a2a.push-notification.enabled" "true"
   "a2a.push-notification.url.allowed-schemes" "https,http"
   "a2a.push-notification.url.allow-private-network-targets" "true"})

(defn config-provider ^A2AConfigProvider [overrides]
  (let [props (doto (Properties.)
                (.load (.getResourceAsStream (clojure.lang.RT/baseLoader) "META-INF/a2a-defaults.properties")))
        m (merge (into {} props) sdk-overrides overrides)]
    (reify A2AConfigProvider
      (getValue [_ k] (or (get m k) (throw (IllegalArgumentException. (str "no config " k)))))
      (getOptionalValue [_ k] (Optional/ofNullable (get m k))))))

(defn- set-field! [obj ^String fname v]
  (let [f (.getDeclaredField (class obj) fname)]
    (.setAccessible f true)
    (.set f obj v)
    obj))

;; ---------------------------------------------------------------------------
;; Wiring: what CDI producers do, by hand

(defn build-system
  "Wire the SDK around EXECUTOR (IA2AExecutor, optionally IA2ATaskCanceller)
   and STORE (IA2ATaskReader + IA2ATaskWriter) with CARD-MAP."
  [{:keys [executor store card-map sdk-config]}]
  (with-loader*
    (fn []
      (let [cfgp       (config-provider sdk-config)
            task-store (ad/task-store store)
            push-store (InMemoryPushNotificationConfigStore.)
            validator  (set-field! (DefaultPushNotificationUrlValidator.) "configProvider" cfgp)
            push-send  (BasePushNotificationSender. push-store validator)
            bus        (MainEventBus.)
            queues     (InMemoryQueueManager. task-store bus)
            processor  (MainEventBusProcessor. bus task-store push-send queues)
            pool       (Executors/newCachedThreadPool)
            consumers  (Executors/newCachedThreadPool)
            handler    (-> (DefaultRequestHandler/builder)
                           (.agentExecutor (ad/agent-executor executor))
                           (.taskStore task-store)
                           (.queueManager queues)
                           (.pushConfigStore push-store)
                           (.pushNotificationsEnabled true)
                           (.mainEventBusProcessor processor)
                           (.executor pool)
                           (.eventConsumerExecutor consumers)
                           (.authorizationRequired false)
                           (.build))
            ^AgentCard card (codec/->agent-card card-map)
            jsonrpc    (JSONRPCHandler. card handler pool)]
        {:card card :jsonrpc jsonrpc :cache (AgentCardCacheMetadata. card cfgp)
         :processor processor :pools [pool consumers]}))))

;; ---------------------------------------------------------------------------
;; Seam 7: A2AServerRoutes on Ring/Aleph

(defn- call-context ^ServerCallContext [req]
  (let [hdrs  (:headers req)
        state (HashMap.)]
    (.put state "headers" (HashMap. ^Map hdrs))
    (.put state "tenant" "")
    (.put state "transport" TransportProtocol/JSONRPC)
    (ServerCallContext. UnauthenticatedUser/INSTANCE state
                        (A2AExtensions/getRequestedExtensions
                         (if-let [x (get hdrs "a2a-extensions")] (List/of x) (List/of)))
                        (get hdrs "a2a-version"))))

(defn- to-proto [^A2AResponse r]
  (condp instance? r
    GetTaskResponse (ProtoUtils$ToProto/task (.getResult ^GetTaskResponse r))
    CancelTaskResponse (ProtoUtils$ToProto/task (.getResult ^CancelTaskResponse r))
    SendMessageResponse (ProtoUtils$ToProto/taskOrMessage (.getResult ^SendMessageResponse r))
    ListTasksResponse (ProtoUtils$ToProto/listTasksResult (.getResult ^ListTasksResponse r))
    CreateTaskPushNotificationConfigResponse (ProtoUtils$ToProto/createTaskPushNotificationConfigResponse (.getResult ^CreateTaskPushNotificationConfigResponse r))
    GetTaskPushNotificationConfigResponse (ProtoUtils$ToProto/getTaskPushNotificationConfigResponse (.getResult ^GetTaskPushNotificationConfigResponse r))
    ListTaskPushNotificationConfigsResponse (ProtoUtils$ToProto/listTaskPushNotificationConfigsResponse (.getResult ^ListTaskPushNotificationConfigsResponse r))
    DeleteTaskPushNotificationConfigResponse (com.google.protobuf.Empty/getDefaultInstance)
    GetExtendedAgentCardResponse (ProtoUtils$ToProto/getExtendedCardResponse (.getResult ^GetExtendedAgentCardResponse r))
    SendStreamingMessageResponse (ProtoUtils$ToProto/taskOrMessageStream (.getResult ^SendStreamingMessageResponse r))))

(defn serialize ^String [^A2AResponse r]
  (cond
    (instance? A2AErrorResponse r) (JSONRPCUtils/toJsonRPCErrorResponse (.getId r) (.getError r))
    (.getError r) (JSONRPCUtils/toJsonRPCErrorResponse (.getId r) (.getError r))
    :else (JSONRPCUtils/toJsonRPCResultResponse (.getId r) (to-proto r))))

(defn- non-streaming [^JSONRPCHandler h req ctx]
  (condp instance? req
    GetTaskRequest (.onGetTask h req ctx)
    CancelTaskRequest (.onCancelTask h req ctx)
    ListTasksRequest (.onListTasks h req ctx)
    CreateTaskPushNotificationConfigRequest (.setPushNotificationConfig h req ctx)
    GetTaskPushNotificationConfigRequest (.getPushNotificationConfig h req ctx)
    SendMessageRequest (.onMessageSend h req ctx)
    ListTaskPushNotificationConfigsRequest (.listPushNotificationConfigs h req ctx)
    DeleteTaskPushNotificationConfigRequest (.deletePushNotificationConfig h req ctx)
    GetExtendedAgentCardRequest (.onGetExtendedCardRequest h req ctx)
    (A2AErrorResponse. (.getId ^A2ARequest req) (UnsupportedOperationError.))))

(defn- sse-body
  "Subscribe synchronously to the SDK publisher (as SseResponseWriter does)
   and pipe SSE frames into a manifold stream Aleph writes chunked."
  [^Flow$Publisher pub ^ServerCallContext ctx]
  (let [out    (s/stream 64)
        ids    (AtomicLong. 0)
        first? (volatile! true)]
    (.subscribe pub
                (reify Flow$Subscriber
                  (onSubscribe [_ sub]
                    (s/on-closed out (fn []
                                       (.invokeEventConsumerCancelCallback ctx)
                                       (.cancel ^Flow$Subscription sub)))
                    (.request ^Flow$Subscription sub Long/MAX_VALUE))
                  (onNext [_ r]
                    (let [frame (SseFormatter/formatResponseAsSSE r (.getAndIncrement ids))]
                      @(s/put! out (if @first? (do (vreset! first? false) (str ": SSE stream started\n\n" frame)) frame))))
                  (onError [_ _t] (s/close! out))
                  (onComplete [_] (s/close! out))))
    out))

(defn- json-resp [body]
  {:status 200 :headers {"content-type" "application/json"} :body body})

(defn- streaming [^JSONRPCHandler h req ctx]
  (try
    (if (instance? SendStreamingMessageRequest req)
      (.authorizeTaskAccess h (.taskId (.message ^MessageSendParams (.getParams ^SendStreamingMessageRequest req))) ctx TaskOperation/MESSAGE_SEND_STREAM)
      (.authorizeTaskAccess h (.id ^TaskIdParams (.getParams ^SubscribeToTaskRequest req)) ctx TaskOperation/SUBSCRIBE_TO_TASK))
    (let [pub (if (instance? SendStreamingMessageRequest req)
                (.onMessageSendStream h req ctx)
                (.onSubscribeToTask h req ctx))]
      {:status 200
       :headers {"content-type" "text/event-stream" "cache-control" "no-cache" "x-accel-buffering" "no"}
       :body (sse-body pub ctx)})
    (catch A2AError e
      (json-resp (serialize (A2AErrorResponse. (.getId ^A2ARequest req) e))))))

(defn- jsonrpc-handler* [{:keys [^JSONRPCHandler jsonrpc]} req]
  (let [ctx  (call-context req)
        body (slurp (:body req) :encoding "UTF-8")]
    (try
      (let [r (JSONRPCUtils/parseRequestBody body "")]
        (.put (.getState ctx) "method" (.getMethod r))
        (if (instance? NonStreamingJSONRPCRequest r)
          (json-resp (serialize (non-streaming jsonrpc r ctx)))
          (streaming jsonrpc r ctx)))
      (catch A2AError e (json-resp (serialize (A2AErrorResponse. e))))
      (catch InvalidParamsJsonMappingException e
        (json-resp (serialize (A2AErrorResponse. (.getId e) (InvalidParamsError. nil (.getMessage e) nil)))))
      (catch MethodNotFoundJsonMappingException e
        (json-resp (serialize (A2AErrorResponse. (.getId e) (MethodNotFoundError. nil (.getMessage e) nil)))))
      (catch IdJsonMappingException e
        (json-resp (serialize (A2AErrorResponse. (.getId e) (InvalidRequestError. nil (.getMessage e) nil)))))
      (catch JsonMappingException e
        (json-resp (serialize (A2AErrorResponse. (InvalidRequestError. nil (.getMessage e) nil)))))
      (catch JsonSyntaxException e (json-resp (serialize (A2AErrorResponse. (JSONParseError. (.getMessage e))))))
      (catch JsonProcessingException e (json-resp (serialize (A2AErrorResponse. (JSONParseError. (.getMessage e))))))
      (catch Throwable _t
        (json-resp (serialize (A2AErrorResponse. (org.a2aproject.sdk.spec.InternalError. "Internal error"))))))))

(defn- jsonrpc-handler [sys req]
  (with-loader* #(jsonrpc-handler* sys req)))

(def card-path "/.well-known/agent-card.json")

(defn- plain [status body]
  {:status status :headers {"content-type" "text/plain"} :body body})

(defn ring-handler
  "SYS-REF derefs to the built system; CONFIG is the validated hive-a2a config."
  [sys-ref config]
  (fn [{:keys [request-method uri remote-addr] :as req}]
    (let [sys @sys-ref]
      (cond
        (not (cfg/allowed-client? (:a2a/allow config) remote-addr))
        (plain 403 "forbidden")

        (and (= :get request-method) (= card-path uri))
        {:status 200
         :headers (merge {"content-type" "application/json"}
                         (into {} (.getHttpHeadersMap ^AgentCardCacheMetadata (:cache sys))))
         :body (JsonUtil/toJson (:card sys))}

        (and (= :post request-method) (= "/" uri)
             (not (cfg/bearer-ok? (:a2a/bearer-token config) (get-in req [:headers "authorization"]))))
        {:status 401
         :headers {"content-type" "text/plain" "www-authenticate" "Bearer"}
         :body "unauthorized"}

        ;; A2AServerRoutes has .consumes(APPLICATION_JSON); answer in-band with
        ;; ContentTypeNotSupportedError (-32005) rather than a bare 415.
        (and (= :post request-method) (= "/" uri)
             (not (str/starts-with? (str/lower-case (get-in req [:headers "content-type"] "")) "application/json")))
        (json-resp (serialize (A2AErrorResponse. nil (ContentTypeNotSupportedError.
                                                      nil "Content-Type must be application/json" nil))))

        (and (= :post request-method) (= "/" uri))
        (jsonrpc-handler sys req)

        :else (plain 404 "not found")))))

;; ---------------------------------------------------------------------------
;; Lifecycle (the effect edge; Results out)

(defn stop!
  "Close a server value returned by start!. Idempotent. Returns nil."
  [{:keys [server sys]}]
  (when server (.close ^java.io.Closeable server))
  (doseq [p (:pools @sys)] (.shutdownNow ^ExecutorService p))
  nil)

(defn start!
  "Start the server. OPTS: hive-a2a config keys plus
     :executor  IA2AExecutor (+ IA2ATaskCanceller)
     :store     IA2ATaskReader + IA2ATaskWriter
     :skills    preset / role maps for the card
   Returns Result<{:server :sys :port :url :config}>."
  [{:keys [executor store skills] :as opts}]
  (r/let-ok [config (cfg/validate (cfg/resolve-token (select-keys opts (filter #(= "a2a" (namespace %)) (keys opts)))))]
    (r/try-effect* :a2a/start-failed
      (let [sys    (atom nil)
            server (http/start-server (ring-handler sys config)
                                      {:socket-address (java.net.InetSocketAddress.
                                                        ^String (:a2a/host config) (int (:a2a/port config)))})
            port   (netty/port server)
            url    (cfg/base-url config port)]
        (try
          (reset! sys (build-system {:executor executor :store store
                                     :card-map (card/agent-card config url skills)}))
          {:server server :sys sys :port port :url url :config config}
          (catch Throwable t
            (.close ^java.io.Closeable server)
            (throw t)))))))
