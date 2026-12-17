(ns propolis.mcp.skills
  "Skills over MCP: the io.modelcontextprotocol/skills extension (SEP-2640,
  ext-skills schema/beta at commit dbb463d860160217d15fabb597ac9d079fdaf16c,
  based on MCP 2026-07-28), as data and pure constructors.

  A server declares capabilities.resources and
  capabilities.extensions[\"io.modelcontextprotocol/skills\"]. skills/list
  pages through Skill entries (uri skill://<path>/SKILL.md, frontmatter
  verbatim, a complete manifest of files with digest and size, or
  \"dynamic\"); skills/get answers one entry by uri; every listed file is
  read with resources/read. The last path segment of a skill uri equals the
  skill's name. Errors: -32602 for a bad cursor or an unknown uri, -32603
  when the catalog cannot be built. A host must accept up to 512 files and
  16 MiB per skill. Skill content is untrusted.

  The wire shapes are malli schemas in propolis.mcp.schema (:skill,
  :list-skills-result, :get-skill-result, ...); the methods are rows of
  propolis.mcp.methods. No I/O: serving is an ISkillSource
  (propolis.skills.ports) behind a host's handler."
  (:refer-clojure :exclude [methods])
  (:require [clojure.string :as str]
            [malli.core :as m]
            [propolis.core.errors :as errors]
            [propolis.mcp.schema :as s]))

(def extension-id
  "The extension identifier, the key under capabilities.extensions."
  "io.modelcontextprotocol/skills")

(def scheme "The URI scheme skills are served under." "skill://")
(def skill-file "The file every skill uri names." "SKILL.md")
(def dynamic "The :resources value of a skill whose files are generated." "dynamic")

(def max-files "Files per skill a conforming host must accept." 512)
(def max-bytes "Total bytes per skill a conforming host must accept: 16 MiB." 16777216)

(def methods
  "The wire methods the extension adds."
  {:list "skills/list" :get "skills/get"})

(def error-codes
  "The JSON-RPC codes the extension answers with."
  {:invalid-params -32602 :internal-error -32603})

(def cache-defaults
  "CacheableResult fields used when a caller names none: immediately stale,
  private."
  {:ttl-ms 0 :cache-scope "private"})

;; ---------------------------------------------------------------------------
;; Capability

(defn capability
  "The capabilities.extensions entry: {extension-id settings}. opts
  :directory-read? true adds {:directoryRead true}."
  ([] (capability {}))
  ([{:keys [directory-read?]}]
   {extension-id (cond-> {} directory-read? (assoc :directoryRead true))}))

(m/=> capability [:function [:=> [:cat] [:map-of :string :map]]
                  [:=> [:cat [:map [:directory-read? {:optional true} :boolean]]] [:map-of :string :map]]])

;; ---------------------------------------------------------------------------
;; URIs and digests

(defn skill-uri
  "The uri of the SKILL.md of the skill at `skill-path` (one or more
  slash-separated segments whose last is the skill name)."
  [skill-path]
  (str scheme skill-path "/" skill-file))

(m/=> skill-uri [:=> [:cat :string] :string])

(defn file-uri
  "The uri of file `relative-path` inside the skill at `skill-path`."
  [skill-path relative-path]
  (str scheme skill-path "/" relative-path))

(m/=> file-uri [:=> [:cat :string :string] :string])

(defn skill-uri?
  "True when `uri` is a string under the skill:// scheme."
  [uri]
  (and (string? uri) (str/starts-with? uri scheme)))

(m/=> skill-uri? [:=> [:cat :any] :boolean])

