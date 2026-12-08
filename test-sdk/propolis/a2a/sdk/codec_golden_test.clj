(ns propolis.a2a.sdk.codec-golden-test
  "Trifectas over propolis.a2a.sdk.codec whose goldens are the JSON-RPC
  ProtoJSON the real a2a-java 1.5.1.Final SDK writes (ProtoUtils$ToProto ->
  JSONRPCUtils, and JsonUtil for the well-known AgentCard). The golden files
  are captured from the SDK on the first run (hive-test auto-seed,
  UPDATE_GOLDEN=true to re-capture after an SDK bump), never hand-written.
  Every case input carries fixed timestamps so the capture is stable."
  (:require [clojure.test :refer [deftest is testing]]
            [hive-test.trifecta :refer [deftrifecta]]
            [malli.generator :as mg]
            [propolis.a2a.sdk.codec :as c]
            [propolis.a2a.sdk.codec-test :as ct])
  (:import (org.a2aproject.sdk.grpc.utils JSONRPCUtils ProtoUtils$FromProto ProtoUtils$ToProto)
           (org.a2aproject.sdk.jsonrpc.common.json JsonUtil)
           (org.a2aproject.sdk.spec AgentCard)))

(defn- send-message-wire
  "The SDK's JSON-RPC SendMessage result frame for a Task or Message record."
  [record]
  (JSONRPCUtils/toJsonRPCResultResponse "1" (ProtoUtils$ToProto/taskOrMessage record)))

(defn- stream-wire
  "The SDK's JSON-RPC SSE StreamResponse frame for a streaming event record."
  [record]
  (JSONRPCUtils/toJsonRPCResultResponse "1" (ProtoUtils$ToProto/streamResponse record)))

(defn- read-send-message [wire] (.getResult (JSONRPCUtils/parseResponseBody wire "SendMessage")))
(defn- read-stream [wire] (ProtoUtils$FromProto/streamingEventKind (JSONRPCUtils/parseResponseEvent wire)))

(defn- gson->edn
  [^com.google.gson.JsonElement e]
  (cond (.isJsonNull e) nil
        (.isJsonObject e) (into (sorted-map) (map (fn [[k v]] [k (gson->edn v)])) (.entrySet (.getAsJsonObject e)))
        (.isJsonArray e) (mapv gson->edn (.getAsJsonArray e))
        :else (let [p (.getAsJsonPrimitive e)]
                (cond (.isBoolean p) (.getAsBoolean p)
                      (.isNumber p) (.getAsDouble p)
                      :else (.getAsString p)))))

(defn wire->edn
  "The SDK's JSON text read by the SDK's own Gson into key-sorted data, so a
  golden does not depend on map iteration order."
  [^String json]
  (gson->edn (com.google.gson.JsonParser/parseString json)))

(def ^:private ts "2026-01-02T03:04:05.006Z")

(def messages
  {"text, user"         {:messageId "m1" :role "ROLE_USER" :parts [{:text "hello"}]}
   "agent, ids, meta"   {:messageId "m2" :contextId "c1" :taskId "t1" :role "ROLE_AGENT"
                         :parts [{:text "hi" :metadata {"k" "v"}}]
                         :metadata {"trace" "x" "n" 2}
                         :extensions ["https://example.com/ext"]
                         :referenceTaskIds ["t0"]}
   "raw part"           {:messageId "m3" :role "ROLE_AGENT"
                         :parts [{:raw "dGNr" :mediaType "text/plain" :filename "output.txt"}]}
   "url part"           {:messageId "m4" :role "ROLE_AGENT"
                         :parts [{:url "https://example.com/output.txt" :mediaType "text/plain" :filename "output.txt"}]}
   "data part"          {:messageId "m5" :role "ROLE_AGENT"
                         :parts [{:data {"key" "value" "count" 42 "nested" {"ok" true "xs" [1 "a" nil]}}}]}
   "several parts"      {:messageId "m6" :role "ROLE_USER"
                         :parts [{:text "a"} {:data ["x" 1.5 false]} {:url "u"}]}})

