(ns propolis.core.content
  "Neutral content blocks, a superset of A2A Parts, ACP ContentBlocks and MCP
  content, plus pure projections to and from the two wire shapes.

  Neutral blocks are kebab-case hive vocabulary, discriminated by :content/kind.
  Wire maps keep the wire's camelCase keyword keys.

  A2A 1.0 Part (a2a.proto Part): exactly one of text|raw|url|data, plus
    metadata? filename? mediaType?. Member presence discriminates; there is no
    kind field.
  ACP v1 ContentBlock: {:type \"text\"|\"image\"|\"audio\"|\"resource_link\"|\"resource\" ...}.
  MCP ContentBlock: the same five types, mimeType, and _meta per block.

  The kinds are an open set across specs, so projections are multimethods:
  a new kind adds a defmethod and edits nothing.")

(def kinds #{:text :data :file :resource-link :resource :image :audio})

(def ^:private common
  [[:media-type {:optional true} :string]
   [:filename {:optional true} :string]
   [:metadata {:optional true} [:map-of :any :any]]])

(def ContentBlock
  [:multi {:dispatch :content/kind}
   [:text (into [:map [:content/kind [:= :text]] [:text :string]] common)]
   [:data (into [:map [:content/kind [:= :data]] [:data :any]] common)]
   [:file (into [:map [:content/kind [:= :file]]
                 [:bytes {:optional true} :string]
                 [:uri {:optional true} :string]] common)]
   [:resource-link (into [:map [:content/kind [:= :resource-link]] [:uri :string]
                          [:name {:optional true} :string]] common)]
   [:resource (into [:map [:content/kind [:= :resource]] [:uri :string]
                     [:text {:optional true} :string] [:bytes {:optional true} :string]] common)]
   [:image (into [:map [:content/kind [:= :image]] [:bytes :string]] common)]
   [:audio (into [:map [:content/kind [:= :audio]] [:bytes :string]] common)]])

;; ---------------------------------------------------------------------------
;; Constructors

(defn text [s] {:content/kind :text :text s})
(defn data [v] {:content/kind :data :data v})
(defn file-bytes [b64 media-type] {:content/kind :file :bytes b64 :media-type media-type})
(defn file-uri
  ([uri] (file-uri uri nil))
  ([uri media-type] (cond-> {:content/kind :file :uri uri} media-type (assoc :media-type media-type))))

(defn- with-common [wire block {:keys [media filename metadata]}]
  (cond-> wire
    (and media (:media-type block)) (assoc media (:media-type block))
    (and filename (:filename block)) (assoc filename (:filename block))
    (and metadata (:metadata block)) (assoc metadata (:metadata block))))

(defn- common-of [wire {:keys [media filename metadata]}]
  (cond-> {}
    (and media (get wire media)) (assoc :media-type (get wire media))
    (and filename (get wire filename)) (assoc :filename (get wire filename))
    (and metadata (get wire metadata)) (assoc :metadata (get wire metadata))))

;; ---------------------------------------------------------------------------
;; A2A Part projection

(def ^:private a2a-keys {:media :mediaType :filename :filename :metadata :metadata})

(defmulti ->a2a-part
  "Neutral block -> A2A 1.0 Part map, or an {:propolis/unsupported kind} marker
  when A2A has no member for it."
  :content/kind)

(defmethod ->a2a-part :text [b] (with-common {:text (:text b)} b a2a-keys))
(defmethod ->a2a-part :data [b] (with-common {:data (:data b)} b a2a-keys))
(defmethod ->a2a-part :file [b]
  (with-common (if (:uri b) {:url (:uri b)} {:raw (:bytes b)}) b a2a-keys))
(defmethod ->a2a-part :image [b] (with-common {:raw (:bytes b)} b a2a-keys))
(defmethod ->a2a-part :audio [b] (with-common {:raw (:bytes b)} b a2a-keys))
(defmethod ->a2a-part :resource-link [b] (with-common {:url (:uri b)} b a2a-keys))
(defmethod ->a2a-part :default [b] {:propolis/unsupported (:content/kind b)})

(def a2a-part-members [:text :raw :url :data])

(defn a2a-part->block
  "A2A Part map -> neutral block, or nil unless exactly one member is present."
  [part]
  (let [present (filterv #(contains? part %) a2a-part-members)]
    (when (= 1 (count present))
      (merge (case (first present)
               :text {:content/kind :text :text (:text part)}
               :data {:content/kind :data :data (:data part)}
               :url  {:content/kind :file :uri (:url part)}
               :raw  {:content/kind :file :bytes (:raw part)})
             (common-of part a2a-keys)))))

;; ---------------------------------------------------------------------------
;; ACP ContentBlock projection

(def ^:private acp-keys {:media :mimeType})

(defmulti ->acp-block
  "Neutral block -> ACP v1 ContentBlock map, or {:propolis/unsupported kind}."
  :content/kind)

(defmethod ->acp-block :text [b] {:type "text" :text (:text b)})
(defmethod ->acp-block :image [b] (with-common {:type "image" :data (:bytes b)} b acp-keys))
(defmethod ->acp-block :audio [b] (with-common {:type "audio" :data (:bytes b)} b acp-keys))
(defmethod ->acp-block :resource-link [b]
  (with-common {:type "resource_link" :uri (:uri b) :name (or (:name b) (:filename b) (:uri b))} b acp-keys))
(defmethod ->acp-block :file [b]
  (if (:uri b)
    (with-common {:type "resource_link" :uri (:uri b) :name (or (:filename b) (:uri b))} b acp-keys)
    {:propolis/unsupported :file}))
(defmethod ->acp-block :default [b] {:propolis/unsupported (:content/kind b)})

(defmulti acp-block->block "ACP ContentBlock -> neutral block." :type)

(defmethod acp-block->block "text" [c] {:content/kind :text :text (:text c)})
(defmethod acp-block->block "image" [c] (merge {:content/kind :image :bytes (:data c)} (common-of c acp-keys)))
(defmethod acp-block->block "audio" [c] (merge {:content/kind :audio :bytes (:data c)} (common-of c acp-keys)))
(defmethod acp-block->block "resource_link" [c]
  (merge {:content/kind :resource-link :uri (:uri c)} (when (:name c) {:name (:name c)}) (common-of c acp-keys)))
(defmethod acp-block->block "resource" [c]
  (let [r (:resource c)]
    (cond-> {:content/kind :resource :uri (:uri r)}
      (:text r) (assoc :text (:text r))
      (:blob r) (assoc :bytes (:blob r))
      (:mimeType r) (assoc :media-type (:mimeType r)))))
(defmethod acp-block->block :default [c] {:propolis/unsupported (:type c)})

;; ---------------------------------------------------------------------------
;; MCP content projection

(def ^:private mcp-keys {:media :mimeType :metadata :_meta})

(defmulti ->mcp-content
  "Neutral block -> MCP ContentBlock map (text, image, audio, resource_link,
  resource), or {:propolis/unsupported kind}. :metadata travels as _meta;
  :filename has no MCP member and is dropped. A :data block has no MCP block
  type: a tool returns data as CallToolResult.structuredContent. image and
  audio need :media-type (MCP requires mimeType); a :resource needs :text or
  :bytes; a :file needs :uri. :metadata becomes _meta only when it is a JSON
  object all the way down: string or keyword keys, JSON values. Lists and sets
  in it become vectors, keyword values strings. Any other map is dropped."
  :content/kind)

(defn- ->json
  "x as a JSON value: a list, sequence or set becomes a vector, a keyword value
  a string, a decimal or ratio a double. ::none when any part of x has no JSON
  form: a map key that is neither string nor keyword, a non-finite number, a
  symbol, a date."
  [x]
  (cond
    (or (nil? x) (string? x) (boolean? x) (int? x)) x
    (keyword? x) (subs (str x) 1)
    (number? x)  (let [d (double x)] (if (== 0 (- d d)) d ::none))
    (map? x)     (let [vs (mapv ->json (vals x))]
                   (if (and (every? #(or (string? %) (keyword? %)) (keys x))
                            (not-any? #{::none} vs))
                     (zipmap (keys x) vs)
                     ::none))
    (coll? x)    (let [vs (mapv ->json x)] (if (some #{::none} vs) ::none vs))
    :else        ::none))

(defn- json-meta
  "b with :metadata as a JSON object (see ->json), or without it when it is not one."
  [b]
  (let [md (:metadata b)
        j  (if (map? md) (->json md) ::none)]
    (cond (nil? md)    b
          (= ::none j) (dissoc b :metadata)
          :else        (assoc b :metadata j))))

(defmethod ->mcp-content :text [b] (with-common {:type "text" :text (:text b)} (dissoc (json-meta b) :media-type) mcp-keys))
(defn- mcp-media [type b]
  (if (:media-type b)
    (with-common {:type type :data (:bytes b)} (json-meta b) mcp-keys)
    {:propolis/unsupported (:content/kind b)}))
(defmethod ->mcp-content :image [b] (mcp-media "image" b))
(defmethod ->mcp-content :audio [b] (mcp-media "audio" b))
(defmethod ->mcp-content :resource-link [b]
  (with-common {:type "resource_link" :uri (:uri b) :name (or (:name b) (:filename b) (:uri b))} (json-meta b) mcp-keys))
(defmethod ->mcp-content :file [b]
  (if (:uri b)
    (with-common {:type "resource_link" :uri (:uri b) :name (or (:filename b) (:uri b))} (json-meta b) mcp-keys)
    {:propolis/unsupported :file}))
(defmethod ->mcp-content :resource [b]
  (let [md (:metadata (json-meta b))]
    (if (or (:text b) (:bytes b))
      (cond-> {:type "resource"
               :resource (cond-> {:uri (:uri b)}
                           (:text b) (assoc :text (:text b))
                           (and (:bytes b) (not (:text b))) (assoc :blob (:bytes b))
                           (:media-type b) (assoc :mimeType (:media-type b)))}
        md (assoc :_meta md))
      {:propolis/unsupported :resource})))
(defmethod ->mcp-content :default [b] {:propolis/unsupported (:content/kind b)})

(defmulti mcp-content->block
  "MCP ContentBlock -> neutral block, or {:propolis/unsupported type}. _meta
  becomes :metadata; annotations are dropped."
  :type)

(defmethod mcp-content->block "text" [c] (merge {:content/kind :text :text (:text c)} (common-of c {:metadata :_meta})))
(defmethod mcp-content->block "image" [c] (merge {:content/kind :image :bytes (:data c)} (common-of c mcp-keys)))
(defmethod mcp-content->block "audio" [c] (merge {:content/kind :audio :bytes (:data c)} (common-of c mcp-keys)))
(defmethod mcp-content->block "resource_link" [c]
  (merge {:content/kind :resource-link :uri (:uri c)} (when (:name c) {:name (:name c)}) (common-of c mcp-keys)))
(defmethod mcp-content->block "resource" [c]
  (let [r (:resource c)]
    (cond-> {:content/kind :resource :uri (:uri r)}
      (:text r) (assoc :text (:text r))
      (:blob r) (assoc :bytes (:blob r))
      (:mimeType r) (assoc :media-type (:mimeType r))
      (:_meta c) (assoc :metadata (:_meta c)))))
(defmethod mcp-content->block :default [c] {:propolis/unsupported (:type c)})

;; ---------------------------------------------------------------------------

(defmulti block->text "Best-effort plain-text rendering (logs, shouts)." :content/kind)
(defmethod block->text :text [b] (:text b))
(defmethod block->text :resource-link [b] (:uri b))
(defmethod block->text :default [b] (str "<" (name (:content/kind b)) ">"))
