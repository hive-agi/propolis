(ns propolis.mcp.requests
  "Pure constructors for the JSON-RPC requests and the notification an MCP
  client sends, shaped for one revision. On a legacy revision params are
  plain. On 2026-07-28 every request carries params._meta
  io.modelcontextprotocol/protocolVersion (the revision) and
  io.modelcontextprotocol/clientCapabilities (schema/RequestMeta). A
  revision the table does not know, nil included, gives the legacy shape;
  initialize-request gives nil for it.

  Each request validates against propolis.core.jsonrpc/Request; its params
  validate against (propolis.mcp.schema/schema-for contract revision) for
  its params contract, and on 2026-07-28 its params._meta against
  (schema-for :request-meta revision).

  Common opts:
  :capabilities  ClientCapabilities sent in _meta on 2026-07-28 (default {}).
  :client-info   Implementation sent as _meta io.modelcontextprotocol/clientInfo
                 on 2026-07-28.
  :meta          further _meta entries (e.g. :progressToken), on every revision."
  (:require [propolis.core.jsonrpc :as rpc]
            [propolis.mcp.methods :as mm]
            [propolis.mcp.revisions :as rev]
            [propolis.mcp.schema :as s]))

(defn- modern? [revision] (= :modern (rev/era revision)))

(defn- request-meta [revision {:keys [capabilities client-info meta]}]
  (if (modern? revision)
    (cond-> (merge meta {(s/meta-keys :protocol-version) revision
                         (s/meta-keys :client-capabilities) (or capabilities {})})
      client-info (assoc (s/meta-keys :client-info) client-info))
    meta))

(defn- with-request-meta [params revision opts]
  (let [m (request-meta revision opts)]
    (cond-> params (seq m) (assoc :_meta m))))

(defn- retry-fields [params revision {:keys [input-responses request-state]}]
  (cond-> params
    (and input-responses (modern? revision)) (assoc :inputResponses input-responses)
    (and request-state (modern? revision)) (assoc :requestState request-state)))

(defn- request [id kw params]
  (if (seq params)
    (rpc/request id (mm/method-name kw) params)
    (rpc/request id (mm/method-name kw))))

(defn initialize-request
  "(id, revision, capabilities, client-info) -> the initialize request for a
  legacy revision, or nil for a modern one (there is no initialize).
  capabilities is ClientCapabilities, client-info an Implementation."
  [id revision capabilities client-info]
  (when (= :legacy (rev/era revision))
    (request id :initialize {:protocolVersion revision :capabilities capabilities :clientInfo client-info})))

(defn initialized-notification
  "() -> notifications/initialized, the notification a legacy client sends
  after a successful initialize."
  []
  (rpc/notification (mm/method-name :notifications/initialized)))

(defn list-tools-request
  "(id, revision, opts) -> tools/list. opts :cursor plus the common opts.
  params is omitted when it would be empty (a legacy revision with neither
  cursor nor :meta)."
  ([id revision] (list-tools-request id revision {}))
  ([id revision {:keys [cursor] :as opts}]
   (request id :tools/list (with-request-meta (cond-> {} cursor (assoc :cursor cursor)) revision opts))))

(defn list-resources-request
  "(id, revision, opts) -> resources/list; opts as list-tools-request."
  ([id revision] (list-resources-request id revision {}))
  ([id revision {:keys [cursor] :as opts}]
   (request id :resources/list (with-request-meta (cond-> {} cursor (assoc :cursor cursor)) revision opts))))

(defn call-tool-request
  "(id, revision, name, args, opts) -> tools/call of tool `name`. args is
  the arguments object, omitted when nil. opts, beyond the common ones, both
  omitted on a legacy revision, which has no such fields:
  :input-responses  answers to an InputRequiredResult's inputRequests (2026-07-28).
  :request-state    the requestState that result carried (2026-07-28)."
  ([id revision name args] (call-tool-request id revision name args {}))
  ([id revision name args opts]
   (request id :tools/call
            (-> (cond-> {:name name} (some? args) (assoc :arguments args))
                (retry-fields revision opts)
                (with-request-meta revision opts)))))

(defn read-resource-request
  "(id, revision, uri, opts) -> resources/read of `uri`; opts as
  call-tool-request."
  ([id revision uri] (read-resource-request id revision uri {}))
  ([id revision uri opts]
   (request id :resources/read
            (-> {:uri uri} (retry-fields revision opts) (with-request-meta revision opts)))))
