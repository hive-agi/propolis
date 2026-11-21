(ns interop.contracts-test
  "Unit tests for the hand-written nses over the generated schema."
  (:require [clojure.test :refer [deftest is testing]]
            [malli.core :as m]
            [interop.core.jsonrpc :as rpc]
            [interop.core.lifecycle :as life]
            [interop.core.content :as content]
            [interop.a2a.v1.schema :as schema]
            [interop.a2a.v1.enums :as enums]
            [interop.a2a.v1.errors :as errors]
            [interop.a2a.v1.methods :as methods]
            [interop.a2a.v1.ports :as ports]
            [interop.a2a.v1.card :as card]
            [interop.a2a.v1.validate :as v]))

(deftest jsonrpc-envelopes
  (is (= :request (rpc/classify (rpc/request 1 "GetTask" {:id "t"}))))
  (is (= :notification (rpc/classify (rpc/notification "x/y"))))
  (is (= :success (rpc/classify (rpc/result 1 {:ok true}))))
  (is (= :error (rpc/classify (rpc/error-response nil (rpc/standard-error :jsonrpc/parse-error)))))
  (is (= :invalid (rpc/classify {:jsonrpc "2.0" :id 1 :method "rpc.discover"})) "rpc.* is reserved")
  (is (= :invalid (rpc/classify {:jsonrpc "1.0" :id 1 :method "a"})))
  (is (rpc/server-error-code? -32001))
  (is (not (rpc/server-error-code? -32601))))

(deftest lifecycle-is-closed-data
  (is (= 8 (count life/work-states)))
  (is (every? life/terminal? [:completed :failed :canceled :rejected]))
  (is (every? life/interrupted? [:input-required :auth-required]))
  (is (life/cancelable? :working))
  (is (not (life/cancelable? :completed))))

(deftest content-blocks
  (is (m/validate content/ContentBlock (content/text "hi")))
  (is (m/validate content/ContentBlock (content/file-uri "https://x/a.pdf" "application/pdf")))
  (is (not (m/validate content/ContentBlock {:content/kind :text})))
  (is (= "hi" (content/block->text (content/text "hi")))))

(deftest enums-come-from-the-proto
  (is (= 9 (count enums/task-states)))
  (is (= ["ROLE_UNSPECIFIED" "ROLE_USER" "ROLE_AGENT"] enums/roles))
  (is (every? (set enums/task-states) (concat enums/terminal-task-states enums/interrupted-task-states)))
  (testing "every TaskState but UNSPECIFIED projects onto a WorkState and back"
    (doseq [s (remove #{"TASK_STATE_UNSPECIFIED"} enums/task-states)]
      (is (= s (enums/work-state->task-state (enums/task-state->work-state s))))
      (is (= (enums/terminal? s) (life/terminal? (enums/task-state->work-state s)))))))

(deftest error-table
  (is (= (range -32001 -32010 -1) (sort > (map :code (vals errors/a2a-errors)))))
  (is (= :a2a/task-not-found (errors/kind-of-code -32001)))
  (let [e (errors/error :a2a/task-not-found {:metadata {:taskId "t"}})]
    (is (errors/error? e))
    (is (= -32001 (:code e)))
    (is (= "TASK_NOT_FOUND" (get-in e [:data 0 :reason])))
    (is (m/validate errors/JsonRpcErrorObject (:error (errors/->jsonrpc 7 e))))))

(deftest method-table-matches-the-proto-service
  (is (= 11 (count methods/methods)))
  (is (= (set (map :name (:rpcs schema/service))) (set (keys methods/by-jsonrpc))))
  (is (every? :port (vals methods/methods)) "every op names the port that serves it")
  (is (= [[:post "/message:send"] [:post "/{tenant}/message:send"]] (:rest (methods/methods :send-message))))
  (is (:streaming? (methods/methods :subscribe-to-task))))

(deftest generated-schemas-compile
  (doseq [k (keys schema/registry)]
    (is (some? (v/schema k)) (str k))))

(defrecord Reader [] ports/IA2ATaskReader (get-task [_ _] nil) (list-tasks [_ _] nil))
(defrecord Streamer [] ports/IA2AStreamer (send-streaming [_ _ _] nil) (subscribe-task [_ _ _] nil))

(deftest card-flags-derive-from-ports
  (let [opts {:name "n" :description "d" :version "0.1.0"
              :interfaces [(card/interface "https://agent.example.com/a2a")]
              :skills [{:id "s" :name "S" :description "d" :tags ["t"]}]}
        c1 (card/card (->Reader) opts)
        c2 (card/card (->Streamer) opts)]
    (is (nil? (card/explain c1)))
    (is (false? (get-in c1 [:capabilities :streaming])))
    (is (true? (get-in c2 [:capabilities :streaming])))
    (is (card/honest? (->Reader) c1))
    (is (not (card/honest? (->Reader) c2)) "a card claiming streaming without IA2AStreamer is dishonest")
    (is (= #{:IA2ATaskReader} (card/implemented-ports (->Reader))))
    (is (= "/.well-known/agent-card.json" card/well-known-path))))
