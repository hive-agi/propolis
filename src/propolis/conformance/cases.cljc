(ns propolis.conformance.cases
  "Conformance cases as data. Each case :pins an official TCK requirement id
  (propolis.conformance.catalog), so a failure here and a failure in the
  official kit name the same requirement.

  These are the core-level slice: the facts the shared kernel decides on its
  own (envelopes, error codes, lifecycle rules, content shape, capability
  honesty). Server-harness cases (replaying requests against a live agent)
  come with the SDK adapters.

  Case: {:id \"IC-...\" :pins \"CORE-SEND-002\" :doc \"..\" :check kw ...input...
         :expect value}
  Checks (all pure) are a multimethod on :check; see `check`."
  (:require [propolis.core.jsonrpc :as jsonrpc]
            [propolis.core.errors :as errors]
            [propolis.core.lifecycle :as life]
            [propolis.core.content :as content]))

(def cases
  [;; --- A2A: lifecycle rules (a2a-tck core_operations)
   {:id "IC-A2A-001" :pins "CORE-SEND-002" :check :a2a-send-to-state
    :doc "A message to a terminal task is UnsupportedOperation (-32004)."
    :task-state "TASK_STATE_COMPLETED" :expect -32004}
   {:id "IC-A2A-002" :pins "CORE-SEND-002" :check :a2a-send-to-state
    :doc "An INPUT_REQUIRED task accepts the follow-up message."
    :task-state "TASK_STATE_INPUT_REQUIRED" :expect :ok}
   {:id "IC-A2A-003" :pins "CORE-CANCEL-002" :check :a2a-cancel-state
    :doc "Canceling a terminal task is TaskNotCancelable (-32002)."
    :task-state "TASK_STATE_REJECTED" :expect -32002}
   {:id "IC-A2A-004" :pins "CORE-CANCEL-001" :check :a2a-cancel-state
    :doc "A WORKING task can be canceled."
    :task-state "TASK_STATE_WORKING" :expect :ok}
   {:id "IC-A2A-005" :pins "CORE-STREAM-003" :check :a2a-stream-closes
    :doc "A task stream closes at each terminal state, and only there."
    :expect #{"TASK_STATE_COMPLETED" "TASK_STATE_FAILED" "TASK_STATE_CANCELED" "TASK_STATE_REJECTED"}}

   ;; --- A2A: error bindings (a2a-tck JSONRPC-ERR-*, base.py ErrorBinding)
   {:id "IC-A2A-006" :pins "CORE-GET-002" :check :error-code
    :doc "TaskNotFound is -32001 / HTTP 404 / NOT_FOUND."
    :error :a2a/task-not-found :expect {:code -32001 :http 404 :grpc "NOT_FOUND"}}
   {:id "IC-A2A-007" :pins "JSONRPC-ERR-002" :check :a2a-codes-in-range
    :doc "Every A2A-specific code lies in -32001..-32099."
    :expect true}
   {:id "IC-A2A-008" :pins "JSONRPC-ERR-003" :check :error-info
    :doc "An A2A error carries a google.rpc.ErrorInfo with domain a2a-protocol.org."
    :error :a2a/version-not-supported :expect {:reason "VERSION_NOT_SUPPORTED" :domain "a2a-protocol.org"}}

   ;; --- A2A: data model (a2a-tck data_model)
   {:id "IC-A2A-009" :pins "DM-PART-001" :check :a2a-part
    :doc "A Part with exactly one member projects to a block."
    :part {:text "hello" :mediaType "text/plain"} :expect :text}
   {:id "IC-A2A-010" :pins "DM-PART-001" :check :a2a-part
    :doc "A Part with two members (text and url) is rejected."
    :part {:text "hello" :url "https://example.com/a.txt"} :expect nil}
   {:id "IC-A2A-011" :pins "DM-PART-001" :check :a2a-part
    :doc "The 0.3 {kind file, file{..}} shape has no 1.0 member and is rejected."
    :part {:kind "file" :file {:uri "https://example.com/a.pdf"}} :expect nil}
   {:id "IC-A2A-012" :pins "DM-TASK-002" :check :a2a-task-state
    :doc "The 0.2 spelling \"working\" is not a TaskState."
    :value "working" :expect false}
   {:id "IC-A2A-013" :pins "JSONRPC-FMT-001" :check :jsonrpc-classify
    :doc "A request without jsonrpc \"2.0\" is not a JSON-RPC request."
    :message {:id 1 :method "GetTask" :params {:id "t"}} :expect :invalid}

   ;; --- ACP v1 (acp-tck v1)
   {:id "IC-ACP-001" :pins "ACP-JSONRPC-002" :check :jsonrpc-classify
    :doc "A response carrying both result and error is invalid."
    :message {:jsonrpc "2.0" :id 1 :result {} :error {:code -32603 :message "x"}} :expect :invalid}
   {:id "IC-ACP-002" :pins "ACP-JSONRPC-003" :check :jsonrpc-classify
    :doc "session/cancel is a notification: no id, so no response is due."
    :message {:jsonrpc "2.0" :method "session/cancel" :params {:sessionId "s"}} :expect :notification}
   {:id "IC-ACP-003" :pins "ACP-JSONRPC-004" :check :error-code
    :doc "An unknown method is -32601."
    :error :jsonrpc/method-not-found :expect {:code -32601}}
   {:id "IC-ACP-004" :pins "ACP-CANCEL-001" :check :acp-stop-reason
    :doc "A cancelled turn ends with stopReason cancelled."
    :work-state :canceled :expect "cancelled"}
   {:id "IC-ACP-005" :pins "ACP-PROMPT-001" :check :acp-stop-reasons-defined
    :doc "Every terminal or interrupted work state ends a turn with a defined StopReason."
    :expect true}
   {:id "IC-ACP-006" :pins "ACP-PROMPT-003" :check :acp-content
    :doc "A resource_link block survives the round trip through neutral content."
    :block {:type "resource_link" :uri "file:///tmp/a.txt" :name "a.txt"} :expect true}
   {:id "IC-ACP-007" :pins "ACP-CANCEL-001" :check :error-code
    :doc "A cancelled request (not turn) is -32800."
    :error :acp/request-cancelled :expect {:code -32800}}])

;; ---------------------------------------------------------------------------
;; Checks (pure)

(defmulti check
  "case -> actual value, compared with :expect. Open: a new kind adds a defmethod."
  :check)

(defmethod check :a2a-send-to-state [{:keys [task-state]}]
  (if (life/accepts-input? (life/task-state->work-state task-state))
    :ok
    (errors/code-of :a2a/unsupported-operation)))

(defmethod check :a2a-cancel-state [{:keys [task-state]}]
  (if (life/cancelable? (life/task-state->work-state task-state))
    :ok
    (errors/code-of :a2a/task-not-cancelable)))

(defmethod check :a2a-stream-closes [_]
  (into #{} (filter #(life/terminal? (life/task-state->work-state %))) life/a2a-task-states))

(defmethod check :error-code [{:keys [error expect]}]
  (select-keys (errors/all-errors error) (keys expect)))

(defmethod check :a2a-codes-in-range [_]
  (every? #(<= -32099 (:code %) -32001) (vals errors/a2a-errors)))

(defmethod check :error-info [{:keys [error]}]
  (-> (errors/error error) :data peek (select-keys [:reason :domain])))

(defmethod check :a2a-part [{:keys [part]}]
  (:content/kind (content/a2a-part->block part)))

(defmethod check :a2a-task-state [{:keys [value]}]
  (contains? (set life/a2a-task-states) value))

(defmethod check :jsonrpc-classify [{:keys [message]}]
  (jsonrpc/classify message))

(defmethod check :acp-stop-reason [{:keys [work-state]}]
  (life/work-state->stop-reason work-state))

(defmethod check :acp-stop-reasons-defined [_]
  (every? #(contains? (set life/acp-stop-reasons) (life/work-state->stop-reason %))
          (concat life/terminal-states life/interrupted-states)))

(defmethod check :acp-content [{:keys [block]}]
  (= block (content/->acp-block (content/acp-block->block block))))

(defn run-case [c]
  (let [actual (check c)]
    {:id (:id c) :pins (:pins c) :pass? (= (:expect c) actual) :expected (:expect c) :actual actual}))

(defn run-all
  ([] (run-all cases))
  ([cs]
   (let [rs (mapv run-case cs)]
     {:pass (count (filter :pass? rs)) :fail (count (remove :pass? rs))
      :failures (filterv (complement :pass?) rs)})))
