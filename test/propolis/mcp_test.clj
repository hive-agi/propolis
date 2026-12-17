(ns propolis.mcp-test
  "Trifectas over the MCP context: revisions, methods, schema, results. The
  oracles are the official ones: the method sets of each schema.ts union and
  the 44 official 2026-07-28 schema examples (spec commit 2bbace5), as a
  committed EDN fixture."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hive-schemas.test :refer [deftrifecta-from-schema]]
            [hive-test.golden :as golden]
            [hive-test.trifecta :refer [deftrifecta]]
            [malli.core :as m]
            [malli.generator :as mg]
            [propolis.core.errors :as errors]
            [propolis.core.jsonrpc :as rpc]
            [propolis.mcp.methods :as mm]
            [propolis.mcp.results :as r]
            [propolis.mcp.revisions :as rev]
            [propolis.mcp.schema :as s]))

(def examples (edn/read-string (slurp "test/golden/mcp/spec-examples-2026-07-28.edn")))
(def gen-rev (gen/elements rev/ordered))
(def newest-first (comparator (fn [a b] (pos? (compare a b)))))

;; ---------------------------------------------------------------------------
;; Revisions

(deftest revision-table
  (is (= ["2024-11-05" "2025-03-26" "2025-06-18" "2025-11-25" "2026-07-28"] rev/ordered))
  (is (= "2026-07-28" rev/latest))
  (is (= {"2024-11-05" :legacy "2025-03-26" :legacy "2025-06-18" :legacy "2025-11-25" :legacy "2026-07-28" :modern}
         (into {} (map (juxt identity rev/era)) rev/ordered)))
  (testing "what 2026-07-28 removed and added"
    (is (not-any? #(rev/feature? "2026-07-28" %) [:initialize :ping :resource-subscribe :tasks]))
    (is (every? #(rev/feature? "2026-07-28" %) [:discover :result-type :cacheable-results :input-required-result])))
  (is (= -32602 (get-in rev/revisions ["2026-07-28" :resource-not-found])))
  (is (nil? (rev/era "1900-01-01"))))

(def negotiate-cases
  {"init supported" [["2025-06-18" "2025-03-26"] :initialize "2025-03-26"]
   "init unknown -> newest legacy" [["2026-07-28" "2025-06-18" "2024-11-05"] :initialize "2099-01-01"]
   "init on modern-only server" [["2026-07-28"] :initialize "2025-06-18"]
   "meta supported" [["2026-07-28" "2025-11-25"] :meta "2026-07-28"]
   "meta legacy refused" [["2026-07-28" "2025-11-25"] :meta "2025-11-25"]
   "meta unknown" [["2026-07-28"] :meta "1900-01-01"]})

(def Negotiated [:or (into [:enum] rev/ordered)
                 [:map [:propolis/error [:= :mcp/unsupported-protocol-version]] [:code [:= -32022]]
                  [:data s/UnsupportedProtocolVersionData]]])

(deftrifecta negotiate rev/negotiate
  {:golden-path "test/golden/mcp/negotiate.edn" :cases negotiate-cases :apply? true
   :gen (gen/tuple (gen/fmap (fn [vs] (vec (sort newest-first (distinct vs)))) (gen/vector gen-rev 1 5))
                   (gen/elements [:initialize :meta])
                   (gen/one-of [gen-rev (gen/return "1900-01-01")]))
   :pred (m/validator Negotiated)
   :mutations [["always-latest" (fn [& _] rev/latest)]
               ["echo" (fn [_ _ req] req)]
               ["meta-accepts-legacy" (fn [sup via req] (if (some #{req} sup) req (rev/negotiate sup via req)))]
               ["init-errors" (fn [sup _ req] (rev/negotiate sup :meta req))]]})

(defspec negotiate-never-agrees-on-an-unsupported-version 200
  (prop/for-all [sup (gen/vector gen-rev 0 5) via (gen/elements [:initialize :meta]) req gen-rev]
    (let [v (rev/negotiate sup via req)]
      (if (errors/error? v)
        (= {:supported (vec sup) :requested req} (:data v))
        (and (some #{v} sup) (= (if (= :meta via) :modern :legacy) (rev/era v)))))))

(deftest negotiate-error-is-the-official-wire-error
  (let [e (rev/negotiate ["2026-07-28" "2025-11-25"] :meta "1900-01-01")]
    (is (m/validate rpc/ErrorResponse (errors/->jsonrpc 1 e)))
    (is (= (get examples "UnsupportedProtocolVersionError/unsupported-version") (errors/->jsonrpc 1 e)))))

;; ---------------------------------------------------------------------------
;; Methods

(deftest methods-per-revision
  (is (= #{"initialize" "ping" "logging/setLevel" "notifications/initialized" "resources/subscribe" "resources/unsubscribe"
           "notifications/roots/list_changed" "sampling/createMessage" "roots/list"}
         (into #{} (remove (mm/methods-in "2026-07-28")) (mm/methods-in "2024-11-05"))))
  (is (= #{"server/discover" "subscriptions/listen" "notifications/subscriptions/acknowledged"}
         (into #{} (remove (mm/methods-in "2025-11-25")) (mm/methods-in "2026-07-28"))))
  (is (= #{"skills/list" "skills/get"} (mm/extension-methods "io.modelcontextprotocol/skills")))
  (is (= "io.modelcontextprotocol/skills" (mm/extension-of "skills/get")))
  (is (nil? (mm/extension-of "tools/call")))
  (is (= :skills/list (mm/kw-of "skills/list")))
  (is (= :tools/call (mm/kw-of "tools/call") (mm/by-name "tools/call")))
  (is (nil? (mm/by-name "skills/list")) "by-name stays the core table it was before extensions")
  (is (nil? (mm/kw-of "vendor/custom")))
  (is (every? #(= (mm/methods-in %) (mm/core-methods-in %)) rev/ordered) "core-methods-in is an alias")
  (is (= 24 (count (mm/methods-in "2024-11-05")) (count (mm/methods-in "2025-03-26"))))
  (is (= 25 (count (mm/methods-in "2025-06-18"))))
  (is (= 31 (count (mm/methods-in "2025-11-25"))))
  (is (= 18 (count (mm/methods-in "2026-07-28"))))
  (is (every? #(mm/input-request? "2026-07-28" %) ["sampling/createMessage" "roots/list" "elicitation/create"]))
  (is (not (mm/input-request? "2025-06-18" "roots/list")))
  (is (= #{"notifications/cancelled"} (into #{} (filter mm/notification?) (mm/served-by "2026-07-28" :server))))
  (is (= "tools/call" (mm/method-name :tools/call)))
  (is (= :server/discover (mm/by-name "server/discover"))))

(golden/deftest-golden methods-golden "test/golden/mcp/methods.edn"
  (into (sorted-map) (for [v rev/ordered] [v {:server (mm/served-by v :server) :client (mm/served-by v :client)}])))

;; ---------------------------------------------------------------------------
;; Schemas against the official examples

(def example-contract
  {"CallToolResult" :call-tool-result "CallToolRequestParams" :call-tool-request-params
   "DiscoverResult" :discover-result "InputRequiredResult" :input-required-result
   "ReadResourceResult" :read-resource-result "Resource" :resource "Tool" :tool
   "TextContent" :content-block "ImageContent" :content-block "AudioContent" :content-block
   "ResourceLink" :content-block "EmbeddedResource" :content-block})

(defn- example-schema [t]
  (case t
    "ClientCapabilities" s/ClientCapabilities
    "ServerCapabilities" s/ServerCapabilities
    ("HeaderMismatchError" "MissingRequiredClientCapabilityError" "UnsupportedProtocolVersionError") rpc/ErrorResponse
    (s/schema-for (example-contract t) "2026-07-28")))

(deftest official-examples-validate
  (is (= 44 (count examples)))
  (doseq [[k v] examples]
    (is (m/validate (example-schema (first (str/split k #"/"))) v) k)))

(deftest error-examples-carry-our-codes
  (is (= -32020 (errors/code-of :mcp/header-mismatch) (get-in examples ["HeaderMismatchError/header-mismatch" :error :code])))
  (is (= -32021 (errors/code-of :mcp/missing-required-client-capability)
         (get-in examples ["MissingRequiredClientCapabilityError/missing-elicitation-capability" :error :code])))
  (is (m/validate s/MissingRequiredClientCapabilityData
                  (get-in examples ["MissingRequiredClientCapabilityError/missing-elicitation-capability" :error :data]))))

(deftest extension-methods-are-in-no-union-and-never-dropped
  (testing "methods-in and served-by keep their meaning: core unions only"
    (doseq [r rev/ordered m (mm/extension-methods "io.modelcontextprotocol/skills")]
      (is (not (contains? (mm/methods-in r) m)) [r m])
      (is (not (contains? (mm/served-by r :server) m)) [r m])))
  (testing "bb-mcp's pattern: a method the table knows but the revision lacks is refused"
    (doseq [r rev/ordered m ["skills/list" "skills/get"]]
      (is (not (and (contains? mm/by-name m) (not (contains? (mm/methods-in r) m))))
          (str "bb-mcp's (by-name and not methods-in) idiom must not refuse " m " in " r))
      (is (false? (mm/dropped-in? r m)) [r m]))))

(deftest dropped-in-is-the-core-revision-gap
  (is (true? (mm/dropped-in? "2026-07-28" "initialize")))
  (is (true? (mm/dropped-in? "2026-07-28" "ping")))
  (is (true? (mm/dropped-in? "2024-11-05" "server/discover")))
  (is (false? (mm/dropped-in? "2025-11-25" "initialize")))
  (is (false? (mm/dropped-in? "2026-07-28" "tools/call")))
  (is (false? (mm/dropped-in? "2026-07-28" "vendor/custom")) "unknown methods go to the server's handler")
  (doseq [r rev/ordered [k {:keys [method extension]}] mm/methods]
    (is (= (and (nil? extension) (not (contains? (mm/methods-in r) method)))
           (mm/dropped-in? r method))
        [r k])))

(deftest skills-contracts-hold-in-every-revision
  (doseq [c [:skill :list-skills-request-params :get-skill-request-params :list-skills-result :get-skill-result]
          r rev/ordered]
    (is (= (s/schema-for c "2026-07-28") (s/schema-for c r)) [c r]))
  (is (nil? (s/schema-for :skill "1900-01-01")))
  (is (m/validate (s/schema-for :list-skills-result "2026-07-28")
                  {:skills [] :resultType "complete" :ttlMs 0 :cacheScope "private"}))
  (is (not (m/validate s/SkillResource {:uri "skill://a/SKILL.md" :digest "sha256:ABC" :size 1}))))

(deftest schema-for-narrows
  (is (nil? (s/schema-for :initialize-result "2026-07-28")))
  (is (nil? (s/schema-for :discover-result "2025-11-25")))
  (is (nil? (s/schema-for :tool "1900-01-01")))
  (let [legacy (s/schema-for :call-tool-result "2025-06-18")
        old (s/schema-for :call-tool-result "2024-11-05")
        modern (s/schema-for :call-tool-result "2026-07-28")]
    (is (m/validate legacy {:content [] :structuredContent {:a 1}}))
    (is (not (m/validate legacy {:content [] :structuredContent [1 2]})) "an object before 2026-07-28")
    (is (m/validate modern {:resultType "complete" :content [] :structuredContent [1 2]}))
    (is (not (m/validate modern {:content []})) "resultType required in the modern era")
    (is (not (m/validate old {:content [{:type "audio" :data "x" :mimeType "a"}]})) "no audio in 2024-11-05")
    (is (not (m/validate old {:content [] :structuredContent {:a 1}})) "no structuredContent in 2024-11-05"))
  (is (not (m/validate (s/schema-for :read-resource-result "2026-07-28") {:resultType "complete" :contents []}))
      "cacheable: ttlMs and cacheScope required"))

(defspec every-contract-generates-valid-values 30
  (prop/for-all [c (gen/elements s/contracts) v gen-rev]
    (if-let [sch (s/schema-for c v)]
      (every? (m/validator sch) (mg/sample sch {:size 3}))
      true)))

(deftest tool-annotations-hints
  (is (= [:readOnlyHint :destructiveHint :idempotentHint :openWorldHint] s/annotation-hints))
  (is (= (set s/annotation-hints) (disj (set (map first (m/children (m/schema s/ToolAnnotations)))) :title))))

;; ---------------------------------------------------------------------------
;; Results

(def text-block {:type "text" :text "ok"})

(deftrifecta-from-schema call-tool-result-2026 r/call-tool-result
  {:in [:cat [:= "2026-07-28"] [:vector {:max 2} (s/schema-for :content-block "2026-07-28")]
        [:map [:structured {:optional true} [:or :int :string [:map-of :keyword :int]]] [:error? {:optional true} :boolean]]]
   :out (s/schema-for :call-tool-result "2026-07-28")
   :rel (fn [[_ content {:keys [structured error?]}] out]
          (and (= content (:content out)) (= "complete" (:resultType out))
               (= (boolean error?) (boolean (:isError out)))
               (= structured (:structuredContent out))))})

(deftrifecta call-tool-result r/call-tool-result
  {:golden-path "test/golden/mcp/call-tool-result.edn" :apply? true
   :cases (into (sorted-map)
                (for [v rev/ordered [l o] {"ok map" {:structured {:a 1}} "ok scalar" {:structured 7}
                                           "error" {:error? true} "meta" {:meta {:k "v"}}}]
                  [(str v " " l) [v [text-block] o]]))
   :gen (gen/tuple gen-rev (gen/return [text-block])
                   (gen/hash-map :structured (gen/one-of [gen/small-integer (gen/return {:a 1})]) :error? gen/boolean))
   :pred (fn [out] (some #(m/validate (s/schema-for :call-tool-result %) out) rev/ordered))
   :mutations [["always-result-type" (fn [v c o] (assoc (r/call-tool-result v c o) :resultType "complete"))]
               ["scalar-unwrapped" (fn [v c o] (cond-> (r/call-tool-result v c o) (:structured o) (assoc :structuredContent (:structured o))))]
               ["no-is-error" (fn [v c o] (dissoc (r/call-tool-result v c o) :isError))]]})

(deftest results-validate-per-revision
  (doseq [v rev/ordered]
    (is (m/validate (s/schema-for :read-resource-result v) (r/read-resource-result v [{:uri "u" :text "t"}])) v)
    (is (m/validate (s/schema-for :list-tools-result v) (r/list-tools-result v [{:name "t" :inputSchema {:type "object"}}] {:next-cursor "c"})) v)
    (if (= :legacy (rev/era v))
      (is (m/validate (s/schema-for :initialize-result v) (r/initialize-result v {:tools {}} {:name "s" :version "1"} "hi")) v)
      (is (nil? (r/initialize-result v {} {:name "s" :version "1"})))))
  (is (m/validate (s/schema-for :discover-result "2026-07-28")
                  (r/discover-result ["2026-07-28" "2025-11-25"] {:tools {}}
                                     {:instructions "i" :server-info {:name "s" :version "1"} :ttl-ms 60000 :cache-scope "public"}))))

(golden/deftest-golden results-golden "test/golden/mcp/results.edn"
  {"read 2025-06-18" (r/read-resource-result "2025-06-18" [{:uri "u" :text "t" :mimeType "application/json"}])
   "read 2026-07-28" (r/read-resource-result "2026-07-28" [{:uri "u" :text "t"}] {:ttl-ms 1000 :cache-scope "public"})
   "initialize 2025-06-18" (r/initialize-result "2025-06-18" {:tools {:listChanged true} :resources {}} {:name "autonomous" :version "1"} "hi")
   "discover" (r/discover-result ["2026-07-28"] {:tools {}} {:server-info {:name "s" :version "1"}})
   "not found 2025-11-25" (r/resource-not-found "2025-11-25" "file:///x")
   "not found 2026-07-28" (r/resource-not-found "2026-07-28" "file:///x")})

(deftest resource-not-found-codes
  (is (= -32002 (:code (r/resource-not-found "2025-11-25" "u"))))
  (is (= -32602 (:code (r/resource-not-found "2026-07-28" "u"))))
  (is (= {:uri "u"} (:data (r/resource-not-found "2026-07-28" "u")))))
