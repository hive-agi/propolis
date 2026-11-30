(ns propolis.core.lifecycle
  "Work lifecycle as closed data. WorkState is the neutral hub; each vocabulary
  maps to and from it through one table, so RunState <-> WorkState <-> A2A
  TaskState <-> ACP StopReason is a single source.

  Vocabularies:
  - WorkState     neutral keywords, below.
  - A2A TaskState the nine TASK_STATE_* strings of a2a.proto lf.a2a.v1 (v1.0.1).
  - ACP StopReason the five strings of ACP v1 schema StopReason. A StopReason
                  ends a prompt TURN, not a task, so it maps only from terminal
                  or interrupted work, and back only to a terminal state.
  - RunState      a run-control vocabulary as keywords, e.g. the one in
                  hive-spi.agent.run-control (:queued :running :succeeded
                  :failed :cancelled). No dependency: only the keywords.
  - MCP           TaskStatus strings, and the outcome a request's answer can
                  express per dated revision (work-state->mcp-outcome).

  Lossy edges are explicit: where two states share one image, the table says
  so in its docstring.")

;; ---------------------------------------------------------------------------
;; WorkState

(def work-states
  "Every neutral state, in lifecycle order."
  [:submitted :working :input-required :auth-required
   :completed :failed :canceled :rejected])

(def WorkState (into [:enum] work-states))

(def terminal-states #{:completed :failed :canceled :rejected})
(def interrupted-states #{:input-required :auth-required})
(def active-states #{:submitted :working})

(defn terminal? [s] (contains? terminal-states s))
(defn interrupted? [s] (contains? interrupted-states s))
(defn active? [s] (contains? active-states s))

(defn accepts-input?
  "A message may continue work that is not terminal."
  [s]
  (and (contains? (set work-states) s) (not (terminal? s))))

(def cancelable? accepts-input?)

;; ---------------------------------------------------------------------------
;; A2A 1.0 TaskState

(def a2a-task-states
  "lf.a2a.v1.TaskState value names, proto order."
  ["TASK_STATE_UNSPECIFIED" "TASK_STATE_SUBMITTED" "TASK_STATE_WORKING"
   "TASK_STATE_COMPLETED" "TASK_STATE_FAILED" "TASK_STATE_CANCELED"
   "TASK_STATE_INPUT_REQUIRED" "TASK_STATE_REJECTED" "TASK_STATE_AUTH_REQUIRED"])

(def TaskState (into [:enum] a2a-task-states))

(def task-state->work-state
  "Bijective on the eight specified states. UNSPECIFIED has no neutral meaning
  and maps to nil."
  {"TASK_STATE_UNSPECIFIED"    nil
   "TASK_STATE_SUBMITTED"      :submitted
   "TASK_STATE_WORKING"        :working
   "TASK_STATE_COMPLETED"      :completed
   "TASK_STATE_FAILED"         :failed
   "TASK_STATE_CANCELED"       :canceled
   "TASK_STATE_INPUT_REQUIRED" :input-required
   "TASK_STATE_REJECTED"       :rejected
   "TASK_STATE_AUTH_REQUIRED"  :auth-required})

(def work-state->task-state
  (into {} (keep (fn [[k v]] (when v [v k]))) task-state->work-state))

;; ---------------------------------------------------------------------------
;; ACP v1 StopReason

(def acp-stop-reasons ["end_turn" "max_tokens" "max_turn_requests" "refusal" "cancelled"])

(def StopReason (into [:enum] acp-stop-reasons))

(def stop-reason->work-state
  "Where a turn's stop leaves the work. Lossy: end_turn means the agent finished
  its turn, read here as :completed; max_tokens and max_turn_requests are
  budget stops, read as :failed."
  {"end_turn"          :completed
   "max_tokens"        :failed
   "max_turn_requests" :failed
   "refusal"           :rejected
   "cancelled"         :canceled})

(def work-state->stop-reason
  "Which StopReason ends a turn whose work reached this state. Interrupted work
  ends the TURN normally (end_turn): the agent waits for the next prompt.
  Active states have no StopReason (the turn is still running) and map to nil."
  {:completed      "end_turn"
   :input-required "end_turn"
   :auth-required  "end_turn"
   :failed         "max_turn_requests"
   :rejected       "refusal"
   :canceled       "cancelled"})

;; ---------------------------------------------------------------------------
;; RunState (run-control keywords)

(def run-states [:queued :running :succeeded :failed :cancelled])

(def RunState (into [:enum] run-states))

(def run-state->work-state
  {:queued    :submitted
   :running   :working
   :succeeded :completed
   :failed    :failed
   :cancelled :canceled})

(def work-state->run-state
  "Lossy: a run has no interrupted or rejected state. Interrupted work is a
  :running run that waits; rejected work is a :failed run."
  {:submitted      :queued
   :working        :running
   :input-required :running
   :auth-required  :running
   :completed      :succeeded
   :failed         :failed
   :canceled       :cancelled
   :rejected       :failed})

;; ---------------------------------------------------------------------------
;; MCP: task status and what a request's answer can say

(def mcp-task-statuses
  "MCP TaskStatus strings: schema 2025-11-25 TaskStatus, and the Tasks
  extension (io.modelcontextprotocol/tasks) of 2026-07-28."
  ["working" "input_required" "completed" "failed" "cancelled"])

(def McpTaskStatus (into [:enum] mcp-task-statuses))

(def work-state->mcp-task-status
  "Lossy: MCP has no submitted, auth-required or rejected status. Submitted
  work reads as working, auth-required as input_required (the client must act),
  rejected as failed."
  {:submitted      "working"
   :working        "working"
   :input-required "input_required"
   :auth-required  "input_required"
   :completed      "completed"
   :failed         "failed"
   :rejected       "failed"
   :canceled       "cancelled"})

(def mcp-task-status->work-state
  {"working"        :working
   "input_required" :input-required
   "completed"      :completed
   "failed"         :failed
   "cancelled"      :canceled})

(def mcp-outcomes
  "What an MCP request's answer can say about its work:
  :complete       a result (CallToolResult without isError; resultType
                  \"complete\" in 2026-07-28)
  :tool-error     a CallToolResult with isError true
  :input-required 2026-07-28 InputRequiredResult (resultType \"input_required\")
  :task           a task handle: 2025-11-25 CreateTaskResult, or the 2026-07-28
                  Tasks extension (resultType \"task\"), only when tasks are
                  advertised
  :no-response    nothing: a request the client cancelled is not answered
                  (notifications/cancelled)
  :unexpressible  this revision has no way to say it in the answer"
  [:complete :tool-error :input-required :task :no-response :unexpressible])

(defn work-state->mcp-outcome
  "(work-state, revision, tasks?) -> one of mcp-outcomes: how a tools/call
  answer in `revision` reports work in that state. `tasks?` is true when the
  task feature is in force (2025-11-25 tasks capability, or the 2026-07-28
  io.modelcontextprotocol/tasks extension on both sides); it is ignored for
  revisions before 2025-11-25, which have no tasks.

  | work state       | 2024-11-05..2025-06-18 | 2025-11-25          | 2026-07-28                    |
  |------------------|------------------------|---------------------|-------------------------------|
  | completed        | :complete              | :complete           | :complete                     |
  | failed, rejected | :tool-error            | :tool-error         | :tool-error                   |
  | canceled         | :no-response           | :no-response        | :no-response                  |
  | input-required   | :unexpressible         | :task or unexpr.    | :input-required               |
  | auth-required    | :unexpressible         | :task or unexpr.    | :unexpressible (HTTP 401)     |
  | submitted, working | :unexpressible       | :task or unexpr.    | :task or :unexpressible       |

  Lossy: failed and rejected share :tool-error; a still-running call on a
  revision without tasks cannot be reported in the answer at all (a server
  then blocks, or answers :complete with a handle of its own, which MCP does
  not define). The revision is a dated string (propolis.mcp.revisions); an
  unknown one is read by date order."
  [work-state revision tasks?]
  (let [tasks-rev? (and tasks? (>= (compare revision "2025-11-25") 0))
        modern? (>= (compare revision "2026-07-28") 0)]
    (case work-state
      :completed :complete
      (:failed :rejected) :tool-error
      :canceled :no-response
      :input-required (cond modern? :input-required tasks-rev? :task :else :unexpressible)
      :auth-required (if (and tasks-rev? (not modern?)) :task :unexpressible)
      (:submitted :working) (if tasks-rev? :task :unexpressible)
      nil)))

;; ---------------------------------------------------------------------------
;; Composed projections

(defn run-state->task-state [rs] (some-> rs run-state->work-state work-state->task-state))
(defn task-state->run-state [ts] (some-> ts task-state->work-state work-state->run-state))
(defn task-state->stop-reason [ts] (some-> ts task-state->work-state work-state->stop-reason))
(defn stop-reason->task-state [sr] (some-> sr stop-reason->work-state work-state->task-state))
(defn run-state->stop-reason [rs] (some-> rs run-state->work-state work-state->stop-reason))

(defn stop-reason->run-state
  "StopReason -> RunState, through WorkState: the reverse direction of
  run-state->stop-reason. Total over StopReason (nil outside it). Lossy as its
  two tables: max_tokens, max_turn_requests and refusal all read as :failed."
  [sr]
  (some-> sr stop-reason->work-state work-state->run-state))