(def tasks
  {"working"            {:id "t1" :contextId "c1" :status {:state "TASK_STATE_WORKING" :timestamp ts}}
   "completed, artifact" {:id "t2" :contextId "c1"
                          :status {:state "TASK_STATE_COMPLETED" :timestamp ts}
                          :artifacts [{:artifactId "a1" :name "out" :description "the output"
                                       :parts [{:text "done"}] :metadata {"size" 4}}]}
   "input required, history" {:id "t3" :contextId "c2"
                              :status {:state "TASK_STATE_INPUT_REQUIRED" :timestamp ts
                                       :message {:messageId "q" :role "ROLE_AGENT" :parts [{:text "which one?"}]}}
                              :history [{:messageId "h1" :role "ROLE_USER" :parts [{:text "do it"}]}]
                              :metadata {"priority" "high"}}
   "failed"             {:id "t4" :contextId "c3" :status {:state "TASK_STATE_FAILED" :timestamp ts}}
   "cancelled"          {:id "t5" :contextId "c3" :status {:state "TASK_STATE_CANCELED" :timestamp ts}}
   "rejected"           {:id "t6" :contextId "c3" :status {:state "TASK_STATE_REJECTED" :timestamp ts}}
   "auth required"      {:id "t7" :contextId "c3" :status {:state "TASK_STATE_AUTH_REQUIRED" :timestamp ts}}
   "submitted"          {:id "t8" :contextId "c3" :status {:state "TASK_STATE_SUBMITTED" :timestamp ts}}})

(def stream-events
  {"task"            {:task (get tasks "working")}
   "message"         {:message (get messages "text, user")}
   "status update"   {:statusUpdate {:taskId "t1" :contextId "c1"
                                     :status {:state "TASK_STATE_COMPLETED" :timestamp ts}
                                     :metadata {"final" true}}}
   "artifact update" {:artifactUpdate {:taskId "t1" :contextId "c1" :append true :lastChunk false
                                       :artifact {:artifactId "a1" :parts [{:text "chunk"}]}}}})

(def cards
  {"minimal"
   {:name "echo" :description "echoes" :version "1.0.0"
    :supportedInterfaces [{:url "https://agent.example.com/a2a" :protocolBinding "JSONRPC" :protocolVersion "1.0"}]
    :capabilities {:streaming true}
    :defaultInputModes ["text/plain"] :defaultOutputModes ["text/plain"]
    :skills [{:id "echo" :name "Echo" :description "repeats the input" :tags ["demo"]}]}
   "full"
   {:name "hive" :description "a hive agent" :version "0.1.3"
    :supportedInterfaces [{:url "https://agent.example.com/a2a" :protocolBinding "JSONRPC" :protocolVersion "1.0"}
                          {:url "https://agent.example.com/grpc" :protocolBinding "GRPC" :protocolVersion "1.0" :tenant "t"}]
    :provider {:organization "hive-agi" :url "https://github.com/hive-agi"}
    :documentationUrl "https://github.com/hive-agi/propolis"
    :capabilities {:streaming true :pushNotifications false :extendedAgentCard true
                   :extensions [{:uri "https://example.com/ext" :description "an extension" :required false
                                 :params {"level" "strict"}}]}
    :securitySchemes {"bearer" {:httpAuthSecurityScheme {:scheme "Bearer" :bearerFormat "JWT"}}
                      "key" {:apiKeySecurityScheme {:location "header" :name "X-Key"}}}
    :securityRequirements [{:schemes {"bearer" {:list ["read"]}}}]
    :defaultInputModes ["text/plain" "application/json"] :defaultOutputModes ["text/plain"]
    :skills [{:id "run" :name "Run" :description "runs a task" :tags ["hive" "run"]
              :examples ["run the tests"] :inputModes ["text/plain"] :outputModes ["application/json"]}]
    :iconUrl "https://example.com/icon.png"}})

;; ---------------------------------------------------------------------------
;; Encode: map -> SDK record -> the SDK's ProtoJSON

(defn message-wire-text [m] (send-message-wire (c/->message m)))
(defn task-wire-text [t] (send-message-wire (c/->task t)))
(defn stream-event-wire-text [sr] (stream-wire (c/->stream-event sr)))
(defn agent-card-json-text [card] (JsonUtil/toJson (c/->agent-card card)))

