(ns propolis.mcp.revisions
  "MCP protocol revisions as data. A revision is a dated string; this table
  says, per revision, its era (how the version is agreed), the features its
  published schema defines, the content block types a tool result may carry,
  and the codes that moved between revisions. `negotiate` is the pure version
  agreement.

  Source: schema/<revision>/schema.ts of
  github.com/modelcontextprotocol/modelcontextprotocol at commit
  450c57594cee209b626f2fa339f621eeb5caec3e (2026-12-28), and
  docs/specification/2026-07-28/basic/versioning.mdx at the same commit.

  Eras (versioning.mdx terminology):
  - :legacy  2024-11-05 .. 2025-11-25. The version is agreed once, by the
             `initialize` handshake; a server answers the requested version
             when it supports it, otherwise another version it supports.
  - :modern  2026-07-28. No handshake: every request carries its version in
             params._meta \"io.modelcontextprotocol/protocolVersion\"; an
             unsupported version is answered with error -32022 whose data is
             {:supported [..] :requested \"..\"}."
  (:require [propolis.core.errors :as errors]))

(def revisions
  "revision -> {:era :features :content-types :structured-content
  :resource-not-found :protocol-version-header}. :features is the closed set of capabilities that
  revision's schema defines (e.g. :initialize, :tools, :output-schema, :discover); :content-types are the
  CallToolResult content discriminators; :structured-content is :object when
  structuredContent must be a JSON object, :any when the schema types it
  `unknown`; :resource-not-found is the code for an unknown resource uri;
  :protocol-version-header is how that revision's HTTP transport treats the
  MCP-Protocol-Version request header: nil when it defines no such header,
  :optional when a server accepts a request without it, :required when a
  server must refuse one. This is the server's view: a client must send the
  header on every request after initialize on an :optional revision too."
  (let [base #{:initialize :ping :logging :sampling :roots :resource-subscribe
               :prompts :resources :tools :resource-templates :completion}
        r0325 (into base #{:tool-annotations :audio :completions-capability :jsonrpc-batch})
        r0618 (-> r0325 (disj :jsonrpc-batch)
                  (into #{:title :output-schema :structured-content :resource-link :elicitation}))
        r1125 (into r0618 #{:icons :tasks :url-elicitation})
        r0728 (-> r1125
                  (disj :initialize :ping :resource-subscribe :tasks)
                  (into #{:discover :result-type :cacheable-results :input-required-result
                          :subscriptions-listen :extensions}))]
    {"2024-11-05" {:era :legacy :features base
                   :content-types ["text" "image" "resource"]
                   :structured-content nil :resource-not-found -32002
                   :protocol-version-header nil}
     "2025-03-26" {:era :legacy :features r0325
                   :content-types ["text" "image" "audio" "resource"]
                   :structured-content nil :resource-not-found -32002
                   :protocol-version-header nil}
     "2025-06-18" {:era :legacy :features r0618
                   :content-types ["text" "image" "audio" "resource_link" "resource"]
                   :structured-content :object :resource-not-found -32002
                   :protocol-version-header :optional}
     "2025-11-25" {:era :legacy :features r1125
                   :content-types ["text" "image" "audio" "resource_link" "resource"]
                   :structured-content :object :resource-not-found -32002
                   :protocol-version-header :optional}
     "2026-07-28" {:era :modern :features r0728
                   :content-types ["text" "image" "audio" "resource_link" "resource"]
                   :structured-content :any :resource-not-found -32602
                   :protocol-version-header :required}}))

(def ordered
  "Every modelled revision, oldest first (dated strings sort by date)."
  (vec (sort (keys revisions))))

(def latest "The newest modelled revision." (peek ordered))

(def Revision (into [:enum] ordered))

(defn era
  "revision -> :legacy | :modern, or nil for a revision this table does not know."
  [revision]
  (get-in revisions [revision :era]))

(defn feature?
  "True when `revision` defines `feature` (a keyword of its :features set)."
  [revision feature]
  (contains? (get-in revisions [revision :features] #{}) feature))

(defn- unsupported [supported requested]
  (assoc (errors/error :mcp/unsupported-protocol-version)
         :data {:supported (vec supported) :requested requested}))

(defn negotiate
  "Agree a protocol version. `supported` is the server's revisions, in its
  order of preference (newest first); `via` is how the client asked:
  :initialize (a legacy handshake, InitializeRequest.params.protocolVersion)
  or :meta (a modern request's _meta protocolVersion).

  Returns the agreed revision string, or an error value
  :mcp/unsupported-protocol-version (-32022, data {:supported :requested}):
  - :initialize: `requested` when the server supports it, otherwise the
    server's first legacy revision; the error only when it supports none.
  - :meta: `requested` when the server supports it and it is modern,
    otherwise the error. A legacy version in _meta is refused: legacy
    versions are agreed by initialize."
  [supported via requested]
  (let [want-era (case via :initialize :legacy :meta :modern)
        ok (filterv #(= want-era (era %)) supported)]
    (cond
      (some #{requested} ok) requested
      (and (= :initialize via) (seq ok)) (first ok)
      :else (unsupported supported requested))))
