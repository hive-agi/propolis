(ns propolis.a2a.sdk.adapter
  "Thin reify adapters from the propolis.a2a.v1 ports to a2a-java 1.5.1.Final
  server interfaces. One layer above propolis.a2a.sdk.codec; no hive deps.

  - `agent-executor`: IA2AExecutor (+ optional IA2ATaskCanceller) -> AgentExecutor
  - `task-store`: IA2ATaskReader + IA2ATaskWriter -> TaskStore

  Ports return plain data or an propolis.core.errors value. The SDK signals
  errors by throwing A2AError, so this is the edge where an error value
  becomes the matching SDK exception (`->a2a-error`). Nothing else throws."
  (:require [propolis.a2a.sdk.codec :as codec]
            [propolis.a2a.v1.ports :as ports]
            [propolis.core.errors :as errors]
            [propolis.core.lifecycle :as life])
  (:import (java.util ArrayList List)
           (org.a2aproject.sdk.jsonrpc.common.wrappers ListTasksResult)
           (org.a2aproject.sdk.server ServerCallContext)
           (org.a2aproject.sdk.server.agentexecution AgentExecutor RequestContext)
           (org.a2aproject.sdk.server.tasks AgentEmitter TaskStateProvider TaskStore)
           (org.a2aproject.sdk.spec A2AError ContentTypeNotSupportedError
                                    ExtendedAgentCardNotConfiguredError ExtensionSupportRequiredError
                                    InvalidAgentResponseError InvalidParamsError
                                    InvalidRequestError ListTasksParams MessageSendConfiguration
                                    MethodNotFoundError PushNotificationNotSupportedError
                                    Task TaskNotCancelableError TaskNotFoundError
                                    UnsupportedOperationError VersionNotSupportedError)))

(set! *warn-on-reflection* true)

;; ---------------------------------------------------------------------------
;; Error values -> SDK exceptions (the only place they cross)

(def ^:private sdk-errors
  {:a2a/task-not-found                   (fn [m _] (TaskNotFoundError. m nil))
   :a2a/task-not-cancelable              (fn [m c] (TaskNotCancelableError. (int c) m nil))
   :a2a/push-notification-not-supported  (fn [m c] (PushNotificationNotSupportedError. (int c) m nil))
   :a2a/unsupported-operation            (fn [m c] (UnsupportedOperationError. (int c) m nil))
   :a2a/content-type-not-supported       (fn [m c] (ContentTypeNotSupportedError. (int c) m nil))
   :a2a/invalid-agent-response           (fn [m c] (InvalidAgentResponseError. (int c) m nil))
   :a2a/extended-agent-card-not-configured (fn [m c] (ExtendedAgentCardNotConfiguredError. (int c) m nil))
   :a2a/extension-support-required       (fn [m c] (ExtensionSupportRequiredError. (int c) m nil))
   :a2a/version-not-supported            (fn [m c] (VersionNotSupportedError. (int c) m nil))
   :jsonrpc/invalid-request              (fn [m c] (InvalidRequestError. (int c) m nil))
   :jsonrpc/method-not-found             (fn [m c] (MethodNotFoundError. (int c) m nil))
   :jsonrpc/invalid-params               (fn [m c] (InvalidParamsError. (int c) m nil))
   :jsonrpc/internal-error               (fn [m c] (org.a2aproject.sdk.spec.InternalError. (int c) ^String m nil))})

(defn ->a2a-error
  "propolis.core.errors value -> the matching a2a-java A2AError subclass. An
  unknown kind keeps its code on a plain A2AError."
  ^A2AError [{kind :propolis/error :keys [code message]}]
  (if-let [f (sdk-errors kind)]
    (f message code)
    (A2AError. (int (or code -32603)) ^String message nil)))

(defn- ok-or-throw [x]
  (if (errors/error? x) (throw (->a2a-error x)) x))

;; ---------------------------------------------------------------------------
;; AgentExecutor <- IA2AExecutor

(defn request-context->map
  "RequestContext -> the ctx map IA2AExecutor/execute receives."
  [^RequestContext rc]
  (let [^MessageSendConfiguration cfg (.getConfiguration rc)]
    (cond-> {:taskId (.getTaskId rc) :contextId (.getContextId rc)}
      (.getMessage rc) (assoc :message (codec/message->map (.getMessage rc)))
      (.getTask rc) (assoc :task (codec/task->map (.getTask rc)))
      (seq (.getMetadata rc)) (assoc :metadata (codec/json-value->clj (.getMetadata rc)))
      cfg (assoc :configuration
                 (cond-> {}
                   (seq (.acceptedOutputModes cfg)) (assoc :acceptedOutputModes (vec (.acceptedOutputModes cfg)))
                   (.historyLength cfg) (assoc :historyLength (.historyLength cfg))
                   (.returnImmediately cfg) (assoc :returnImmediately (.returnImmediately cfg)))))))