(defn message-wire* [m] (wire->edn (message-wire-text m)))
(defn task-wire* [t] (wire->edn (task-wire-text t)))
(defn stream-event-wire* [sr] (wire->edn (stream-event-wire-text sr)))
(defn agent-card-json* [card] (wire->edn (agent-card-json-text card)))

(deftrifecta message-wire propolis.a2a.sdk.codec-golden-test/message-wire*
  {:golden-path "test/golden/a2a-sdk/message-wire.edn"
   :cases messages
   :gen (mg/generator (ct/schema ::ct/message))
   :pred map?
   :num-tests 30
   :mutations [["drops-last-part" (fn [m] (message-wire* (update m :parts (comp vec butlast))))]
               ["drops-metadata" (fn [m] (message-wire* (dissoc m :metadata)))]
               ["role-flipped" (fn [m] (message-wire* (assoc m :role (if (= "ROLE_USER" (:role m)) "ROLE_AGENT" "ROLE_USER"))))]
               ["drops-context" (fn [m] (message-wire* (dissoc m :contextId :taskId)))]]})

(deftrifecta task-wire propolis.a2a.sdk.codec-golden-test/task-wire*
  {:golden-path "test/golden/a2a-sdk/task-wire.edn"
   :cases tasks
   :gen (mg/generator (ct/schema ::ct/task))
   :pred map?
   :num-tests 30
   :mutations [["state-always-working" (fn [t] (task-wire* (assoc-in t [:status :state] "TASK_STATE_WORKING")))]
               ["drops-artifacts" (fn [t] (task-wire* (dissoc t :artifacts)))]
               ["drops-history" (fn [t] (task-wire* (dissoc t :history)))]
               ["drops-status-message" (fn [t] (task-wire* (update t :status dissoc :message)))]]})

