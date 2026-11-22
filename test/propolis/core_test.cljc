(ns propolis.core-test
  (:require [clojure.test :refer [deftest is testing]]
            [malli.core :as m]
            [propolis.core.jsonrpc :as rpc]
            [propolis.core.errors :as errors]
            [propolis.core.lifecycle :as life]
            [propolis.core.content :as content]
            [propolis.core.ports]
            [propolis.a2a.v1.ports :as a2a]
            [propolis.acp.v1.ports :as acp]
            [propolis.capability :as cap]))

(deftest jsonrpc-envelopes
  (is (= :request (rpc/classify (rpc/request 1 "SendMessage" {:message {}}))))
  (is (= :request (rpc/classify (rpc/request "a" "session/new" {:cwd "/" :mcpServers []}))))
  (is (= :notification (rpc/classify (rpc/notification "session/update" {}))))
  (is (= :success (rpc/classify (rpc/result 1 {}))))
  (is (= :error (rpc/classify (rpc/error-response nil (rpc/standard-error :jsonrpc/parse-error)))))
  (is (= :invalid (rpc/classify {:jsonrpc "2.0" :id 1 :method "rpc.discover"})) "rpc.* is reserved")
  (is (rpc/server-error-code? -32001))
  (is (not (rpc/server-error-code? -32601))))

(deftest error-tables
  (is (= (range -32001 -32010 -1) (sort > (map :code (vals errors/a2a-errors)))))
  (testing "-32002 differs by protocol"
    (is (= :a2a/task-not-cancelable (errors/kind-of :a2a -32002)))
    (is (= :acp/resource-not-found (errors/kind-of :acp -32002))))
  (let [e (errors/error :a2a/task-not-found {:metadata {:taskId "t"}})]
    (is (errors/error? e))
    (is (= -32001 (:code e)))
    (is (= "TASK_NOT_FOUND" (get-in e [:data 0 :reason])))
    (is (m/validate rpc/ErrorResponse (errors/->jsonrpc 7 e))))
  (is (nil? (:data (errors/error :jsonrpc/invalid-params))) "no ErrorInfo on a JSON-RPC standard error"))

(deftest lifecycle-tables
  (is (= 8 (count life/work-states)))
  (testing "A2A TaskState <-> WorkState is a bijection on the 8 specified states"
    (doseq [s (rest life/a2a-task-states)]
      (is (= s (life/work-state->task-state (life/task-state->work-state s))))))
  (testing "RunState round-trips through WorkState"
    (doseq [r life/run-states]
      (is (= r (life/work-state->run-state (life/run-state->work-state r))))))
  (testing "every table's domain and range are in their enums"
    (is (every? #(m/validate life/WorkState %) (vals life/run-state->work-state)))
    (is (every? #(m/validate life/WorkState %) (vals life/stop-reason->work-state)))
    (is (every? #(m/validate life/StopReason %) (vals life/work-state->stop-reason)))
    (is (every? #(m/validate life/RunState %) (vals life/work-state->run-state))))
  (testing "a StopReason never maps to active work"
    (is (not-any? life/active? (vals life/stop-reason->work-state)))
    (is (not-any? life/active-states (keys life/work-state->stop-reason))))
  (testing "composed projections"
    (is (= "TASK_STATE_CANCELED" (life/run-state->task-state :cancelled)))
    (is (= :running (life/task-state->run-state "TASK_STATE_INPUT_REQUIRED")))
    (is (= "cancelled" (life/run-state->stop-reason :cancelled)))
    (is (= "TASK_STATE_COMPLETED" (life/stop-reason->task-state "end_turn")))
    (is (nil? (life/run-state->stop-reason :running)) "a running turn has no StopReason")))

(deftest content-projection
  (is (m/validate content/ContentBlock (content/text "hi")))
  (testing "A2A Part round trip"
    (doseq [b [(content/text "hi")
               (content/data {:a 1})
               (content/file-uri "https://x/a.pdf" "application/pdf")
               (assoc (content/file-bytes "aGk=" "text/plain") :filename "a.txt")]]
      (is (= b (content/a2a-part->block (content/->a2a-part b))) (pr-str b))))
  (is (nil? (content/a2a-part->block {})) "no member")
  (is (nil? (content/a2a-part->block {:text "a" :data 1})) "two members")
  (testing "ACP ContentBlock round trip"
    (doseq [c [{:type "text" :text "hi"}
               {:type "image" :data "aGk=" :mimeType "image/png"}
               {:type "resource_link" :uri "file:///a" :name "a"}]]
      (is (= c (content/->acp-block (content/acp-block->block c))))))
  (is (= {:propolis/unsupported :data} (content/->acp-block (content/data 1)))
      "ACP has no data block: say so, never drop silently"))

(defrecord Reader [] a2a/IA2ATaskReader (get-task [_ _] nil) (list-tasks [_ _] nil))
(defrecord Streamer [] a2a/IA2AStreamer (send-streaming [_ _ _] nil) (subscribe-task [_ _ _] nil))
(defrecord Restorer [] acp/IAcpSessionRestore (load-session [_ _ _] nil) (resume-session [_ _] nil))

(deftest capabilities-derive-from-ports
  (is (= {:streaming false :pushNotifications false :extendedAgentCard false} (cap/a2a-capabilities (->Reader))))
  (is (true? (:streaming (cap/a2a-capabilities (->Streamer)))))
  (is (not (cap/a2a-honest? (->Reader) {:streaming true})) "streaming claimed without IA2AStreamer")
  (is (cap/a2a-honest? (->Streamer) {:streaming true}))
  (is (true? (:loadSession (cap/acp-agent-capabilities (->Restorer)))))
  (is (false? (:loadSession (cap/acp-agent-capabilities (->Reader))))))

(deftest ports-are-protocols
  (doseq [p [propolis.core.ports/IAgentDescriptor propolis.core.ports/IContentCodec
             a2a/IA2AMessageSender a2a/IA2AStreamer a2a/IA2ATaskReader a2a/IA2ATaskCanceller
             a2a/IA2APushConfigs a2a/IA2AExtendedCard a2a/IA2ARemote a2a/IA2APushReceiver
             acp/IAcpInitializer acp/IAcpSessions acp/IAcpSessionRestore acp/IAcpSessionCatalog
             acp/IAcpPrompter acp/IAcpConfigurable acp/IAcpAuthenticator acp/IAcpPermissionGate
             acp/IAcpFileSystem acp/IAcpTerminals acp/IAcpElicitor]]
    (is (and (map? p) (:on p) (seq (:sigs p))) (str (:on p)))
    (is (every? :doc (vals (:sigs p))) (str (:on p) " documents every method"))))
