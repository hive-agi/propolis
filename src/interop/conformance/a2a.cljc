(ns interop.conformance.a2a
  "Golden A2A 1.0 vectors as data, plus the pure checker that runs them.

  A vector is
    {:id          \"A2A-PART-002\"            ; stable id
     :tck         \"CORE-SEND-001\"            ; related a2a-tck requirement id, when one exists
     :section     \"4.1.6\"                    ; spec section it pins
     :doc         \"...\"
     :check       :schema | :request | :lifecycle
     ...check-specific input...
     :expect      {:valid? true}  or  {:valid? false :code -32xxx}}

  Checks (all pure, no server needed):
    :schema     {:schema kw :value map}   validate a wire object against lf.a2a.v1/*.
                An invalid object in a request is answered -32602 InvalidParams.
    :request    {:ports #{..} :request jsonrpc-map}  envelope + method routing +
                params schema, as interop.a2a.v1.methods/route decides it.
    :lifecycle  {:op :send-message|:cancel-task :task-state \"TASK_STATE_..\"}
                the state rules of spec 3.1.1 / 3.1.5: no message to and no
                cancel of a terminal task.

  Vectors are the TCK's shared core. A server harness (slice 2) replays the
  :request vectors against a live endpoint and compares error codes."
  (:require [interop.core.jsonrpc :as jsonrpc]
            [interop.a2a.v1.enums :as enums]
            [interop.a2a.v1.errors :as errors]
            [interop.a2a.v1.methods :as methods]
            [interop.a2a.v1.validate :as v]))

(def all-ports #{:IAgentDescriptor :IA2AMessageSender :IA2ATaskReader :IA2ATaskCanceller :IA2AStreamer})

(def ^:private user-msg
  {:messageId "tck-msg-001" :role "ROLE_USER" :parts [{:text "hello"}]})

(def ^:private card
  {:name "Vector Agent"
   :description "Card used by the conformance vectors."
   :supportedInterfaces [{:url "https://agent.example.com/a2a/v1" :protocolBinding "JSONRPC" :protocolVersion "1.0"}]
   :version "0.1.0"
   :capabilities {:streaming true :pushNotifications false}
   :defaultInputModes ["text/plain"]
   :defaultOutputModes ["text/plain"]
   :skills [{:id "echo" :name "Echo" :description "Echoes the input." :tags ["test"]}]})

(def vectors
  [;; --- Part: member presence discriminates (A.2.1), exactly one member
   {:id "A2A-PART-001" :section "4.1.6" :check :schema :schema :lf.a2a.v1/Part
    :doc "A text Part is {text} with no kind discriminator."
    :value {:text "hello" :mediaType "text/plain"}
    :expect {:valid? true}}
   {:id "A2A-PART-002" :section "4.1.6" :check :schema :schema :lf.a2a.v1/Part
    :doc "A Part carrying two oneof members (text and url) is invalid."
    :value {:text "hello" :url "https://example.com/a.txt"}
    :expect {:valid? false :code -32602}}
   {:id "A2A-PART-003" :section "4.1.6" :check :schema :schema :lf.a2a.v1/Part
    :doc "A data Part may hold any JSON value, here an object."
    :value {:data {:temperature 21.5} :mediaType "application/json"}
    :expect {:valid? true}}
   {:id "A2A-PART-004" :section "A.2.1" :check :schema :schema :lf.a2a.v1/Part
    :doc "The 0.3 file Part {kind file, file{uri}} carries no 1.0 member (text|raw|url|data), so it is invalid."
    :value {:kind "file" :file {:uri "https://example.com/a.pdf"}}
    :expect {:valid? false :code -32602}}

   ;; --- Message
   {:id "A2A-MSG-001" :section "4.1.4" :check :schema :schema :lf.a2a.v1/Message
    :doc "Minimal user Message: messageId, role, one part."
    :value user-msg
    :expect {:valid? true}}
   {:id "A2A-MSG-002" :section "4.1.5" :check :schema :schema :lf.a2a.v1/Message
    :doc "The 0.2 lowercase role \"user\" is not a Role value."
    :value (assoc user-msg :role "user")
    :expect {:valid? false :code -32602}}
   {:id "A2A-MSG-003" :section "5.7" :check :schema :schema :lf.a2a.v1/Message
    :doc "parts is REQUIRED repeated, so an empty parts array is invalid."
    :value (assoc user-msg :parts [])
    :expect {:valid? false :code -32602}}

   ;; --- Task / streaming objects
   {:id "A2A-TASK-001" :section "4.1.1" :check :schema :schema :lf.a2a.v1/Task
    :doc "A Task with status{state, timestamp} and history."
    :value {:id "task-1" :contextId "ctx-1"
            :status {:state "TASK_STATE_WORKING" :timestamp "2026-11-21T10:30:00.000Z"}
            :history [user-msg]}
    :expect {:valid? true}}
   {:id "A2A-TASK-002" :section "4.1.3" :check :schema :schema :lf.a2a.v1/Task
    :doc "The 0.2 state spelling \"working\" is not a TaskState."
    :value {:id "task-1" :status {:state "working"}}
    :expect {:valid? false :code -32602}}
   {:id "A2A-STREAM-001" :section "3.2.3" :check :schema :schema :lf.a2a.v1/StreamResponse
    :doc "A StreamResponse carrying a statusUpdate event."
    :value {:statusUpdate {:taskId "task-1" :contextId "ctx-1" :status {:state "TASK_STATE_COMPLETED"}}}
    :expect {:valid? true}}

   ;; --- AgentCard
   {:id "A2A-CARD-001" :tck "CARD-STRUCT-001" :section "4.4.1" :check :schema :schema :lf.a2a.v1/AgentCard
    :doc "A complete 1.0 card validates."
    :value card
    :expect {:valid? true}}
   {:id "A2A-CARD-002" :tck "CARD-STRUCT-001" :section "4.4.5" :check :schema :schema :lf.a2a.v1/AgentCard
    :doc "A skill without the REQUIRED tags is invalid (pre-1.0 cards omit it)."
    :value (assoc card :skills [{:id "echo" :name "Echo" :description "Echoes."}])
    :expect {:valid? false :code -32602}}

   ;; --- Requests: envelope, routing, params
   {:id "A2A-RPC-001" :tck "CORE-SEND-001" :section "9.4.1" :check :request :ports all-ports
    :doc "A well-formed SendMessage request routes to IA2AMessageSender."
    :request (jsonrpc/request 1 "SendMessage" {:message user-msg})
    :expect {:valid? true}}
   {:id "A2A-RPC-002" :tck "JSONRPC-ERR-002" :section "9.5" :check :request :ports all-ports
    :doc "The 0.2 method name tasks/send is MethodNotFound in 1.0."
    :request (jsonrpc/request 2 "tasks/send" {:message user-msg})
    :expect {:valid? false :code -32601}}
   {:id "A2A-RPC-003" :section "9.5" :check :request :ports all-ports
    :doc "GetTask without the REQUIRED id is InvalidParams."
    :request (jsonrpc/request 3 "GetTask" {:historyLength 5})
    :expect {:valid? false :code -32602}}
   {:id "A2A-RPC-004" :section "9.3" :check :request :ports all-ports
    :doc "A request without jsonrpc \"2.0\" is InvalidRequest."
    :request {:id 4 :method "GetTask" :params {:id "task-1"}}
    :expect {:valid? false :code -32600}}
   {:id "A2A-RPC-005" :section "3.1.6" :check :request :ports (disj all-ports :IA2AStreamer)
    :doc "SubscribeToTask on an agent without IA2AStreamer is UnsupportedOperation."
    :request (jsonrpc/request 5 "SubscribeToTask" {:id "task-1"})
    :expect {:valid? false :code -32004}}
   {:id "A2A-RPC-006" :section "3.1.7" :check :request :ports all-ports
    :doc "Push config methods without push support are PushNotificationNotSupported."
    :request (jsonrpc/request 6 "CreateTaskPushNotificationConfig" {:taskId "task-1" :url "https://client.example.com/hook"})
    :expect {:valid? false :code -32003}}

   ;; --- Lifecycle rules
   {:id "A2A-LIFE-001" :section "3.1.1" :check :lifecycle :op :send-message :task-state "TASK_STATE_COMPLETED"
    :doc "A message to a terminal task is UnsupportedOperation."
    :expect {:valid? false :code -32004}}
   {:id "A2A-LIFE-002" :section "3.1.5" :check :lifecycle :op :cancel-task :task-state "TASK_STATE_FAILED"
    :doc "Canceling a terminal task is TaskNotCancelable."
    :expect {:valid? false :code -32002}}
   {:id "A2A-LIFE-003" :section "3.1.1" :check :lifecycle :op :send-message :task-state "TASK_STATE_INPUT_REQUIRED"
    :doc "An interrupted task accepts the follow-up message."
    :expect {:valid? true}}])

;; ---------------------------------------------------------------------------
;; Checker (pure)

(defmulti check
  "vector -> {:valid? bool :code int?} as this package decides it. Open: a new
  check kind adds a defmethod."
  :check)

(defmethod check :schema [{:keys [schema value]}]
  (if (v/valid? schema value)
    {:valid? true}
    {:valid? false :code (get-in errors/all-errors [:jsonrpc/invalid-params :code])}))

(defmethod check :request [{:keys [ports request]}]
  (if-not (= :request (jsonrpc/classify request))
    {:valid? false :code (get-in errors/all-errors [:jsonrpc/invalid-request :code])}
    (let [r (methods/route ports (:method request) (:params request))]
      (if (errors/error? r) {:valid? false :code (:code r)} {:valid? true}))))

(defmethod check :lifecycle [{:keys [op task-state]}]
  (cond
    (not (enums/terminal? task-state)) {:valid? true}
    (= op :send-message) {:valid? false :code (get-in errors/a2a-errors [:a2a/unsupported-operation :code])}
    (= op :cancel-task)  {:valid? false :code (get-in errors/a2a-errors [:a2a/task-not-cancelable :code])}))

(defn run-vector
  "-> {:id :pass? :expected :actual}"
  [vec]
  (let [actual (check vec)
        expected (:expect vec)]
    {:id (:id vec) :pass? (= expected actual) :expected expected :actual actual}))

(defn run-all
  "Run every vector. -> {:pass n :fail n :failures [..]}"
  ([] (run-all vectors))
  ([vs]
   (let [rs (map run-vector vs)
         fails (remove :pass? rs)]
     {:pass (count (filter :pass? rs)) :fail (count fails) :failures (vec fails)})))