(defn- emit-fn
  "StreamResponse map -> the AgentEmitter call that carries it. The emitter
  fills taskId and contextId and tracks the terminal state."
  [^AgentEmitter e]
  (fn [sr]
    (cond
      (:message sr) (.sendMessage e (codec/->message (:message sr)))
      (:statusUpdate sr) (let [s (get-in sr [:statusUpdate :status])]
                           (.updateStatus e (codec/->task-state (:state s))
                                          (some-> (:message s) codec/->message)))
      (:artifactUpdate sr) (let [{:keys [artifact append lastChunk]} (:artifactUpdate sr)
                                 a (codec/->artifact artifact)]
                             (.addArtifact e (.parts a) (.artifactId a) (.name a) (.metadata a)
                                           (some-> append boolean) (some-> lastChunk boolean)))
      (:task sr) (.addTask e (codec/->task (:task sr)))
      :else (throw (InvalidAgentResponseError. (int -32006) (str "not a StreamResponse: " (pr-str sr)) nil)))
    nil))

(defn agent-executor
  "IA2AExecutor impl -> a2a-java AgentExecutor. Cancel goes to
  IA2ATaskCanceller/cancel-task when `impl` satisfies it (then the emitter
  moves the task to CANCELED); otherwise it is UnsupportedOperation."
  ^AgentExecutor [impl]
  (reify AgentExecutor
    (execute [_ rc e]
      (ok-or-throw (ports/execute impl (request-context->map rc) (emit-fn e)))
      nil)
    (cancel [_ rc e]
      (if (satisfies? ports/IA2ATaskCanceller impl)
        (do (ok-or-throw (ports/cancel-task impl {:id (.getTaskId ^RequestContext rc)}))
            (.cancel ^AgentEmitter e))
        (throw (UnsupportedOperationError.))))))

;; ---------------------------------------------------------------------------
;; TaskStore <- IA2ATaskReader + IA2ATaskWriter

(defn list-params->map
  "ListTasksParams -> ListTasksRequest map."
  [^ListTasksParams p]
  (cond-> {}
    (.contextId p) (assoc :contextId (.contextId p))
    (.status p) (assoc :status (codec/task-state->str (.status p)))
    (.pageSize p) (assoc :pageSize (.pageSize p))
    (.pageToken p) (assoc :pageToken (.pageToken p))
    (.historyLength p) (assoc :historyLength (.historyLength p))
    (.statusTimestampAfter p) (assoc :statusTimestampAfter (str (.statusTimestampAfter p)))
    (some? (.includeArtifacts p)) (assoc :includeArtifacts (.includeArtifacts p))
    (.tenant p) (assoc :tenant (.tenant p))))

(defn ->list-tasks-result
  "ListTasksResponse map -> the SDK ListTasksResult."
  ^ListTasksResult [{:keys [tasks totalSize pageSize nextPageToken]}]
  (ListTasksResult. (ArrayList. ^java.util.Collection (mapv codec/->task tasks))
                    (int (or totalSize (count tasks)))
                    (int (or pageSize (count tasks)))
                    ^String (or nextPageToken "")))

(defn task-store
  "IA2ATaskReader `reader` + IA2ATaskWriter `writer` (often one value) ->
  a2a-java TaskStore, also a TaskStateProvider (InMemoryQueueManager needs
  one; active = known and not terminal, finalized = known and terminal). get of
  an unknown id answers nil, as the SDK expects."
  (^TaskStore [impl] (task-store impl impl))
  (^TaskStore [reader writer]
   (let [lookup (fn [id]
                  (let [r (ports/get-task reader {:id id})]
                    (cond
                      (and (errors/error? r) (= :a2a/task-not-found (:propolis/error r))) nil
                      (errors/error? r) (throw (->a2a-error r))
                      :else r)))
         final? (fn [t] (life/terminal? (life/task-state->work-state (get-in t [:status :state]))))]
     (reify
       TaskStateProvider
       (isTaskActive [_ id] (boolean (some-> (lookup id) final? not)))
       (isTaskFinalized [_ id] (boolean (some-> (lookup id) final?)))
       TaskStore
       (save [_ task _replicated?]
         (ok-or-throw (ports/save-task writer (codec/task->map task)))
         nil)
       (get [_ id] (some-> (lookup id) codec/->task))
       (delete [_ id]
         (ok-or-throw (ports/delete-task writer {:id id}))
         nil)
       (list [_ params _ctx]
         (->list-tasks-result (ok-or-throw (ports/list-tasks reader (list-params->map params)))))))))
