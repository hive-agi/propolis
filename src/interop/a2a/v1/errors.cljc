(ns interop.a2a.v1.errors
  "The A2A 1.0 error set (spec 3.3.2, 5.4, 9.5) as data: one closed table carrying
  every binding's representation. Error maps are plain data; nothing throws.

  Shape of an error value returned by a port:
    {:interop/error :a2a/task-not-found :code -32001 :message \"..\" :data [..]?}"
  (:require [interop.core.jsonrpc :as jsonrpc]))

(def type-key
  "Key of the ProtoJSON Any discriminator in a detail object. Decoded maps carry
  keyword keys, so this is (keyword \"@type\")."
  (keyword "@type"))

(def error-info-type "type.googleapis.com/google.rpc.ErrorInfo")
(def bad-request-type "type.googleapis.com/google.rpc.BadRequest")
(def error-domain "a2a-protocol.org")

(def a2a-errors
  "kw -> {:name :code :grpc :http :reason :message}. Codes, gRPC and HTTP status
  from spec section 5.4. :reason is the ErrorInfo reason (the error name with the
  Error suffix dropped, UPPER_SNAKE)."
  {:a2a/task-not-found
   {:name "TaskNotFoundError" :code -32001 :grpc "NOT_FOUND" :http 404
    :reason "TASK_NOT_FOUND" :message "Task not found"}
   :a2a/task-not-cancelable
   {:name "TaskNotCancelableError" :code -32002 :grpc "FAILED_PRECONDITION" :http 400
    :reason "TASK_NOT_CANCELABLE" :message "Task cannot be canceled"}
   :a2a/push-notification-not-supported
   {:name "PushNotificationNotSupportedError" :code -32003 :grpc "FAILED_PRECONDITION" :http 400
    :reason "PUSH_NOTIFICATION_NOT_SUPPORTED" :message "Push Notification is not supported"}
   :a2a/unsupported-operation
   {:name "UnsupportedOperationError" :code -32004 :grpc "FAILED_PRECONDITION" :http 400
    :reason "UNSUPPORTED_OPERATION" :message "This operation is not supported"}
   :a2a/content-type-not-supported
   {:name "ContentTypeNotSupportedError" :code -32005 :grpc "INVALID_ARGUMENT" :http 400
    :reason "CONTENT_TYPE_NOT_SUPPORTED" :message "Incompatible content types"}
   :a2a/invalid-agent-response
   {:name "InvalidAgentResponseError" :code -32006 :grpc "INTERNAL" :http 500
    :reason "INVALID_AGENT_RESPONSE" :message "Invalid agent response"}
   :a2a/extended-agent-card-not-configured
   {:name "ExtendedAgentCardNotConfiguredError" :code -32007 :grpc "FAILED_PRECONDITION" :http 400
    :reason "EXTENDED_AGENT_CARD_NOT_CONFIGURED" :message "Extended agent card is not configured"}
   :a2a/extension-support-required
   {:name "ExtensionSupportRequiredError" :code -32008 :grpc "FAILED_PRECONDITION" :http 400
    :reason "EXTENSION_SUPPORT_REQUIRED" :message "A required extension is not supported by the client"}
   :a2a/version-not-supported
   {:name "VersionNotSupportedError" :code -32009 :grpc "FAILED_PRECONDITION" :http 400
    :reason "VERSION_NOT_SUPPORTED" :message "The requested A2A version is not supported"}})

(def standard-errors
  "The JSON-RPC set with the A2A standard messages (spec 9.5). The spec gives no
  gRPC/HTTP mapping for these codes, so none is invented here."
  {:jsonrpc/parse-error      {:name "JSONParseError" :code -32700 :message "Invalid JSON payload"}
   :jsonrpc/invalid-request  {:name "InvalidRequestError" :code -32600 :message "Request payload validation error"}
   :jsonrpc/method-not-found {:name "MethodNotFoundError" :code -32601 :message "Method not found"}
   :jsonrpc/invalid-params   {:name "InvalidParamsError" :code -32602 :message "Invalid parameters"}
   :jsonrpc/internal-error   {:name "InternalError" :code -32603 :message "Internal error"}})

(def all-errors (merge standard-errors a2a-errors))

(def by-code (into {} (map (fn [[k v]] [(:code v) k])) all-errors))

(defn kind-of-code [code] (by-code code))

(defn error-info
  "google.rpc.ErrorInfo detail object for an A2A error kw."
  ([kw] (error-info kw nil))
  ([kw metadata]
   (let [{:keys [reason]} (a2a-errors kw)]
     (cond-> {type-key error-info-type :reason reason :domain error-domain}
       (seq metadata) (assoc :metadata metadata)))))

(defn error
  "kw (+ opts {:message :data :metadata}) -> port error value. A2A errors get
  an ErrorInfo detail in :data, as spec 9.5 recommends."
  ([kw] (error kw {}))
  ([kw {:keys [message data metadata]}]
   (let [e (or (all-errors kw) (throw (ex-info "unknown A2A error kind" {:kind kw})))
         details (cond-> (vec data)
                   (contains? a2a-errors kw) (conj (error-info kw metadata)))]
     (cond-> {:interop/error kw :code (:code e) :message (or message (:message e))}
       (seq details) (assoc :data details)))))

(defn error? [x] (and (map? x) (contains? x :interop/error)))

(defn ->jsonrpc
  "Port error value + request id -> JSON-RPC error response."
  [id err]
  (jsonrpc/error-response id err))

(def ErrorDetail [:map [type-key :string]])

(def JsonRpcErrorObject
  "A2A tightening of the JSON-RPC error object: data, when present, is an array
  of @type detail objects (spec 9.5)."
  [:map
   [:code :int]
   [:message :string]
   [:data {:optional true} [:vector ErrorDetail]]])
