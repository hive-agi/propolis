(ns propolis.core.content-test
  "Trifectas over propolis.core.content. Constructors are schema-derived; the
  four projections are pinned by goldens over every kind (including the
  :propolis/unsupported markers) and by round-trip properties over
  malli-generated blocks."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hive-schemas.test :refer [deftrifecta-from-schema]]
            [hive-test.mutation :refer [deftest-mutations]]
            [hive-test.trifecta :refer [deftrifecta]]
            [malli.core :as m]
            [malli.generator :as mg]
            [propolis.core.content :as c]
            [clojure.edn :as edn]
            [propolis.mcp.schema :as mcp-schema]))

(def s [:string {:min 1 :max 8}])
(def valid-block? (m/validator c/ContentBlock))

(deftest kinds-and-schema
  (is (= #{:text :data :file :resource-link :resource :image :audio} c/kinds))
  (is (= c/kinds (set (map first (m/children (m/schema c/ContentBlock))))) "the schema covers every kind")
  (is (= [:text :raw :url :data] c/a2a-part-members))
  (is (not (valid-block? {:content/kind :text})) "text needs :text")
  (is (not (valid-block? {:content/kind :image :bytes 1})))
  (is (not (valid-block? {:content/kind :video :bytes "x"})) "closed dispatch"))

;; ---------------------------------------------------------------------------
;; Constructors

(deftrifecta-from-schema text c/text
  {:in :string :out [:and c/ContentBlock [:map [:content/kind [:= :text]]]]
   :rel (fn [x b] (= {:content/kind :text :text x} b))})

(deftrifecta-from-schema data c/data
  {:in [:or :int :string [:map-of :keyword :int]] :out [:and c/ContentBlock [:map [:content/kind [:= :data]]]]
   :rel (fn [x b] (= {:content/kind :data :data x} b))})

(deftrifecta-from-schema file-bytes c/file-bytes
  {:in [:cat s s] :out [:and c/ContentBlock [:map [:content/kind [:= :file]] [:bytes :string] [:media-type :string]]]
   :rel (fn [[b mt] blk] (= {:content/kind :file :bytes b :media-type mt} blk))})

(deftrifecta-from-schema file-uri-1 c/file-uri
  {:in [:cat s] :out [:and c/ContentBlock [:map [:content/kind [:= :file]] [:uri :string]]]
   :rel (fn [[u] b] (= {:content/kind :file :uri u} b))})

(deftrifecta-from-schema file-uri-2 c/file-uri
  {:in [:cat s [:maybe s]] :out [:and c/ContentBlock [:map [:content/kind [:= :file]] [:uri :string]]]
   :rel (fn [[u mt] b] (= (cond-> {:content/kind :file :uri u} mt (assoc :media-type mt)) b))})

;; ---------------------------------------------------------------------------
;; Golden fixtures: one block per kind, with and without the common keys

(def blocks
  {"text" (c/text "hi")
   "text with common" {:content/kind :text :text "hi" :media-type "text/plain" :filename "a.txt" :metadata {:k 1}}
   "data" (c/data {:a 1})
   "data with media" {:content/kind :data :data [1 2] :media-type "application/json"}
   "file bytes" (c/file-bytes "aGk=" "text/plain")
   "file bytes named" (assoc (c/file-bytes "aGk=" "text/plain") :filename "a.txt")
   "file uri" (c/file-uri "https://x/a.pdf" "application/pdf")
   "file uri bare" (c/file-uri "https://x/a.pdf")
   "file uri named" {:content/kind :file :uri "file:///a" :filename "a"}
   "image" {:content/kind :image :bytes "aW1n" :media-type "image/png"}
   "audio" {:content/kind :audio :bytes "YXU=" :media-type "audio/wav" :metadata {:m 1}}
   "resource-link" {:content/kind :resource-link :uri "file:///r" :name "r"}
   "resource-link no name" {:content/kind :resource-link :uri "file:///r" :filename "f"}
   "resource-link bare" {:content/kind :resource-link :uri "file:///r"}
   "resource" {:content/kind :resource :uri "file:///r" :text "body"}
   "unknown kind" {:content/kind :video :bytes "x"}})

(deftrifecta to-a2a-part c/->a2a-part
  {:golden-path "test/golden/content/to-a2a-part.edn" :cases blocks
   :gen (mg/generator c/ContentBlock) :pred map?
   :mutations [["drops-common" #(select-keys (c/->a2a-part %) c/a2a-part-members)]
               ["file-always-raw" #(if (= :file (:content/kind %)) {:raw (:bytes %)} (c/->a2a-part %))]
               ["no-unsupported" #(dissoc (c/->a2a-part %) :propolis/unsupported)]]})

(def parts
  {"text" {:text "hi"} "text full" {:text "hi" :mediaType "text/plain" :filename "f" :metadata {:a 1}}
   "data" {:data {:a 1}} "url" {:url "https://x" :mediaType "application/pdf"}
   "raw" {:raw "aGk=" :filename "a.txt"} "none" {} "two members" {:text "a" :data 1}
   "nil member" {:text nil} "0.3 shape" {:kind "file" :file {:uri "u"}}
   "extra keys" {:text "a" :other 1}})

(deftrifecta a2a-part-to-block c/a2a-part->block
  {:golden-path "test/golden/content/a2a-part-to-block.edn" :cases parts
   :gen (gen/map (gen/elements (conj c/a2a-part-members :mediaType :x)) gen/string-alphanumeric {:max-elements 4})
   :pred #(or (nil? %) (valid-block? %))
   :mutations [["accepts-two" (fn [p] (or (c/a2a-part->block p) (c/a2a-part->block (select-keys p [:text]))))]
               ["drops-common" #(some-> (c/a2a-part->block %) (select-keys [:content/kind :text :data :uri :bytes]))]
               ["url-is-resource-link" #(let [b (c/a2a-part->block %)] (if (:uri b) (assoc b :content/kind :resource-link) b))]]})

(deftrifecta to-acp-block c/->acp-block
  {:golden-path "test/golden/content/to-acp-block.edn" :cases blocks
   :gen (mg/generator c/ContentBlock) :pred map?
   :mutations [["text-keeps-common" #(if (= :text (:content/kind %)) (assoc (c/->acp-block %) :mimeType "x") (c/->acp-block %))]
               ["file-bytes-as-image" #(if (and (= :file (:content/kind %)) (:bytes %)) {:type "image" :data (:bytes %)} (c/->acp-block %))]
               ["link-name-is-uri" #(let [b (c/->acp-block %)] (if (:name b) (assoc b :name (:uri b)) b))]]})

(def acp-blocks
  {"text" {:type "text" :text "hi"}
   "image" {:type "image" :data "aGk=" :mimeType "image/png"}
   "audio" {:type "audio" :data "YXU=" :mimeType "audio/wav"}
   "image no mime" {:type "image" :data "aGk="}
   "resource_link" {:type "resource_link" :uri "file:///a" :name "a" :mimeType "text/plain"}
   "resource_link no name" {:type "resource_link" :uri "file:///a"}
   "resource text" {:type "resource" :resource {:uri "file:///r" :text "t" :mimeType "text/plain"}}
   "resource blob" {:type "resource" :resource {:uri "file:///r" :blob "Ymxi"}}
   "unknown" {:type "video" :data "x"}
   "no type" {:text "x"}})

(deftrifecta acp-block-to-block c/acp-block->block
  {:golden-path "test/golden/content/acp-block-to-block.edn" :cases acp-blocks
   :gen (gen/elements (vals acp-blocks)) :pred map?
   :mutations [["drops-mime" #(dissoc (c/acp-block->block %) :media-type)]
               ["resource-loses-blob" #(dissoc (c/acp-block->block %) :bytes)]
               ["image-is-file" #(let [b (c/acp-block->block %)] (if (= :image (:content/kind b)) (assoc b :content/kind :file) b))]]})

(deftrifecta block-to-text c/block->text
  {:golden-path "test/golden/content/block-to-text.edn" :cases blocks
   :gen (mg/generator c/ContentBlock) :pred string?
   :mutations [["always-placeholder" #(str "<" (name (:content/kind %)) ">")]
               ["link-placeholder" #(if (= :resource-link (:content/kind %)) "<resource-link>" (c/block->text %))]]})

;; ---------------------------------------------------------------------------
;; Round trips

(def a2a-block-schema
  "The neutral blocks A2A can carry losslessly: text, data, file."
  [:or
   [:map [:content/kind [:= :text]] [:text :string] [:media-type {:optional true} s] [:filename {:optional true} s]]
   [:map [:content/kind [:= :data]] [:data [:or :int :string]] [:media-type {:optional true} s]]
   [:map [:content/kind [:= :file]] [:bytes s] [:media-type {:optional true} s] [:filename {:optional true} s]]
   [:map [:content/kind [:= :file]] [:uri s] [:media-type {:optional true} s] [:filename {:optional true} s]]])

(defspec a2a-part-round-trip 200
  (prop/for-all [b (mg/generator a2a-block-schema)]
    (= b (c/a2a-part->block (c/->a2a-part b)))))

(def acp-wire-schema
  [:or
   [:map [:type [:= "text"]] [:text :string]]
   [:map [:type [:enum "image" "audio"]] [:data s] [:mimeType {:optional true} s]]
   [:map [:type [:= "resource_link"]] [:uri s] [:name s] [:mimeType {:optional true} s]]])

(defspec acp-block-round-trip 200
  (prop/for-all [w (mg/generator acp-wire-schema)]
    (= w (c/->acp-block (c/acp-block->block w)))))

(defspec projections-are-total 200
  (prop/for-all [b (mg/generator c/ContentBlock)]
    (and (map? (c/->a2a-part b)) (map? (c/->acp-block b)) (string? (c/block->text b)))))

(deftest unsupported-is-said-never-dropped
  (is (= {:propolis/unsupported :data} (c/->acp-block (c/data 1))))
  (is (= {:propolis/unsupported :file} (c/->acp-block (c/file-bytes "aGk=" "text/plain"))))
  (is (= {:propolis/unsupported :resource} (c/->a2a-part {:content/kind :resource :uri "u"})))
  (is (= {:propolis/unsupported "video"} (c/acp-block->block {:type "video"}))))

;; ---------------------------------------------------------------------------
;; MCP content

(def mcp-block-2026 (m/validator (mcp-schema/schema-for :content-block "2026-07-28")))

(deftrifecta to-mcp-content c/->mcp-content
  {:golden-path "test/golden/content/to-mcp-content.edn" :cases blocks
   :gen (mg/generator c/ContentBlock)
   :pred #(or (contains? % :propolis/unsupported) (mcp-block-2026 %))
   :mutations [["text-keeps-mime" #(if (= :text (:content/kind %)) (assoc (c/->mcp-content %) :mimeType "x") (c/->mcp-content %))]
               ["file-bytes-as-image" #(if (and (= :file (:content/kind %)) (:bytes %)) {:type "image" :data (:bytes %)} (c/->mcp-content %))]
               ["drops-meta" #(dissoc (c/->mcp-content %) :_meta)]
               ["resource-as-link" #(if (= :resource (:content/kind %)) {:type "resource_link" :uri (:uri %) :name (:uri %)} (c/->mcp-content %))]]})

(def mcp-blocks
  {"text" {:type "text" :text "hi"}
   "text with meta" {:type "text" :text "hi" :_meta {:k 1}}
   "image" {:type "image" :data "aGk=" :mimeType "image/png"}
   "audio" {:type "audio" :data "YXU=" :mimeType "audio/wav"}
   "resource_link" {:type "resource_link" :uri "file:///a" :name "a" :mimeType "text/plain"}
   "resource text" {:type "resource" :resource {:uri "file:///r" :text "t" :mimeType "text/plain"}}
   "resource blob" {:type "resource" :resource {:uri "file:///r" :blob "Ymxi"}}
   "annotated text" {:type "text" :text "hi" :annotations {:audience ["user"] :priority 0.5}}
   "unknown" {:type "video" :data "x"}
   "no type" {:text "x"}})

(deftrifecta mcp-content-to-block c/mcp-content->block
  {:golden-path "test/golden/content/mcp-content-to-block.edn" :cases mcp-blocks
   :gen (gen/elements (vals mcp-blocks)) :pred map?
   :mutations [["drops-mime" #(dissoc (c/mcp-content->block %) :media-type)]
               ["resource-loses-blob" #(dissoc (c/mcp-content->block %) :bytes)]
               ["drops-meta" #(dissoc (c/mcp-content->block %) :metadata)]
               ["image-is-file" #(let [b (c/mcp-content->block %)] (if (= :image (:content/kind b)) (assoc b :content/kind :file) b))]]})

(def mcp-wire-schema
  "The MCP blocks neutral content carries losslessly: no annotations, no
  icons/title/description/size on a link, no _meta inside resource contents."
  [:or
   [:map [:type [:= "text"]] [:text :string] [:_meta {:optional true} [:map-of :keyword :int]]]
   [:map [:type [:enum "image" "audio"]] [:data s] [:mimeType s] [:_meta {:optional true} [:map-of :keyword :int]]]
   [:map [:type [:= "resource_link"]] [:uri s] [:name s] [:mimeType {:optional true} s]]
   [:map [:type [:= "resource"]] [:resource [:or [:map [:uri s] [:text s] [:mimeType {:optional true} s]]
                                             [:map [:uri s] [:blob s] [:mimeType {:optional true} s]]]]]])

(defspec mcp-content-round-trip 200
  (prop/for-all [w (mg/generator mcp-wire-schema)]
    (= w (c/->mcp-content (c/mcp-content->block w)))))

(defspec mcp-projection-is-valid-or-says-unsupported 200
  (prop/for-all [b (mg/generator c/ContentBlock)]
    (let [o (c/->mcp-content b)]
      (or (contains? o :propolis/unsupported) (mcp-block-2026 o)))))

(deftest mcp-meta-is-a-json-object-or-absent
  (doseq [[md expected] [[{:* ()} {:* []}]
                         [{"" ()} {"" []}]
                         [{:a '(1 (2))} {:a [1 [2]]}]
                         [{:a #{1}} {:a [1]}]
                         [{:a :k/v} {:a "k/v"}]
                         [{:a {"b" [nil true 1.5]}} {:a {"b" [nil true 1.5]}}]
                         [{:a 1.5M :b 1/2} {:a 1.5 :b 0.5}]
                         [{} {}]
                         [{1 2} nil]
                         [{:a {1 2}} nil]
                         [{:a ['sym]} nil]
                         [{:a ##NaN} nil]
                         [{:a ##Inf} nil]]
          block [{:content/kind :text :text "hi"}
                 {:content/kind :image :bytes "aW1n" :media-type "image/png"}
                 {:content/kind :resource-link :uri "file:///r"}
                 {:content/kind :file :uri "file:///r"}
                 {:content/kind :resource :uri "file:///r" :text "body"}]]
    (let [o (c/->mcp-content (assoc block :metadata md))]
      (testing (pr-str md (:content/kind block))
        (is (= expected (:_meta o)))
        (is (mcp-block-2026 o))))))

(defspec any-metadata-projects-to-valid-mcp 500
  (prop/for-all [md (gen/map gen/any-equatable gen/any-equatable {:max-elements 4})]
    (mcp-block-2026 (c/->mcp-content {:content/kind :text :text "hi" :metadata md}))))

(deftest mcp-official-examples-round-trip
  (let [ex (edn/read-string (slurp "test/golden/mcp/spec-examples-2026-07-28.edn"))]
    (doseq [k ["TextContent/text-content" "AudioContent/audio-wav-content" "ResourceLink/file-resource-link"]]
      (let [w (ex k) b (c/mcp-content->block w)]
        (is (not (contains? b :propolis/unsupported)) k)
        (is (mcp-block-2026 (c/->mcp-content b)) k)))))

;; The multimethods are open seams; their kind tables must stay complete.
(deftest dispatch-tables
  (is (= (conj c/kinds :default) (conj (set (keys (methods c/->a2a-part))) :resource)))
  (is (= #{:text :image :audio :resource-link :file :default} (set (keys (methods c/->acp-block)))))
  (is (= #{"text" "image" "audio" "resource_link" "resource" :default} (set (keys (methods c/acp-block->block)))))
  (is (= #{:text :resource-link :default} (set (keys (methods c/block->text)))))
  (is (= #{:text :image :audio :resource-link :file :resource :default} (set (keys (methods c/->mcp-content)))))
  (is (= #{"text" "image" "audio" "resource_link" "resource" :default} (set (keys (methods c/mcp-content->block))))))
