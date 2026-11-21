(ns interop.core.content
  "Neutral content blocks: a superset that A2A Parts, ACP ContentBlocks and MCP
  content all project onto.

  Kebab-case hive vocabulary, discriminated by :content/kind. The set of kinds
  is open across specs, so projection is a multimethod keyed on kind; the
  schema below is the closed v0.1 set.")

(def kinds #{:text :data :file :resource-link :image :audio})

(def Metadata [:map-of [:or :string :keyword] :any])

(def ^:private common
  [[:media-type {:optional true} :string]
   [:filename {:optional true} :string]
   [:metadata {:optional true} Metadata]])

(def ContentBlock
  [:multi {:dispatch :content/kind}
   [:text (into [:map [:content/kind [:= :text]] [:text :string]] common)]
   [:data (into [:map [:content/kind [:= :data]] [:data :any]] common)]
   [:file (into [:map [:content/kind [:= :file]]
                 [:bytes {:optional true} :string]          ; base64
                 [:uri {:optional true} :string]]
                common)]
   [:resource-link (into [:map [:content/kind [:= :resource-link]] [:uri :string] [:name {:optional true} :string]] common)]
   [:image (into [:map [:content/kind [:= :image]] [:bytes :string]] common)]
   [:audio (into [:map [:content/kind [:= :audio]] [:bytes :string]] common)]])

(defn text [s] {:content/kind :text :text s})
(defn data [v] {:content/kind :data :data v})
(defn file-bytes [b64 media-type] {:content/kind :file :bytes b64 :media-type media-type})
(defn file-uri [uri media-type] (cond-> {:content/kind :file :uri uri} media-type (assoc :media-type media-type)))

(defmulti block->text
  "Best-effort plain-text rendering of a block (for logs, shouts, fallbacks).
  Open: a new kind adds a defmethod."
  :content/kind)

(defmethod block->text :text [b] (:text b))
(defmethod block->text :resource-link [b] (:uri b))
(defmethod block->text :file [b] (or (:uri b) (str "<" (or (:media-type b) "file") ">")))
(defmethod block->text :default [b] (str "<" (name (:content/kind b)) ">"))
