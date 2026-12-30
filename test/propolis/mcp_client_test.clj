(ns propolis.mcp-client-test
  "Trifectas over the MCP client side: list-resources-result, the request
  builders of propolis.mcp.requests and the Streamable HTTP header rules of
  propolis.mcp.http. Oracles: the official 2026-07-28 schema examples and
  the transport documents, both at `spec-commit`."
  (:require [clojure.edn :as edn]
            [clojure.set :as set]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hive-test.golden :as golden]
            [hive-test.trifecta :refer [deftrifecta]]
            [malli.core :as m]
            [propolis.core.errors :as errors]
            [propolis.core.jsonrpc :as rpc]
            [propolis.mcp.http :as http]
            [propolis.mcp.methods :as mm]
            [propolis.mcp.requests :as q]
            [propolis.mcp.results :as r]
            [propolis.mcp.revisions :as rev]
            [propolis.mcp.schema :as s]))

(def spec-commit
  "github.com/modelcontextprotocol/modelcontextprotocol, the commit every
  oracle below is read from: schema/<revision>/schema.ts,
  docs/specification/<revision>/basic/transports.mdx (2025-03-26, 2025-06-18,
  2025-11-25) and docs/specification/2026-07-28/basic/transports/streamable-http.mdx."
  "450c57594cee209b626f2fa339f621eeb5caec3e")

(def examples (edn/read-string (slurp "test/golden/mcp/spec-examples-2026-07-28.edn")))
(def gen-rev (gen/elements rev/ordered))
(def client-info {:name "ExampleClient" :version "1.0.0"})
(def caps {:roots {:listChanged true}})

;; ---------------------------------------------------------------------------
;; list-resources-result

(def resource {:uri "file:///a.txt" :name "a.txt" :mimeType "text/plain"})