(deftrifecta stream-event-wire propolis.a2a.sdk.codec-golden-test/stream-event-wire*
  {:golden-path "test/golden/a2a-sdk/stream-event-wire.edn"
   :cases stream-events
   :gen (mg/generator (ct/schema ::ct/stream))
   :pred map?
   :num-tests 30
   :mutations [["drops-metadata" (fn [sr] (stream-event-wire* (update-vals sr #(dissoc % :metadata))))]
               ["no-append" (fn [sr] (stream-event-wire* (update-vals sr #(dissoc % :append :lastChunk))))]]})

(deftrifecta agent-card-json propolis.a2a.sdk.codec-golden-test/agent-card-json*
  {:golden-path "test/golden/a2a-sdk/agent-card-json.edn"
   :cases cards
   :gen (mg/generator (ct/schema ::ct/card))
   :pred map?
   :num-tests 30
   :mutations [["drops-skill-examples" (fn [card] (agent-card-json* (update card :skills (partial mapv #(dissoc % :examples)))))]
               ["drops-security" (fn [card] (agent-card-json* (dissoc card :securitySchemes :securityRequirements)))]
               ["drops-provider" (fn [card] (agent-card-json* (dissoc card :provider :documentationUrl :iconUrl)))]]})

;; ---------------------------------------------------------------------------
;; Decode: the SDK ProtoJSON -> SDK record -> map

(defn message-decode* [m] (c/message->map (read-send-message (message-wire-text m))))
(defn task-decode* [t] (c/task->map (read-send-message (task-wire-text t))))
(defn stream-event-decode* [sr] (c/stream-event->map (read-stream (stream-event-wire-text sr))))
(defn agent-card-decode* [card] (c/agent-card->map (JsonUtil/fromJson ^String (agent-card-json-text card) AgentCard)))

(deftrifecta message-decode propolis.a2a.sdk.codec-golden-test/message-decode*
  {:golden-path "test/golden/a2a-sdk/message-decode.edn"
   :cases messages
   :mutations [["drops-parts" (fn [m] (dissoc (message-decode* m) :parts))]
               ["drops-metadata" (fn [m] (dissoc (message-decode* m) :metadata))]]})

(deftrifecta task-decode propolis.a2a.sdk.codec-golden-test/task-decode*
  {:golden-path "test/golden/a2a-sdk/task-decode.edn"
   :cases tasks
   :mutations [["drops-status" (fn [t] (dissoc (task-decode* t) :status))]
               ["drops-artifacts" (fn [t] (dissoc (task-decode* t) :artifacts))]]})

(deftrifecta stream-event-decode propolis.a2a.sdk.codec-golden-test/stream-event-decode*
  {:golden-path "test/golden/a2a-sdk/stream-event-decode.edn"
   :cases stream-events
   :mutations [["wrong-kind" (fn [sr] (update-keys (stream-event-decode* sr) (fn [k] (if (= k :task) :message :task))))]]})

(deftrifecta agent-card-decode propolis.a2a.sdk.codec-golden-test/agent-card-decode*
  {:golden-path "test/golden/a2a-sdk/agent-card-decode.edn"
   :cases cards
   :mutations [["drops-capabilities" (fn [card] (dissoc (agent-card-decode* card) :capabilities))]]})

(deftest goldens-decode-to-the-normalised-input
  (testing "every case decodes back to its input up to the documented normalisations"
    (doseq [[k m] messages] (is (= (ct/normalise m) (message-decode* m)) k))
    (doseq [[k t] tasks] (is (= (ct/normalise t) (task-decode* t)) k))
    (doseq [[k sr] stream-events] (is (= (ct/normalise sr) (stream-event-decode* sr)) k))
    (doseq [[k card] cards] (is (= (ct/normalise card) (agent-card-decode* card)) k))))

;; ---------------------------------------------------------------------------
;; Small codecs: enums, timestamps, parts

(defn task-state-round-trip* [s] (c/task-state->str (c/->task-state s)))
(defn role-round-trip* [r] (c/role->str (c/->role r)))
(defn timestamp-round-trip* [s] (c/timestamp->str (c/->timestamp s)))
(defn part-round-trip* [p] (c/part->map (c/->part p)))

(deftrifecta task-state-round-trip propolis.a2a.sdk.codec-golden-test/task-state-round-trip*
  {:golden-path "test/golden/a2a-sdk/task-state.edn"
   :cases (into (sorted-map) (map (juxt identity identity))
                (remove #{"TASK_STATE_UNSPECIFIED"} propolis.core.lifecycle/a2a-task-states))
   :mutations [["always-working" (fn [_] "TASK_STATE_WORKING")]]})

(deftrifecta role-round-trip propolis.a2a.sdk.codec-golden-test/role-round-trip*
  {:golden-path "test/golden/a2a-sdk/role.edn"
   :cases {"user" "ROLE_USER" "agent" "ROLE_AGENT"}
   :mutations [["always-user" (fn [_] "ROLE_USER")]]})

(deftrifecta timestamp-round-trip propolis.a2a.sdk.codec-golden-test/timestamp-round-trip*
  {:golden-path "test/golden/a2a-sdk/timestamp.edn"
   :cases {"utc millis" ts "offset" "2026-01-02T00:04:05.006-03:00" "no millis" "2026-01-02T03:04:05Z"}
   :mutations [["epoch" (fn [_] "1970-01-01T00:00:00Z")]]})

(deftrifecta part-round-trip propolis.a2a.sdk.codec-golden-test/part-round-trip*
  {:golden-path "test/golden/a2a-sdk/part.edn"
   :cases {"text" {:text "t" :metadata {"k" 1}}
           "text with filename (dropped)" {:text "t" :filename "f.txt"}
           "raw" {:raw "dGNr" :mediaType "text/plain" :filename "f.txt"}
           "url" {:url "https://example.com/x" :mediaType "image/png"}
           "data map" {:data {"a" 1 "b" [true nil]}}
           "data string" {:data "s"}}
   :gen (mg/generator (ct/schema ::ct/part))
   :pred map?
   :num-tests 60
   :mutations [["drops-media-type" (fn [p] (dissoc (c/part->map (c/->part p)) :mediaType))]
               ["drops-metadata" (fn [p] (dissoc (c/part->map (c/->part p)) :metadata))]]})

(deftest json-value-round-trip
  (doseq [v [nil "s" true 1.5 [1 "a" nil] {"k" {"n" [false]}}]]
    (is (= (#'ct/json-norm v) (#'ct/json-norm (c/json-value->clj (c/->json-value v)))) (pr-str v))))
