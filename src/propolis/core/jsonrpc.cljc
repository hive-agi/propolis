(ns propolis.core.jsonrpc
  "JSON-RPC 2.0 envelopes (https://www.jsonrpc.org/specification) as malli
  schemas plus pure constructors and a classifier.

  Protocol-neutral: no A2A or ACP name appears here. Works on decoded maps with
  keyword keys; the JSON codec is the caller's adapter."
  (:require [malli.core :as m]))

(def version "2.0")

(def RequestId [:or :string number?])

(def Id
  "Response id: string, number, or null (null is legal only in error responses
  to a request whose id could not be read)."
  [:or :string number? :nil])

(def Params
  "Structured params: by-name (object) or by-position (array)."
  [:or [:map-of :any :any] [:sequential :any]])

(def MethodName
  [:and :string
   [:fn {:error/message "method names beginning with rpc. are reserved"}
    (fn [s] (not (re-find #"^rpc\." s)))]])

(def ErrorObject
  [:map
   [:code :int]
   [:message :string]
   [:data {:optional true} :any]])

(def Request
  [:map
   [:jsonrpc [:= version]]
   [:id RequestId]
   [:method MethodName]
   [:params {:optional true} Params]])

(def Notification
  [:map
   [:jsonrpc [:= version]]
   [:method MethodName]
   [:params {:optional true} Params]
   [:id {:optional true} [:not :any]]])

(def SuccessResponse
  [:map
   [:jsonrpc [:= version]]
   [:id Id]
   [:result :any]
   [:error {:optional true} [:not :any]]])

(def ErrorResponse
  [:map
   [:jsonrpc [:= version]]
   [:id Id]
   [:error ErrorObject]
   [:result {:optional true} [:not :any]]])

(def Response [:or SuccessResponse ErrorResponse])

;; ---------------------------------------------------------------------------
;; Standard error codes (closed set -> data)

(def standard-errors
  "JSON-RPC 2.0 reserved codes. kw -> {:code :message}."
  {:jsonrpc/parse-error      {:code -32700 :message "Parse error"}
   :jsonrpc/invalid-request  {:code -32600 :message "Invalid Request"}
   :jsonrpc/method-not-found {:code -32601 :message "Method not found"}
   :jsonrpc/invalid-params   {:code -32602 :message "Invalid params"}
   :jsonrpc/internal-error   {:code -32603 :message "Internal error"}})

(defn server-error-code?
  "True for the implementation-defined server-error range -32099..-32000."
  [code]
  (and (int? code) (<= -32099 code -32000)))

;; ---------------------------------------------------------------------------
;; Constructors (pure)

(defn request
  ([id method] {:jsonrpc version :id id :method method})
  ([id method params] (assoc (request id method) :params params)))

(defn notification
  ([method] {:jsonrpc version :method method})
  ([method params] (assoc (notification method) :params params)))

(defn result [id value] {:jsonrpc version :id id :result value})

(defn error-object
  ([code message] {:code code :message message})
  ([code message data] (cond-> (error-object code message) (some? data) (assoc :data data))))

(defn error-response
  "id may be nil when the request id was unreadable."
  [id err]
  {:jsonrpc version :id id :error (select-keys err [:code :message :data])})

(defn standard-error
  "kw from `standard-errors` (+ optional data) -> error object."
  ([kw] (standard-error kw nil))
  ([kw data] (let [{:keys [code message]} (standard-errors kw)] (error-object code message data))))

;; ---------------------------------------------------------------------------
;; Classification (pure)

(def ^:private request? (m/validator Request))
(def ^:private notification? (m/validator Notification))
(def ^:private success? (m/validator SuccessResponse))
(def ^:private error? (m/validator ErrorResponse))

(defn classify
  "Decoded message -> :request | :notification | :success | :error | :invalid."
  [msg]
  (cond
    (request? msg)      :request
    (notification? msg) :notification
    (success? msg)      :success
    (error? msg)        :error
    :else               :invalid))
