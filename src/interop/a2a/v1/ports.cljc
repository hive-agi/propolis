(ns interop.a2a.v1.ports
  "Role-sized A2A 1.0 server ports (ISP). One protocol per capability, so an
  implementation holds only the ports it serves and the card flags are derived
  from what it satisfies (interop.a2a.v1.card/capabilities).

  Contract for every method:
  - `req` is a decoded request map that validates against the named
    lf.a2a.v1 request schema (camelCase keyword keys).
  - The return is plain data: the response value, or an error map built with
    interop.a2a.v1.errors/error. No exceptions and no Result type cross this seam.
  - No transport: `emit!` is a plain function of one StreamResponse map.

  This ns ships no implementations.")

(defprotocol IAgentDescriptor
  "Who the agent is and how it is reached."
  (descriptor [this]
    "Return the public AgentCard map (lf.a2a.v1/AgentCard), served at
    /.well-known/agent-card.json. Capability flags in it should come from
    interop.a2a.v1.card/capabilities so they never claim an unimplemented port."))

(defprotocol IA2AMessageSender
  "SendMessage (spec 3.1.1)."
  (send-message [this req]
    "req: lf.a2a.v1/SendMessageRequest. Return a lf.a2a.v1/SendMessageResponse
    ({:task Task} or {:message Message}), or an error: TaskNotFound for an
    unknown message.taskId, UnsupportedOperation when that task is terminal,
    ContentTypeNotSupported for a part media type the agent refuses."))

(defprotocol IA2ATaskReader
  "GetTask and ListTasks (spec 3.1.3, 3.1.4)."
  (get-task [this req]
    "req: lf.a2a.v1/GetTaskRequest. Return the lf.a2a.v1/Task, trimmed to
    historyLength when set, or TaskNotFound. Never fabricate a task for an
    unknown id.")
  (list-tasks [this req]
    "req: lf.a2a.v1/ListTasksRequest. Return a lf.a2a.v1/ListTasksResponse;
    nextPageToken is \"\" on the last page."))

(defprotocol IA2ATaskCanceller
  "CancelTask (spec 3.1.5)."
  (cancel-task [this req]
    "req: lf.a2a.v1/CancelTaskRequest. Return the Task in (or moving to)
    TASK_STATE_CANCELED, TaskNotFound, or TaskNotCancelable for a terminal task.
    Cancels the task; it does not tear down the agent."))

(defprotocol IA2AStreamer
  "SendStreamingMessage and SubscribeToTask (spec 3.1.2, 3.1.6). Satisfying it
  is what makes capabilities.streaming true."
  (send-streaming [this req emit!]
    "req: lf.a2a.v1/SendMessageRequest. Call (emit! stream-response) for each
    lf.a2a.v1/StreamResponse: either exactly one {:message ..}, or a {:task ..}
    followed by statusUpdate/artifactUpdate events, ending at a terminal state.
    Return a handle the adapter may use to stop the stream, or an error map.")
  (subscribe-task [this req emit!]
    "req: lf.a2a.v1/SubscribeToTaskRequest. Stream updates of a non-terminal
    task through emit!. Return a handle, TaskNotFound, or UnsupportedOperation
    when the task is already terminal."))
