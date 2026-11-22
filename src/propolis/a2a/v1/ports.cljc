(ns propolis.a2a.v1.ports
  "Role-sized A2A 1.0 ports (std01 section 3.4). One protocol per capability.
  The card's capability flags derive from them: streaming from IA2AStreamer,
  pushNotifications from IA2APushConfigs, extendedAgentCard from IA2AExtendedCard.

  Contract for every method:
  - `req` is a decoded request map with the wire's camelCase keyword keys,
    shaped like the named lf.a2a.v1 request message.
  - The return is plain data: the response map, or an error value from
    propolis.core.errors/error (:a2a/task-not-found ...). Nothing throws.
  - No transport: `emit!` is a plain function of one StreamResponse map.

  This ns ships no implementations; the SDK adapters (later) and hive-a2a do.")

;; ---------------------------------------------------------------------------
;; Server side: what an A2A agent implements

(defprotocol IA2AMessageSender
  "SendMessage (spec 3.1.1; a2a-tck CORE-SEND-*)."
  (send-message [this req]
    "req: SendMessageRequest. Return a SendMessageResponse ({:task Task} or
    {:message Message}) or an error: TaskNotFound for an unknown message.taskId,
    UnsupportedOperation when that task is terminal, ContentTypeNotSupported for
    a part media type the agent refuses."))

(defprotocol IA2AStreamer
  "SendStreamingMessage and SubscribeToTask (spec 3.1.2, 3.1.6; CORE-STREAM-*,
  STREAM-SUB-*)."
  (send-streaming [this req emit!]
    "req: SendMessageRequest. Call (emit! stream-response) per StreamResponse:
    exactly one {:message ..}, or a {:task ..} followed by statusUpdate /
    artifactUpdate events, closing at a terminal state. Return a stop handle
    or an error value.")
  (subscribe-task [this req emit!]
    "req: SubscribeToTaskRequest. The first event is the Task. Return a handle,
    TaskNotFound, or UnsupportedOperation when the task is already terminal."))

(defprotocol IA2ATaskReader
  "GetTask and ListTasks (spec 3.1.3, 3.1.4; CORE-GET-*, CORE-LIST-*)."
  (get-task [this req]
    "req: GetTaskRequest. Return the Task, history trimmed to historyLength,
    or TaskNotFound. Never fabricate a task for an unknown id.")
  (list-tasks [this req]
    "req: ListTasksRequest. Return a ListTasksResponse; nextPageToken is always
    present and \"\" on the last page."))

(defprotocol IA2ATaskCanceller
  "CancelTask (spec 3.1.5; CORE-CANCEL-*)."
  (cancel-task [this req]
    "req: CancelTaskRequest. Return the Task moving to TASK_STATE_CANCELED,
    TaskNotFound, or TaskNotCancelable for a terminal task. Cancels the task;
    never tears down the agent."))

(defprotocol IA2AExecutor
  "The agent's work loop in the shape an SDK request handler drives it (plan
  interop-03 s2: AgentExecutor <- IA2AExecutor). The handler owns ids, the task
  store and the event queue; the executor does the work and emits."
  (execute [this ctx emit!]
    "ctx: {:taskId :contextId :message Message :task Task? :configuration
    SendMessageConfiguration? :metadata?}; the handler has assigned the ids.
    Call (emit! stream-response) per StreamResponse: {:message ..} for a direct
    reply, or {:statusUpdate ..} and {:artifactUpdate ..} for task work, where
    taskId and contextId may be left out (they default to ctx's). Return nil
    or an error value (UnsupportedOperation, ContentTypeNotSupported ...).
    Cancelling is IA2ATaskCanceller."))

(defprotocol IA2ATaskWriter
  "Task persistence a request handler needs besides IA2ATaskReader (a2a-java
  TaskStore save and delete). Together the two are the task-store role."
  (save-task [this task]
    "task: Task. Upsert by :id. Return nil or an error value.")
  (delete-task [this req]
    "req: {:id task-id}. Idempotent; return nil or an error value."))

(defprotocol IA2APushConfigs
  "Push notification config CRUD (spec 3.1.7-3.1.10; PUSH-*)."
  (create-push-config [this cfg] "cfg: TaskPushNotificationConfig. Return the stored config.")
  (get-push-config [this req] "req: GetTaskPushNotificationConfigRequest. Return the config or an error.")
  (list-push-configs [this req] "req: ListTaskPushNotificationConfigsRequest. Return the response map.")
  (delete-push-config [this req] "req: DeleteTaskPushNotificationConfigRequest. Idempotent; return {}."))

(defprotocol IA2AExtendedCard
  "GetExtendedAgentCard (spec 3.1.11)."
  (extended-card [this auth-ctx]
    "Return the extended AgentCard for an authenticated caller, or
    ExtendedAgentCardNotConfigured."))

;; ---------------------------------------------------------------------------
;; Client side: what hive uses to talk to a foreign agent

(defprotocol IA2ARemote
  "A foreign A2A agent, reached over one of its supportedInterfaces."
  (fetch-card [this url] "Return the AgentCard at `url` (a well-known card URL) or an error value.")
  (call [this iface op req] "Unary call of `op` (e.g. \"SendMessage\") on AgentInterface `iface`. Return the response or an error value.")
  (stream [this iface op req emit!] "Streaming call; emit! receives each StreamResponse. Return a stop handle or an error value."))

(defprotocol IA2APushReceiver
  "Webhook sink for push notifications."
  (on-push [this stream-response] "Receive one StreamResponse delivered to a webhook. Return nil or an error value."))
