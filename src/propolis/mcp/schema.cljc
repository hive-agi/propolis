(ns propolis.mcp.schema
  "MCP wire shapes as malli schemas: the decoded maps an MCP server or client
  builds (camelCase keyword keys, string enum values, `:_meta` for _meta).
  Hand-written from schema/<revision>/schema.ts at spec commit 450c575
  (2026-12-28).

  Each def is the union shape across the modelled revisions: a field a newer
  revision added is optional here. `schema-for` narrows a contract to one
  revision (resultType required in the modern era, structuredContent an
  object before 2026-07-28, the content block types that revision has).

  JSON payloads with no fixed shape (inputSchema bodies, structuredContent,
  _meta, arguments) are maps whose keys may be strings or keywords: a
  consumer that decodes JSON with keywordized keys and one that does not are
  both served. No SDK, no I/O, no JSON codec."
  (:require [propolis.mcp.revisions :as rev]))

;; ---------------------------------------------------------------------------
;; Closed vocabularies

(def content-block-types
  "ContentBlock discriminators (the `type` member), schema order."
  ["text" "image" "audio" "resource_link" "resource"])

(def result-types
  "The ResultType values 2026-07-28 names. The schema types ResultType as
  open (`| string`): an extension may add one (the Tasks extension adds
  \"task\")."
  ["complete" "input_required"])

(def roles ["user" "assistant"])
(def cache-scopes ["public" "private"])

(def meta-keys
  "The reserved io.modelcontextprotocol/ _meta keys of 2026-07-28, as the
  keywords a keywordizing decoder produces."
  {:protocol-version    :io.modelcontextprotocol/protocolVersion
   :client-info         :io.modelcontextprotocol/clientInfo
   :client-capabilities :io.modelcontextprotocol/clientCapabilities
   :log-level           :io.modelcontextprotocol/logLevel
   :server-info         :io.modelcontextprotocol/serverInfo
   :subscription-id     :io.modelcontextprotocol/subscriptionId})

;; ---------------------------------------------------------------------------
;; Leaves

(def ^:private dbl [:double {:gen/NaN? false :gen/infinite? false}])

(def Json
  "A JSON value as Clojure data: maps with string or keyword keys, vectors,
  scalars."
  [:schema {:registry {::json [:or :string :boolean :int dbl :nil
                               [:vector {:gen/max 3} [:ref ::json]]
                               [:map-of {:gen/max 3} [:or :string :keyword] [:ref ::json]]]}}
   [:ref ::json]])

(def JsonObject [:map-of {:gen/max 3} [:or :string :keyword] Json])
(def Meta JsonObject)

(def Annotations
  "Content and resource annotations (lastModified from 2025-06-18)."
  [:map
   [:audience {:optional true} [:vector {:gen/max 2} (into [:enum] roles)]]
   [:priority {:optional true} [:double {:min 0.0 :max 1.0}]]
   [:lastModified {:optional true} :string]])

(def Icon
  [:map [:src :string] [:mimeType {:optional true} :string]
   [:sizes {:optional true} [:vector {:gen/max 2} :string]]
   [:theme {:optional true} [:enum "light" "dark"]]])

(def ^:private icons [:icons {:optional true} [:vector {:gen/max 2} Icon]])

(def Implementation
  "clientInfo / serverInfo. title from 2025-06-18; icons, description and
  websiteUrl from 2025-11-25."
  [:map [:name :string] [:version :string]
   [:title {:optional true} :string] icons
   [:description {:optional true} :string] [:websiteUrl {:optional true} :string]])

;; ---------------------------------------------------------------------------
;; Content

(def TextResourceContents
  [:map [:uri :string] [:text :string] [:mimeType {:optional true} :string] [:_meta {:optional true} Meta]])

(def BlobResourceContents
  [:map [:uri :string] [:blob :string] [:mimeType {:optional true} :string] [:_meta {:optional true} Meta]])

(def ResourceContents [:or TextResourceContents BlobResourceContents])

(def ^:private block-common
  [[:annotations {:optional true} Annotations] [:_meta {:optional true} Meta]])

(def ^:private resource-fields
  [[:uri :string] [:name :string] [:title {:optional true} :string]
   [:description {:optional true} :string] [:mimeType {:optional true} :string]
   [:annotations {:optional true} Annotations] [:size {:optional true} [:int {:min 0}]]
   icons [:_meta {:optional true} Meta]])

(def Resource
  "A resource a server lists (resources/list)."
  (into [:map] resource-fields))

(def ContentBlock
  "The content block union of CallToolResult.content and PromptMessage.content.
  resource_link exists from 2025-06-18, audio from 2025-03-26."
  [:multi {:dispatch :type}
   ["text" (into [:map [:type [:= "text"]] [:text :string]] block-common)]
   ["image" (into [:map [:type [:= "image"]] [:data :string] [:mimeType :string]] block-common)]
   ["audio" (into [:map [:type [:= "audio"]] [:data :string] [:mimeType :string]] block-common)]
   ["resource_link" (into [:map [:type [:= "resource_link"]]] resource-fields)]
   ["resource" (into [:map [:type [:= "resource"]] [:resource ResourceContents]] block-common)]])

;; ---------------------------------------------------------------------------
;; Results: the common fields

(def ResultType
  "Open: the two named values or an extension's string."
  [:or (into [:enum] result-types) :string])

(def ^:private result-common
  [[:_meta {:optional true} Meta] [:resultType {:optional true} ResultType]])

(def ^:private cacheable
  "CacheableResult (2026-07-28): required there, absent before."
  [[:ttlMs {:optional true} [:int {:min 0}]]
   [:cacheScope {:optional true} (into [:enum] cache-scopes)]])

(def ^:private input-responses
  "2026-07-28 multi-round params on tools/call, resources/read, prompts/get."
  [[:inputResponses {:optional true} [:map-of {:gen/max 2} [:or :string :keyword] JsonObject]]
   [:requestState {:optional true} :string]])

;; ---------------------------------------------------------------------------
;; Tools

(def ToolAnnotations
  "Behaviour hints (from 2025-03-26). Hints, not guarantees: a client must
  not trust them from an untrusted server."
  [:map
   [:title {:optional true} :string]
   [:readOnlyHint {:optional true} :boolean]
   [:destructiveHint {:optional true} :boolean]
   [:idempotentHint {:optional true} :boolean]
   [:openWorldHint {:optional true} :boolean]])

(def annotation-hints
  "The four boolean hint keys of ToolAnnotations, schema order."
  [:readOnlyHint :destructiveHint :idempotentHint :openWorldHint])

(def annotation->hint
  "ToolAnnotations hint key -> the protocol-neutral hint key a tool
  declaration uses; every key of `annotation-hints`, inverse with set/map-invert.
  An absent hint is not false: MCP defaults destructiveHint and openWorldHint
  to true, readOnlyHint and idempotentHint to false."
  (zipmap annotation-hints [:read-only? :destructive? :idempotent? :open-world?]))

(def InputSchema
  "Tool.inputSchema: a JSON Schema object whose type is \"object\", decoded
  with keyword or with string keys."
  [:or
   [:map [:type [:= "object"]] [:$schema {:optional true} :string]
    [:properties {:optional true} JsonObject]
    [:required {:optional true} [:vector {:gen/max 2} :string]]]
   [:map ["type" [:= "object"]]]])

(def Tool
  "A tool definition (tools/list). title and outputSchema from 2025-06-18,
  annotations from 2025-03-26, icons and execution from 2025-11-25. The
  2025-x outputSchema must have type object; 2026-07-28 allows any JSON Schema
  (see schema-for)."
  [:map
   [:name :string]
   [:title {:optional true} :string]
   [:description {:optional true} :string]
   [:inputSchema InputSchema]
   [:outputSchema {:optional true} JsonObject]
   [:annotations {:optional true} ToolAnnotations]
   [:execution {:optional true} [:map [:taskSupport {:optional true} [:enum "forbidden" "optional" "required"]]]]
   icons
   [:_meta {:optional true} Meta]])

(def CallToolRequestParams
  "params of tools/call. :task is the 2025-11-25 task augmentation;
  :inputResponses and :requestState the 2026-07-28 retry fields."
  (into [:map [:name :string]
         [:arguments {:optional true} JsonObject]
         [:_meta {:optional true} Meta]
         [:task {:optional true} [:map [:ttl {:optional true} [:int {:min 0}]]]]]
        input-responses))

(def CallToolResult
  "The result of tools/call. A tool error is isError true inside a result,
  not a JSON-RPC error. structuredContent is an object before 2026-07-28 and
  any JSON value from it (see schema-for)."
  (into [:map
         [:content [:vector {:gen/max 3} ContentBlock]]
         [:structuredContent {:optional true} Json]
         [:isError {:optional true} :boolean]]
        result-common))

(def InputRequiredResult
  "2026-07-28: the server needs input before the request can complete; the
  client answers each inputRequests entry and retries with requestState."
  [:map
   [:resultType [:= "input_required"]]
   [:inputRequests {:optional true} [:map-of {:gen/max 2} [:or :string :keyword] JsonObject]]
   [:requestState {:optional true} :string]
   [:_meta {:optional true} Meta]])

(def ListToolsResult
  (into [:map [:tools [:vector {:gen/max 2} Tool]] [:nextCursor {:optional true} :string]]
        (concat result-common cacheable)))

;; ---------------------------------------------------------------------------
;; Resources

(def ReadResourceRequestParams
  (into [:map [:uri :string] [:_meta {:optional true} Meta]] input-responses))

(def PaginatedRequestParams
  "params of tools/list, resources/list and the other paginated lists."
  [:map [:cursor {:optional true} :string] [:_meta {:optional true} Meta]])

(def ReadResourceResult
  (into [:map [:contents [:vector {:gen/max 2} ResourceContents]]]
        (concat result-common cacheable)))

(def ListResourcesResult
  (into [:map [:resources [:vector {:gen/max 2} Resource]] [:nextCursor {:optional true} :string]]
        (concat result-common cacheable)))

;; ---------------------------------------------------------------------------
;; Capabilities, initialize, discover

(def ^:private list-changed [:map [:listChanged {:optional true} :boolean]])
(def ^:private ext-map [:map-of {:gen/max 2} [:or :string :keyword] JsonObject])

(def ClientCapabilities
  "Union across revisions: roots.listChanged is legacy; sampling.context and
  .tools, elicitation.form and .url from 2025-11-25; tasks 2025-11-25 only;
  extensions 2026-07-28."
  [:map
   [:experimental {:optional true} ext-map]
   [:roots {:optional true} list-changed]
   [:sampling {:optional true} [:map [:context {:optional true} JsonObject] [:tools {:optional true} JsonObject]]]
   [:elicitation {:optional true} [:map [:form {:optional true} JsonObject] [:url {:optional true} JsonObject]]]
   [:tasks {:optional true} JsonObject]
   [:extensions {:optional true} ext-map]])

(def ServerCapabilities
  "Union across revisions: completions from 2025-03-26; tasks 2025-11-25
  only; extensions 2026-07-28 (e.g. \"io.modelcontextprotocol/tasks\")."
  [:map
   [:experimental {:optional true} ext-map]
   [:logging {:optional true} JsonObject]
   [:completions {:optional true} JsonObject]
   [:prompts {:optional true} list-changed]
   [:resources {:optional true} [:map [:subscribe {:optional true} :boolean] [:listChanged {:optional true} :boolean]]]
   [:tools {:optional true} list-changed]
   [:tasks {:optional true} JsonObject]
   [:extensions {:optional true} ext-map]])

(def InitializeRequestParams
  "params of initialize (legacy era only)."
  [:map [:protocolVersion :string] [:capabilities ClientCapabilities]
   [:clientInfo Implementation] [:_meta {:optional true} Meta]])

(def InitializeResult
  "The result of initialize (legacy era only)."
  [:map [:protocolVersion :string] [:capabilities ServerCapabilities]
   [:serverInfo Implementation] [:instructions {:optional true} :string]
   [:_meta {:optional true} Meta]])

(def RequestMeta
  "2026-07-28 params._meta of every request: the version and the client's
  capabilities travel with each request."
  [:map
   [:io.modelcontextprotocol/protocolVersion :string]
   [:io.modelcontextprotocol/clientCapabilities ClientCapabilities]
   [:io.modelcontextprotocol/clientInfo {:optional true} Implementation]
   [:io.modelcontextprotocol/logLevel {:optional true} :string]
   [:progressToken {:optional true} [:or :string :int]]])

(def DiscoverResult
  "The result of server/discover (2026-07-28). Cacheable: ttlMs and
  cacheScope are required."
  [:map
   [:resultType ResultType]
   [:supportedVersions [:vector {:min 1 :gen/max 2} :string]]
   [:capabilities ServerCapabilities]
   [:instructions {:optional true} :string]
   [:ttlMs [:int {:min 0}]]
   [:cacheScope (into [:enum] cache-scopes)]
   [:_meta {:optional true} Meta]])

(def UnsupportedProtocolVersionData
  "error.data of -32022."
  [:map [:supported [:vector :string]] [:requested :string]])

(def MissingRequiredClientCapabilityData
  "error.data of -32021."
  [:map [:requiredCapabilities ClientCapabilities]])

;; ---------------------------------------------------------------------------
;; Skills extension (io.modelcontextprotocol/skills, SEP-2640)
;; From github.com/modelcontextprotocol/ext-skills schema/beta/schema.json at
;; commit dbb463d860160217d15fabb597ac9d079fdaf16c, which is based on
;; 2026-07-28. Served in every revision (see skills-contracts). Constants,
;; URIs, cursors and errors are in propolis.mcp.skills.

(def skill-digest-re
  "`sha256:` then 64 lowercase hex characters: the digest of a file's raw bytes."
  #"^sha256:[0-9a-f]{64}$")

(def SkillResource
  "One file of a skill: its resource uri, digest and size in bytes."
  [:map
   [:uri :string]
   [:digest [:re {:gen/elements [(str "sha256:" (apply str (repeat 64 "0")))]} skill-digest-re]]
   [:size [:int {:min 0}]]])

(def SkillFrontmatter
  "The SKILL.md frontmatter rendered verbatim as a JSON object: name and
  description always present, every other field passed through. The Agent
  Skills rules on these values are propolis.skills.spec."
  [:map ["name" :string] ["description" :string]])

(def Skill
  "A skill entry: uri of its SKILL.md, its frontmatter, and either the
  complete manifest of its files or \"dynamic\"."
  [:map
   [:uri :string]
   [:frontmatter SkillFrontmatter]
   [:resources [:or [:vector {:gen/max 2} SkillResource] [:= "dynamic"]]]
   [:_meta {:optional true} Meta]])

(def ListSkillsRequestParams
  "params of skills/list (PaginatedRequestParams)."
  [:map [:cursor {:optional true} :string] [:_meta {:optional true} Meta]])

(def GetSkillRequestParams
  "params of skills/get."
  [:map [:uri :string] [:_meta {:optional true} Meta]])

(def ListSkillsResult
  "The result of skills/list. Cacheable: ttlMs and cacheScope are required."
  [:map
   [:skills [:vector {:gen/max 2} Skill]]
   [:nextCursor {:optional true} :string]
   [:resultType ResultType]
   [:ttlMs [:int {:min 0}]]
   [:cacheScope (into [:enum] cache-scopes)]
   [:_meta {:optional true} Meta]])

(def GetSkillResult
  "The result of skills/get. Cacheable: ttlMs and cacheScope are required."
  [:map
   [:skill Skill]
   [:resultType ResultType]
   [:ttlMs [:int {:min 0}]]
   [:cacheScope (into [:enum] cache-scopes)]
   [:_meta {:optional true} Meta]])

;; ---------------------------------------------------------------------------
;; Narrowing to one revision

(def ^:private base
  {:tool Tool :call-tool-request-params CallToolRequestParams :call-tool-result CallToolResult
   :list-tools-result ListToolsResult :resource Resource :read-resource-result ReadResourceResult
   :list-resources-result ListResourcesResult :content-block ContentBlock
   :initialize-request-params InitializeRequestParams :initialize-result InitializeResult
   :discover-result DiscoverResult :input-required-result InputRequiredResult
   :paginated-request-params PaginatedRequestParams
   :read-resource-request-params ReadResourceRequestParams :request-meta RequestMeta
   :skill Skill :list-skills-request-params ListSkillsRequestParams
   :get-skill-request-params GetSkillRequestParams
   :list-skills-result ListSkillsResult :get-skill-result GetSkillResult})

(def ^:private modern-only
  "Contracts 2026-07-28 introduced, absent before it."
  #{:discover-result :input-required-result :request-meta})

(def skills-contracts
  "The io.modelcontextprotocol/skills contracts. An extension is agreed by
  capability, so a server serves skills/* in whatever revision the session
  speaks (propolis.mcp.methods). Its wire shape is fixed by the extension's
  own schema (based on 2026-07-28: resultType, ttlMs and cacheScope always
  required), not by the session's revision: schema-for answers the same
  schema for every modelled revision."
  #{:skill :list-skills-request-params :get-skill-request-params
    :list-skills-result :get-skill-result})

(def contracts "The contract keys schema-for knows." (vec (sort (keys base))))

(def ^:private results
  #{:call-tool-result :list-tools-result :read-resource-result :list-resources-result
    :initialize-result :discover-result :input-required-result})
(def ^:private cacheable-results #{:list-tools-result :read-resource-result :list-resources-result :discover-result})

(defn- block-types [revision] (into [:enum] (get-in rev/revisions [revision :content-types])))

(defn schema-for
  "(contract, revision) -> the malli schema of `contract` (one of `contracts`)
  as `revision` defines it, or nil when that revision has no such contract
  (initialize in 2026-07-28; discover and input_required before it) or the
  revision is unknown. Narrows the union defs: the modern era requires
  resultType, and ttlMs/cacheScope on cacheable results; a legacy revision
  limits content block types to its own, structuredContent to an object (or
  to absent before 2025-06-18), and outputSchema to type object."
  [contract revision]
  (let [era (rev/era revision)
        s (base contract)
        modern? (= :modern era)
        sc (get-in rev/revisions [revision :structured-content])]
    (cond
      (or (nil? era) (nil? s)) nil
      (and modern? (#{:initialize-request-params :initialize-result} contract)) nil
      (and (not modern?) (modern-only contract)) nil
      (skills-contracts contract) s
      :else
      (cond-> [:and s]
        (and modern? (results contract)) (conj [:map [:resultType ResultType]])
        (and modern? (cacheable-results contract))
        (conj [:map [:ttlMs [:int {:min 0}]] [:cacheScope (into [:enum] cache-scopes)]])
        (= :content-block contract) (conj [:map [:type (block-types revision)]])
        (= :call-tool-result contract)
        (conj [:map [:content [:vector [:map [:type (block-types revision)]]]]])
        (and (= :call-tool-result contract) (= :object sc))
        (conj [:map [:structuredContent {:optional true} JsonObject]])
        (and (= :call-tool-result contract) (nil? sc))
        (conj [:map [:structuredContent {:optional true} [:not :any]]])
        (and (= :tool contract) (not modern?))
        (conj [:map [:outputSchema {:optional true} InputSchema]])))))
