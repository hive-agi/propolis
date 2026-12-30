(ns propolis.acp.draft.mcp-over-acp-test
  "The DRAFT MCP-over-ACP binding against the unstable upstream schema
  (schema.unstable.json, release schema-v1.39.1) and the RFD's examples."
  (:require [clojure.edn :as edn]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.properties :as prop]
            [malli.core :as m]
            [malli.generator :as mg]
            [propolis.acp.draft.mcp-over-acp :as mcp-acp]
            [propolis.acp.v1.methods :as methods]
            [propolis.acp.v1.schema-test :as st]
            [propolis.core.errors :as errors]))

(def upstream-unstable (edn/read-string (slurp "test/golden/acp-upstream/schema-v1.unstable-keys.edn")))
(def meta-unstable (edn/read-string (slurp "test/golden/acp-upstream/meta-v1.unstable.edn")))

(def schemas
  {"McpServerAcp" mcp-acp/McpServerAcp "McpCapabilities" mcp-acp/McpCapabilities
   "MessageMcpRequest" mcp-acp/MessageMcpRequest "MessageMcpNotification" mcp-acp/MessageMcpNotification
   "McpError" mcp-acp/McpError})

(defn- json-safe [schema] (if (= :and (m/type (m/schema schema))) (first (m/children (m/schema schema))) schema))

(deftest shapes-match-the-unstable-schema
  (doseq [[n schema] schemas]
    (is (= [#{} #{} #{} #{}]
           (st/shape-diff (upstream-unstable n) (json-safe schema) (if (= n "McpServerAcp") #{"type"} #{})))
        n))
  (testing "the response carrier: result or error, each with _meta"
    (is (= #{"result" "error" "_meta"} (st/member-keys mcp-acp/MessageMcpResponse)))))

(defspec binding-frames-round-trip 200
  (prop/for-all [[schema x] (mg/generator (into [:or] (for [sch (vals schemas)] [:tuple [:= sch] sch])))]
    (st/round-trips? schema x)))

(deftest mcp-message-is-unstable-and-not-in-the-stable-table
  (is (contains? (:agentMethods meta-unstable) mcp-acp/method))
  (is (contains? (:clientMethods meta-unstable) mcp-acp/method))
  (is (nil? (methods/by-name mcp-acp/method)) "the stable method table does not list a draft method"))

(deftest rfd-examples-validate
  (let [req {:serverId "project-tools:7a72" :requestId "mcp-request:b204"
             :sessionId "sess_child_1" :toolCallId "call_001" :method "tools/call"
             :params {:name "search_workspace" :arguments {:query "TODO"}
                      :_meta {"io.modelcontextprotocol/protocolVersion" "2026-07-28"
                              "io.modelcontextprotocol/clientCapabilities" {}}}}]
    (is (m/validate mcp-acp/MessageMcpRequest req))
    (is (not (m/validate mcp-acp/MessageMcpRequest (dissoc req :sessionId)))
        "toolCallId without sessionId is refused")
    (is (m/validate mcp-acp/MessageMcpRequest (dissoc req :toolCallId :sessionId :params))))
  (is (m/validate mcp-acp/MessageMcpNotification
                  {:serverId "project-tools:7a72" :requestId "mcp-request:a11f" :method "notifications/progress"
                   :params {:progressToken "progress-1" :progress 1 :total 2}}))
  (is (m/validate mcp-acp/McpServerAcp {:type "acp" :name "project-tools" :serverId "project-tools:7a72"}))
  (is (m/validate mcp-acp/McpCapabilities {:acp true}))
  (is (m/validate mcp-acp/MessageMcpResponse (mcp-acp/result-carrier nil)) "explicit null result")
  (is (m/validate mcp-acp/MessageMcpResponse
                  (mcp-acp/error-carrier {:code -32602 :message "Unknown tool" :data {:name "echo"}}))))

(deftest binding-errors-are-the-rfd-table
  (is (= {:jsonrpc/invalid-params -32602 :acp/request-cancelled -32800 :acp.mcp/resource-limit -32004
          :acp.mcp/server-unavailable -32002 :acp.mcp/backend-failed -32603}
         (update-vals mcp-acp/binding-errors :code)))
  (testing "the codes it shares with ACP agree with propolis.core.errors"
    (doseq [[ours theirs] {:jsonrpc/invalid-params :jsonrpc/invalid-params
                           :acp/request-cancelled :acp/request-cancelled
                           :acp.mcp/server-unavailable :acp/resource-not-found
                           :acp.mcp/backend-failed :jsonrpc/internal-error}]
      (is (= (errors/code-of theirs) (get-in mcp-acp/binding-errors [ours :code])) (str ours))))
  (testing "-32004 (Overloaded) is unstable: the stable ACP table does not name it"
    (is (nil? (errors/kind-of :acp -32004))))
  (is (= {:propolis/error :acp.mcp/server-unavailable :code -32002 :message "Server registration unavailable"}
         (mcp-acp/binding-error :acp.mcp/server-unavailable)))
  (is (nil? (mcp-acp/binding-error :acp/unknown)))
  (is (= [{:sid "x"}] (:data (mcp-acp/binding-error :acp.mcp/server-unavailable {:data [{:sid "x"}]})))))

(deftest an-mcp-error-stays-in-the-carrier
  (let [inner {:code -32000 :message "MCP server error" :data nil}
        carrier (mcp-acp/error-carrier inner)]
    (is (= inner (:error carrier)) "the code is MCP's: -32000 is not ACP auth-required here")
    (is (not (contains? carrier :propolis/error)))
    (is (= (set (keys carrier)) #{:error}))))

(defrecord EchoProvider []
  mcp-acp/IAcpMcpProvider
  (mcp-message [_ {:keys [serverId requestId params]} notify!]
    (if (= "echo:1" serverId)
      (do (notify! {:serverId serverId :requestId requestId :method "notifications/progress"
                    :params {:progress 1}})
          (mcp-acp/result-carrier {:content [{:type "text" :text (get-in params [:arguments :message])}]}))
      (mcp-acp/binding-error :acp.mcp/server-unavailable))))

(deftest the-port-carries-one-outcome-and-scoped-notifications
  (let [sent (atom [])
        notify! #(swap! sent conj %)
        ok (mcp-acp/mcp-message (->EchoProvider) {:serverId "echo:1" :requestId "r1" :method "tools/call"
                                                  :params {:arguments {:message "hi"}}} notify!)
        miss (mcp-acp/mcp-message (->EchoProvider) {:serverId "gone" :requestId "r2" :method "tools/call"} notify!)]
    (is (m/validate mcp-acp/MessageMcpResponse ok))
    (is (= "hi" (get-in ok [:result :content 0 :text])))
    (is (every? #(m/validate mcp-acp/MessageMcpNotification %) @sent))
    (is (= ["r1"] (map :requestId @sent)))
    (is (= -32002 (:code miss)))))