(deftrifecta list-resources-result r/list-resources-result
  {:golden-path "test/golden/mcp/list-resources-result.edn" :apply? true
   :cases (into (sorted-map)
                (for [v rev/ordered [l o] {"plain" {} "cursor" {:next-cursor "c2"}
                                           "cached" {:ttl-ms 60000 :cache-scope "public"}}]
                  [(str v " " l) [v [resource] o]]))
   :gen (gen/tuple gen-rev (gen/return [resource])
                   (gen/hash-map :next-cursor (gen/elements ["c" "d"]) :ttl-ms gen/nat
                                 :cache-scope (gen/elements s/cache-scopes)))
   :pred (fn [out] (some #(m/validate (s/schema-for :list-resources-result %) out) rev/ordered))
   :mutations [["never-result-type" (fn [v rs o] (dissoc (r/list-resources-result v rs o) :resultType))]
               ["drops-cursor" (fn [v rs o] (dissoc (r/list-resources-result v rs o) :nextCursor))]
               ["always-cached" (fn [v rs o] (assoc (r/list-resources-result v rs o) :ttlMs 0 :cacheScope "private"))]]})

(defspec list-resources-result-validates-in-its-revision 100
  (prop/for-all [v gen-rev cursor (gen/one-of [(gen/return nil) gen/string-alphanumeric])]
    (let [out (r/list-resources-result v [resource] {:next-cursor cursor})]
      (and (m/validate (s/schema-for :list-resources-result v) out)
           (= (= :modern (rev/era v)) (contains? out :resultType) (contains? out :ttlMs))))))

(deftest list-resources-result-mirrors-list-tools-result
  (doseq [v rev/ordered]
    (let [o {:next-cursor "c" :ttl-ms 5 :cache-scope "public"}]
      (is (= (dissoc (r/list-tools-result v [] o) :tools)
             (dissoc (r/list-resources-result v [] o) :resources)) v))))

;; ---------------------------------------------------------------------------
;; Request builders

(def builders
  "builder label -> [(fn [id revision opts] request-or-nil) params contract]."
  {"initialize" [(fn [id v _] (q/initialize-request id v caps client-info)) :initialize-request-params]
   "tools/list" [(fn [id v o] (q/list-tools-request id v o)) :paginated-request-params]
   "resources/list" [(fn [id v o] (q/list-resources-request id v o)) :paginated-request-params]
   "tools/call" [(fn [id v o] (q/call-tool-request id v "get_weather" {:location "New York"} o)) :call-tool-request-params]
   "resources/read" [(fn [id v o] (q/read-resource-request id v "file:///a.txt" o)) :read-resource-request-params]})

(def gen-opts
  (gen/let [cursor (gen/elements [nil "c1"])
            info (gen/elements [nil client-info])
            capabilities (gen/elements [nil {} caps])
            meta (gen/elements [nil {:progressToken "p1"}])]
    (cond-> {}
      cursor (assoc :cursor cursor) info (assoc :client-info info)
      capabilities (assoc :capabilities capabilities) meta (assoc :meta meta))))

(defn- valid-request? [revision contract req]
  (let [params-schema (s/schema-for contract revision)
        meta-schema (s/schema-for :request-meta revision)
        params (:params req {})]
    (and (m/validate rpc/Request req)
         (= :request (rpc/classify req))
         (= (:method req) (mm/method-name (mm/kw-of (:method req))))
         (contains? (mm/served-by revision :server) (:method req))
         (m/validate params-schema params)
         (if meta-schema
           (and (m/validate meta-schema (:_meta params))
                (= revision (get-in params [:_meta :io.modelcontextprotocol/protocolVersion])))
           (not (contains? (:_meta params) :io.modelcontextprotocol/protocolVersion))))))

(defspec every-builder-validates-on-every-revision 300
  (prop/for-all [label (gen/elements (keys builders)) v gen-rev id (gen/one-of [gen/nat gen/string-alphanumeric])
                 opts gen-opts]
    (let [[build contract] (builders label)
          req (build id v opts)]
      (if (= "initialize" label)
        (if (= :legacy (rev/era v)) (valid-request? v contract req) (nil? req))
        (valid-request? v contract req)))))

(deftest initialized-notification-is-legacy-only
  (let [n (q/initialized-notification)]
    (is (= :notification (rpc/classify n)))
    (is (= {:jsonrpc "2.0" :method "notifications/initialized"} n))
    (doseq [v rev/ordered]
      (is (= (= :legacy (rev/era v)) (contains? (mm/methods-in v) (:method n))) v))))

(deftest builders-against-the-official-examples
  (testing "tools/call params on 2026-07-28 equal schema/2026-07-28/examples/CallToolRequestParams"
    (is (= (examples "CallToolRequestParams/get-weather-tool-call-params")
           (:params (q/call-tool-request 1 "2026-07-28" "get_weather" {:location "New York"} {:client-info client-info}))))
    (is (= (examples "CallToolRequestParams/tool-call-params-with-progress-token")
           (:params (q/call-tool-request 1 "2026-07-28" "build_simulation" {:city "Micropolis"}
                                         {:client-info client-info :meta {:progressToken "oivaizmir"}})))))
  (testing "resources/read on 2026-07-28 equals the streamable-http.mdx request body"
    (is (= {:jsonrpc "2.0" :id 2 :method "resources/read"
            :params {:uri "file:///projects/myapp/config.json"
                     :_meta {:io.modelcontextprotocol/protocolVersion "2026-07-28"
                             :io.modelcontextprotocol/clientInfo client-info
                             :io.modelcontextprotocol/clientCapabilities {}}}}
           (q/read-resource-request 2 "2026-07-28" "file:///projects/myapp/config.json" {:client-info client-info})))))

(deftest legacy-requests-carry-no-request-meta
  (doseq [v rev/ordered :when (= :legacy (rev/era v))]
    (is (= {:jsonrpc "2.0" :id 1 :method "tools/list"} (q/list-tools-request 1 v)) v)
    (is (= {:jsonrpc "2.0" :id 1 :method "tools/call" :params {:name "t"}} (q/call-tool-request 1 v "t" nil {:client-info client-info})) v)
    (is (= {:progressToken "p"} (get-in (q/read-resource-request 1 v "u" {:meta {:progressToken "p"}}) [:params :_meta])) v)))

(deftest retry-fields-are-sent-on-a-modern-revision-only
  (let [retry {:input-responses {:r1 {:action "accept"}} :request-state "s1"}
        wire {:inputResponses {:r1 {:action "accept"}} :requestState "s1"}]
    (doseq [v rev/ordered
            req [(q/call-tool-request 1 v "t" {} retry) (q/read-resource-request 1 v "u" retry)]]
      (is (= (if (= :modern (rev/era v)) wire {})
             (select-keys (:params req) [:inputResponses :requestState]))
          [v (:method req)]))))

(deftrifecta call-tool-request q/call-tool-request
  {:golden-path "test/golden/mcp/requests.edn" :apply? true
   :cases (into (sorted-map)
                (for [v rev/ordered [l [args o]] {"args" [{:a 1} {}]
                                                  "no args" [nil {}]
                                                  "info+caps" [{:a 1} {:client-info client-info :capabilities caps}]
                                                  "retry" [{:a 1} {:input-responses {:r1 {:action "accept"}} :request-state "s1"}]}]
                  [(str v " " l) [7 v "t" args o]]))
   :gen (gen/tuple gen/nat gen-rev (gen/return "t") (gen/elements [nil {:a 1}]) gen-opts)
   :pred (fn [req] (some #(valid-request? % :call-tool-request-params req) rev/ordered))
   :mutations [["meta-on-legacy" (fn [id v n a o] (assoc-in (q/call-tool-request id v n a o)
                                                            [:params :_meta :io.modelcontextprotocol/protocolVersion] v))]
               ["no-meta-on-modern" (fn [id v n a o] (update (q/call-tool-request id v n a o) :params dissoc :_meta))]
               ["null-arguments" (fn [id v n a o] (assoc-in (q/call-tool-request id v n a o) [:params :arguments] a))]]})

(golden/deftest-golden other-requests-golden "test/golden/mcp/other-requests.edn"
  (into (sorted-map)
        (for [v rev/ordered]
          [v {"initialize" (q/initialize-request 1 v caps client-info)
              "tools/list" (q/list-tools-request 2 v {:cursor "c1"})
              "resources/list" (q/list-resources-request 3 v)
              "resources/read" (q/read-resource-request 4 v "file:///a.txt" {:client-info client-info})}])))

;; ---------------------------------------------------------------------------
;; Streamable HTTP header rules

(deftest header-names
  (is (= "mcp-protocol-version" http/protocol-version-header))
  (is (= "mcp-session-id" http/session-id-header)))

(def header-cases
  (into (sorted-map)
        (for [v rev/ordered [l h] {"absent" nil "match" v "other" "1900-01-01"}]
          [(str v " " l) [v (if (= "match" l) v h)]])))

(deftrifecta protocol-header-problem http/protocol-header-problem
  {:golden-path "test/golden/mcp/http.edn" :cases header-cases :apply? true
   :gen (gen/tuple gen-rev (gen/one-of [(gen/return nil) gen-rev (gen/return "x")]))
   :pred (fn [out] (or (nil? out) (and (errors/error? out) (#{-32600 -32020} (:code out)))))
   :mutations [["never" (constantly nil)]
               ["absent-is-fine" (fn [v h] (when (some? h) (http/protocol-header-problem v h)))]
               ["always-required" (fn [v h] (http/protocol-header-problem "2026-07-28" (if (= v h) "2026-07-28" h)))]]})

(deftest header-rules-per-revision
  (testing "2024-11-05 and 2025-03-26 define no MCP-Protocol-Version header"
    (doseq [v ["2024-11-05" "2025-03-26"] h [nil v "x"]]
      (is (nil? (http/protocol-header-problem v h)) [v h])))
  (testing "2025-06-18, 2025-11-25: a request may omit it; an invalid value is HTTP 400"
    (doseq [v ["2025-06-18" "2025-11-25"]]
      (is (nil? (http/protocol-header-problem v nil)))
      (is (nil? (http/protocol-header-problem v v)))
      (is (= :jsonrpc/invalid-request (:propolis/error (http/protocol-header-problem v "2025-03-26"))))))
  (testing "2026-07-28: required and must match the body, else HeaderMismatch -32020 (HTTP 400)"
    (is (nil? (http/protocol-header-problem "2026-07-28" "2026-07-28")))
    (doseq [h [nil "2025-11-25"]]
      (let [e (http/protocol-header-problem "2026-07-28" h)]
        (is (= -32020 (:code e) (get-in examples ["HeaderMismatchError/header-mismatch" :error :code])))
        (is (= 400 (get-in errors/mcp-errors [(:propolis/error e) :http])))
        (is (m/validate rpc/ErrorResponse (errors/->jsonrpc 1 e)))
        (is (= {:header "mcp-protocol-version" :expected "2026-07-28" :received h} (:data e))))))
  (testing "a revision the table does not know is not judged here"
    (is (nil? (http/protocol-header-problem "1900-01-01" "x"))))
  (is (= {"2024-11-05" nil "2025-03-26" nil "2025-06-18" :optional "2025-11-25" :optional "2026-07-28" :required}
         (into {} (map (juxt identity #(get-in rev/revisions [% :protocol-version-header]))) rev/ordered))))

(defspec a-matching-header-is-never-a-problem 100
  (prop/for-all [v gen-rev]
    (nil? (http/protocol-header-problem v v))))

;; ---------------------------------------------------------------------------
;; The HTTP status of an error answer (streamable-http.mdx, basic/index.mdx)

(def status-cases
  (let [ok (q/list-tools-request 1 "2026-07-28")
        requests {"full _meta" ok
                  "no params" (dissoc ok :params)
                  "no version" (update-in ok [:params :_meta] dissoc :io.modelcontextprotocol/protocolVersion)
                  "no capabilities" (update-in ok [:params :_meta] dissoc :io.modelcontextprotocol/clientCapabilities)}]
    (into (sorted-map)
          (for [v rev/ordered
                [l request] requests
                kind [:jsonrpc/method-not-found :jsonrpc/invalid-params :jsonrpc/internal-error
                      :mcp/resource-not-found :mcp/header-mismatch
                      :mcp/missing-required-client-capability :mcp/unsupported-protocol-version]]
            [(str v " " l " " kind) [v request (errors/error kind)]]))))

(deftest error-status-is-the-status-the-transport-requires
  (doseq [[label [v request e]] status-cases]
    (is (= (case (:code e)
             (-32020 -32021 -32022) 400
             -32601 (when (= "2026-07-28" v) 404)
             -32602 (when (and (= "2026-07-28" v) (not= (q/list-tools-request 1 v) request)) 400)
             nil)
           (http/error-status v request e))
        label))
  (testing "-32602 for another reason has no status of its own"
    (is (nil? (http/error-status "2026-07-28" (q/read-resource-request 1 "2026-07-28" "file:///nope")
                                 (r/resource-not-found "2026-07-28" "file:///nope")))))
  (testing "empty capabilities are declared, clientInfo is not required"
    (is (nil? (http/error-status "2026-07-28" (q/list-tools-request 1 "2026-07-28" {:capabilities {}})
                                 (errors/error :jsonrpc/invalid-params)))))
  (is (nil? (http/error-status "1900-01-01" {} (errors/error :jsonrpc/method-not-found)))))

(deftest error-status-of-a-version-the-server-does-not-have
  (doseq [named ["2027-01-01" "2025-11-25"]
          :let [request (assoc-in (q/list-tools-request 1 "2026-07-28")
                                  [:params :_meta :io.modelcontextprotocol/protocolVersion] named)
                e (rev/negotiate ["2026-07-28"] :meta named)]
          answered-in ["2026-07-28" named nil]]
    (is (= -32022 (:code e)) named)
    (is (= 400 (http/error-status answered-in request e)) [named answered-in]))
  (testing "a request that names no version is judged in the revision the server answers in"
    (is (= 400 (http/error-status "2026-07-28" {:jsonrpc "2.0" :id 1 :method "tools/list"}
                                  (errors/error :jsonrpc/invalid-params))))))

(deftest error-status-of-a-header-problem
  (doseq [v rev/ordered h [nil "garbage" "1900-01-01"]
          :let [e (http/protocol-header-problem v h)] :when e]
    (is (= 400 (http/error-status v {} e)) [v h])
    (is (= 400 (http/error-status v {} (:error (errors/->jsonrpc 1 e)))) [v h "as a JSON-RPC error object"]))
  (testing "another -32600 has no status of its own"
    (doseq [v rev/ordered
            e [(errors/error :jsonrpc/invalid-request)
               (assoc (errors/error :jsonrpc/invalid-request) :data {:header "accept"})
               (assoc (errors/error :jsonrpc/invalid-request) :data "mcp-protocol-version")]]
      (is (nil? (http/error-status v {} e)) [v e]))))

;; ---------------------------------------------------------------------------
;; Pagination and what 2026-07-28 removed

(deftest an-empty-cursor-is-a-cursor
  (doseq [v rev/ordered]
    (is (= "" (:nextCursor (r/list-tools-result v [] {:next-cursor ""}))) v)
    (is (= "" (:nextCursor (r/list-resources-result v [] {:next-cursor ""}))) v)
    (is (= "" (get-in (q/list-tools-request 1 v {:cursor ""}) [:params :cursor])) v)
    (is (= "" (get-in (q/list-resources-request 1 v {:cursor ""}) [:params :cursor])) v)
    (is (m/validate (s/schema-for :list-resources-result v) (r/list-resources-result v [] {:next-cursor ""})) v)
    (is (not (contains? (r/list-tools-result v [] {:next-cursor nil}) :nextCursor)) v)))

(deftest url-elicitation-error-and-completion-are-2025-11-25-only
  (is (= #{"2025-11-25"} (get-in errors/mcp-errors [:mcp/url-elicitation-required :revisions])))
  (doseq [v rev/ordered]
    (is (= (= "2025-11-25" v) (contains? (mm/methods-in v) "notifications/elicitation/complete")) v)))

;; ---------------------------------------------------------------------------
;; Tool annotation hints

(deftest annotation-hint-map
  (is (= {:readOnlyHint :read-only? :destructiveHint :destructive?
          :idempotentHint :idempotent? :openWorldHint :open-world?}
         s/annotation->hint))
  (is (= (set s/annotation-hints) (set (keys s/annotation->hint))))
  (is (= (count s/annotation->hint) (count (set/map-invert s/annotation->hint))) "a bijection"))