(defn parse-skill-uri
  "{:path skill-path :name last-segment} of a SKILL.md uri, or nil when `uri`
  is not skill://<path>/SKILL.md with non-empty segments."
  [uri]
  (when (skill-uri? uri)
    (let [rest (subs uri (count scheme))
          segs (str/split rest #"/" -1)]
      (when (and (>= (count segs) 2) (= skill-file (peek segs)) (every? seq segs))
        (let [path-segs (pop segs)]
          {:path (str/join "/" path-segs) :name (peek path-segs)})))))

(m/=> parse-skill-uri [:=> [:cat :any] [:maybe [:map [:path :string] [:name :string]]]])

(defn name-matches-uri?
  "True when the last path segment of a skill's uri equals the name in its
  frontmatter, as SEP-2640 requires."
  [{:keys [uri frontmatter]}]
  (= (get frontmatter "name") (:name (parse-skill-uri uri))))

(m/=> name-matches-uri? [:=> [:cat :map] :boolean])

(defn digest
  "`sha256:<hex>` of a 64-character hex digest (case folded to lower)."
  [hex]
  (str "sha256:" (str/lower-case hex)))

(m/=> digest [:=> [:cat [:re #"^[0-9a-fA-F]{64}$"]] [:re s/skill-digest-re]])

(defn digest?
  "True when `x` is a well-formed SEP-2640 digest."
  [x]
  (boolean (and (string? x) (re-matches s/skill-digest-re x))))

(m/=> digest? [:=> [:cat :any] :boolean])

(defn within-limits?
  "True when a manifest of `file-count` files totalling `total-bytes` is
  within what every host must accept."
  [file-count total-bytes]
  (and (<= file-count max-files) (<= total-bytes max-bytes)))

(m/=> within-limits? [:=> [:cat nat-int? nat-int?] :boolean])

;; ---------------------------------------------------------------------------
;; Cursors: opaque to the client; this form is one a server may issue.

(def ^:private cursor-re #"skills:([0-9]{1,9})")

(defn cursor
  "The opaque cursor naming page offset `offset`."
  [offset]
  (str "skills:" offset))

(m/=> cursor [:=> [:cat nat-int?] :string])

(defn cursor-offset
  "The offset a `cursor` names: 0 for nil (the first page), :invalid for a
  cursor not issued by `cursor` or past `total` entries."
  [cursor total]
  (cond
    (nil? cursor) 0
    (not (string? cursor)) :invalid
    :else (if-let [[_ n] (re-matches cursor-re cursor)]
            (let [o (parse-long n)] (if (<= o total) o :invalid))
            :invalid)))

(m/=> cursor-offset [:=> [:cat :any nat-int?] [:or nat-int? [:= :invalid]]])

;; ---------------------------------------------------------------------------
;; Errors

(def ErrorValue
  "A propolis.core.errors error value with JSON-RPC data."
  [:map [:propolis/error :keyword] [:code :int] [:message :string] [:data {:optional true} :any]])

(defn invalid-cursor
  "The -32602 error value for a cursor the server did not issue."
  [c]
  (assoc (errors/error :jsonrpc/invalid-params {:message (str "Invalid cursor: " (pr-str c))})
         :data {:cursor c}))

(m/=> invalid-cursor [:=> [:cat :any] ErrorValue])

(defn unknown-skill
  "The -32602 error value for a uri that names no served skill (or file)."
  [uri]
  (assoc (errors/error :jsonrpc/invalid-params
                       {:message (str "No skill is served at " (if (string? uri) uri (pr-str uri)))})
         :data {:uri uri}))

(m/=> unknown-skill [:=> [:cat :any] ErrorValue])

(defn unavailable
  "The -32603 error value for a catalog that cannot be built or read."
  [reason]
  (errors/error :jsonrpc/internal-error {:message (str "Skills unavailable: " reason)}))

(m/=> unavailable [:=> [:cat :string] ErrorValue])

;; ---------------------------------------------------------------------------
;; Results

(defn- cacheable [m {:keys [ttl-ms cache-scope]}]
  (assoc m :resultType "complete"
         :ttlMs (or ttl-ms (:ttl-ms cache-defaults))
         :cacheScope (or cache-scope (:cache-scope cache-defaults))))

(def ^:private CacheOpts
  [:map [:ttl-ms {:optional true} nat-int?]
   [:cache-scope {:optional true} (into [:enum] s/cache-scopes)]
   [:page-size {:optional true} pos-int?]])

(defn list-result
  "skills/list over `skills` (every entry, in order) for `params`: the page
  the cursor names, :page-size entries long (default 50), with :nextCursor
  while entries remain, or the invalid-cursor error value. A page never
  splits an entry. opts: :page-size, :ttl-ms, :cache-scope."
  ([skills params] (list-result skills params {}))
  ([skills params {:keys [page-size] :or {page-size 50} :as opts}]
   (let [skills (vec skills)
         offset (cursor-offset (:cursor params) (count skills))]
     (if (= :invalid offset)
       (invalid-cursor (:cursor params))
       (let [to (min (count skills) (+ offset page-size))]
         (cond-> (cacheable {:skills (subvec skills offset to)} opts)
           (< to (count skills)) (assoc :nextCursor (cursor to))))))))

(m/=> list-result [:function
                   [:=> [:cat [:sequential s/Skill] :map] [:or s/ListSkillsResult ErrorValue]]
                   [:=> [:cat [:sequential s/Skill] :map CacheOpts] [:or s/ListSkillsResult ErrorValue]]])

(defn get-result
  "skills/get for `params` against `by-uri` (uri -> Skill): the entry, or
  the unknown-skill error value. opts: :ttl-ms, :cache-scope."
  ([by-uri params] (get-result by-uri params {}))
  ([by-uri params opts]
   (let [uri (:uri params)]
     (if-let [entry (and (string? uri) (get by-uri uri))]
       (cacheable {:skill entry} opts)
       (unknown-skill uri)))))

(m/=> get-result [:function
                  [:=> [:cat [:map-of :string s/Skill] :map] [:or s/GetSkillResult ErrorValue]]
                  [:=> [:cat [:map-of :string s/Skill] :map CacheOpts] [:or s/GetSkillResult ErrorValue]]])

(defn resource-descriptor
  "The resources/list descriptor of a skill's SKILL.md, so a client without
  the extension still finds it: name and description from the frontmatter."
  [{:keys [uri frontmatter]}]
  {:uri uri :name (get frontmatter "name") :description (get frontmatter "description")
   :mimeType "text/markdown"})

(m/=> resource-descriptor [:=> [:cat s/Skill] s/Resource])
