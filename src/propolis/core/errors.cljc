(ns propolis.core.errors
  "Protocol error codes as closed data tables, and the plain-data error value
  that ports return. Nothing here throws.

  Error value shape:
    {:propolis/error :a2a/task-not-found :code -32001 :message \"..\" :data [..]?}

  Sources: A2A 1.0 spec sections 3.3.2, 5.4 and 9.5, cross-checked against the
  a2a-tck ErrorBinding table; ACP v1 schema ErrorCode; MCP schema.ts of each
  dated revision (specification commit 450c575, 2026-12-28)."
  (:require [propolis.core.jsonrpc :as jsonrpc]))

(def jsonrpc-errors
  "JSON-RPC 2.0 reserved codes, shared by A2A and ACP."
  {:jsonrpc/parse-error      {:code -32700 :message "Parse error"}
   :jsonrpc/invalid-request  {:code -32600 :message "Invalid Request"}
   :jsonrpc/method-not-found {:code -32601 :message "Method not found"}
   :jsonrpc/invalid-params   {:code -32602 :message "Invalid params"}
   :jsonrpc/internal-error   {:code -32603 :message "Internal error"}})

(def a2a-errors
  "A2A 1.0 errors. :http and :grpc are the spec 5.4 mapping; :alt-http and
  :alt-grpc are the alternates the a2a-tck also accepts; :reason is the
  google.rpc.ErrorInfo reason (domain a2a-protocol.org)."
  {:a2a/task-not-found
   {:code -32001 :http 404 :grpc "NOT_FOUND" :reason "TASK_NOT_FOUND" :message "Task not found"}
   :a2a/task-not-cancelable
   {:code -32002 :http 400 :alt-http #{409} :grpc "FAILED_PRECONDITION" :reason "TASK_NOT_CANCELABLE" :message "Task cannot be canceled"}
   :a2a/push-notification-not-supported
   {:code -32003 :http 400 :grpc "FAILED_PRECONDITION" :alt-grpc #{"UNIMPLEMENTED"} :reason "PUSH_NOTIFICATION_NOT_SUPPORTED" :message "Push Notification is not supported"}
   :a2a/unsupported-operation
   {:code -32004 :http 400 :grpc "FAILED_PRECONDITION" :reason "UNSUPPORTED_OPERATION" :message "This operation is not supported"}
   :a2a/content-type-not-supported
   {:code -32005 :http 400 :alt-http #{415} :grpc "INVALID_ARGUMENT" :reason "CONTENT_TYPE_NOT_SUPPORTED" :message "Incompatible content types"}
   :a2a/invalid-agent-response
   {:code -32006 :http 500 :alt-http #{502} :grpc "INTERNAL" :reason "INVALID_AGENT_RESPONSE" :message "Invalid agent response"}
   :a2a/extended-agent-card-not-configured
   {:code -32007 :http 400 :grpc "FAILED_PRECONDITION" :reason "EXTENDED_AGENT_CARD_NOT_CONFIGURED" :message "Extended agent card is not configured"}
   :a2a/extension-support-required
   {:code -32008 :http 400 :grpc "FAILED_PRECONDITION" :reason "EXTENSION_SUPPORT_REQUIRED" :message "A required extension is not supported"}
   :a2a/version-not-supported
   {:code -32009 :http 400 :grpc "FAILED_PRECONDITION" :reason "VERSION_NOT_SUPPORTED" :message "The requested A2A version is not supported"}})

(def acp-errors
  "ACP codes beyond the JSON-RPC set. -32022 is of protocol version 2 (a
  prerelease), the others are of version 1."
  {:acp/auth-required      {:code -32000 :message "Authentication required"}
   :acp/resource-not-found {:code -32002 :message "Resource not found"}
   :acp/request-cancelled  {:code -32800 :message "Request cancelled"}
   :acp/unsupported-protocol-version {:code -32022 :message "Unsupported protocol version"}})

(def mcp-errors
  "MCP codes beyond the JSON-RPC set. :revisions is the set of dated revisions
  whose schema defines the code. 2026-07-28 retires -32002 (an unknown
  resource is -32602 there) and -32042; retired codes are never reused.
  -32000 to -32019 is a legacy range: MCP allocates nothing new in it, and
  apart from -32002 a code there has no meaning across implementations. :http
  is the status the Streamable HTTP transport answers the error with."
  {:mcp/resource-not-found
   {:code -32002 :message "Resource not found"
    :revisions #{"2024-11-05" "2025-03-26" "2025-06-18" "2025-11-25"}}
   :mcp/url-elicitation-required
   {:code -32042 :message "URL elicitation required" :revisions #{"2025-11-25"}}
   :mcp/header-mismatch
   {:code -32020 :message "Header mismatch" :http 400 :revisions #{"2026-07-28"}}
   :mcp/missing-required-client-capability
   {:code -32021 :message "Missing required client capability" :http 400 :revisions #{"2026-07-28"}}
   :mcp/unsupported-protocol-version
   {:code -32022 :message "Unsupported protocol version" :http 400 :revisions #{"2026-07-28"}}})

(def error-info-type "type.googleapis.com/google.rpc.ErrorInfo")
(def a2a-error-domain "a2a-protocol.org")
(def type-key "Decoded detail objects carry keyword keys: (keyword \"@type\")." (keyword "@type"))

(def all-errors (merge jsonrpc-errors a2a-errors acp-errors mcp-errors))

(defn code-of [kw] (get-in all-errors [kw :code]))

(defn kind-of
  "(protocol, code) -> error kw; protocol is :a2a, :acp or :mcp. The protocol
  is needed because -32002 means TaskNotCancelable in A2A and ResourceNotFound
  in ACP and in legacy MCP."
  [protocol code]
  (let [table (merge jsonrpc-errors (case protocol :a2a a2a-errors :acp acp-errors :mcp mcp-errors))]
    (some (fn [[k v]] (when (= code (:code v)) k)) table)))

(defn error
  "kw (+ {:message :data :metadata}) -> error value. An A2A error carries a
  google.rpc.ErrorInfo detail in :data (spec 9.5)."
  ([kw] (error kw {}))
  ([kw {:keys [message data metadata]}]
   (let [e (or (all-errors kw) (throw (ex-info "unknown error kind" {:kind kw})))
         info (when-let [r (:reason e)]
                (cond-> {type-key error-info-type :reason r :domain a2a-error-domain}
                  (seq metadata) (assoc :metadata metadata)))
         details (cond-> (vec data) info (conj info))]
     (cond-> {:propolis/error kw :code (:code e) :message (or message (:message e))}
       (seq details) (assoc :data details)))))

(defn error? [x] (and (map? x) (contains? x :propolis/error)))

(defn ->jsonrpc
  "Error value + request id -> JSON-RPC error response."
  [id err]
  (jsonrpc/error-response id err))

(defn ->error-object
  "Error value -> the bare JSON-RPC error object {:code :message :data?}, with
  no :propolis/error key: the twin of ->jsonrpc for callers that build the
  envelope themselves (an SDK error, an ACP response written by hand). :data
  is omitted when nil (JSON-RPC 2.0: it may be omitted), never sent as null."
  [err]
  (cond-> (select-keys err [:code :message])
    (some? (:data err)) (assoc :data (:data err))))
