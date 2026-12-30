(ns propolis.mcp.results
  "Pure constructors for the MCP results a server builds, shaped for one
  revision: resultType and the cache fields appear on 2026-07-28 only,
  structuredContent follows the revision's typing. The output validates
  against (propolis.mcp.schema/schema-for contract revision). Content items
  are MCP ContentBlock maps: project neutral blocks with
  propolis.core.content/->mcp-content first."
  (:require [propolis.core.errors :as errors]
            [propolis.mcp.revisions :as rev]))

(defn- modern? [revision] (= :modern (rev/era revision)))

(defn- complete [m revision] (cond-> m (modern? revision) (assoc :resultType "complete")))

(defn- cache [m revision {:keys [ttl-ms cache-scope]}]
  (cond-> m
    (modern? revision) (assoc :ttlMs (or ttl-ms 0) :cacheScope (or cache-scope "private"))))

(defn call-tool-result
  "(revision, content, opts) -> CallToolResult. opts:
  :structured  the tool's structured value. On a revision whose
               structuredContent must be an object (2025-06-18, 2025-11-25) a
               value that is not a map is carried as {:result v}; on
               2026-07-28 any JSON value is kept as is; before 2025-06-18 it
               is omitted (the field does not exist).
  :error?      true for a tool that ran and failed (isError true). That the
               tool's outputSchema does not apply to such a result is said
               by the draft specification only, by no released revision.
  :meta        the result's _meta."
  ([revision content] (call-tool-result revision content {}))
  ([revision content {:keys [structured error? meta]}]
   (let [sc (get-in rev/revisions [revision :structured-content])]
     (cond-> (complete {:content (vec content)} revision)
       (and (some? structured) (= :object sc)) (assoc :structuredContent (if (map? structured) structured {:result structured}))
       (and (some? structured) (= :any sc)) (assoc :structuredContent structured)
       error? (assoc :isError true)
       meta (assoc :_meta meta)))))

(defn read-resource-result
  "(revision, contents, opts) -> ReadResourceResult. contents are
  TextResourceContents / BlobResourceContents maps. On 2026-07-28 the result
  is cacheable: opts :ttl-ms (default 0, immediately stale) and :cache-scope
  (default \"private\")."
  ([revision contents] (read-resource-result revision contents {}))
  ([revision contents opts]
   (-> {:contents (vec contents)} (complete revision) (cache revision opts))))

(defn list-tools-result
  "(revision, tools, opts) -> ListToolsResult; opts :next-cursor, plus the
  cache opts of read-resource-result."
  ([revision tools] (list-tools-result revision tools {}))
  ([revision tools {:keys [next-cursor] :as opts}]
   (cond-> (-> {:tools (vec tools)} (complete revision) (cache revision opts))
     next-cursor (assoc :nextCursor next-cursor))))

(defn list-resources-result
  "(revision, resources, opts) -> ListResourcesResult. resources are MCP
  Resource maps; opts :next-cursor, plus the cache opts of
  read-resource-result."
  ([revision resources] (list-resources-result revision resources {}))
  ([revision resources {:keys [next-cursor] :as opts}]
   (cond-> (-> {:resources (vec resources)} (complete revision) (cache revision opts))
     next-cursor (assoc :nextCursor next-cursor))))

(defn initialize-result
  "(revision, capabilities, server-info, instructions?) -> InitializeResult
  for a legacy revision, or nil for a modern one (there is no initialize)."
  ([revision capabilities server-info] (initialize-result revision capabilities server-info nil))
  ([revision capabilities server-info instructions]
   (when (= :legacy (rev/era revision))
     (cond-> {:protocolVersion revision :capabilities capabilities :serverInfo server-info}
       instructions (assoc :instructions instructions)))))

(defn discover-result
  "(supported, capabilities, opts) -> DiscoverResult (server/discover,
  2026-07-28). supported is the server's revision list; opts :instructions,
  :server-info (goes to _meta io.modelcontextprotocol/serverInfo), and the
  cache opts of read-resource-result."
  [supported capabilities {:keys [instructions server-info] :as opts}]
  (cond-> (-> {:resultType "complete" :supportedVersions (vec supported) :capabilities capabilities}
              (cache "2026-07-28" opts))
    instructions (assoc :instructions instructions)
    server-info (assoc :_meta {:io.modelcontextprotocol/serverInfo server-info})))

(defn resource-not-found
  "(revision, uri) -> the error value for an unknown resource in `revision`:
  :mcp/resource-not-found (-32002) on a legacy revision,
  :jsonrpc/invalid-params (-32602) on 2026-07-28. :data is {:uri uri}."
  [revision uri]
  (assoc (errors/error (if (modern? revision) :jsonrpc/invalid-params :mcp/resource-not-found)
                       {:message "Resource not found"})
         :data {:uri uri}))
