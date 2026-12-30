(ns propolis.core.errors-test
  "Trifectas over propolis.core.errors. The tables are pinned row by row against
  the specs (A2A 1.0 sections 3.3.2, 5.4, 9.5 and the a2a-tck ErrorBinding
  table; ACP v1 ErrorCode; JSON-RPC 2.0); every fn gets golden + property +
  mutants, and a property runs over every :propolis/error kind."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.walk]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hive-schemas.test :refer [deftrifecta-from-schema input-gen]]
            [hive-test.trifecta :refer [deftrifecta]]
            [malli.core :as m]
            [propolis.core.errors :as errors]
            [propolis.core.jsonrpc :as rpc]))

(def kinds (vec (sort (keys errors/all-errors))))
(def Kind (into [:enum] kinds))
(def gen-kind (gen/elements kinds))
(def gen-opts (gen/hash-map :message gen/string-alphanumeric
                            :data (gen/vector gen/small-integer 0 2)
                            :metadata (gen/map gen/keyword gen/string-alphanumeric {:max-elements 2})))

(defn edn-safe
  "Goldens are EDN: the ErrorInfo key (keyword \"@type\") does not read back, so
  snapshots spell it :at-type."
  [x]
  (clojure.walk/postwalk #(if (= errors/type-key %) :at-type %) x))

(def ErrorValue
  [:map [:propolis/error Kind] [:code :int] [:message :string] [:data {:optional true} [:vector :any]]])

;; ---------------------------------------------------------------------------
;; The tables, against the specs

(deftest jsonrpc-table
  (is (= {:jsonrpc/parse-error {:code -32700 :message "Parse error"}
          :jsonrpc/invalid-request {:code -32600 :message "Invalid Request"}
          :jsonrpc/method-not-found {:code -32601 :message "Method not found"}
          :jsonrpc/invalid-params {:code -32602 :message "Invalid params"}
          :jsonrpc/internal-error {:code -32603 :message "Internal error"}}
         errors/jsonrpc-errors))
  (is (= rpc/standard-errors errors/jsonrpc-errors) "one table, two names"))

(deftest a2a-table
  (is (= {:a2a/task-not-found {:code -32001 :http 404 :grpc "NOT_FOUND" :reason "TASK_NOT_FOUND" :message "Task not found"}
          :a2a/task-not-cancelable {:code -32002 :http 400 :alt-http #{409} :grpc "FAILED_PRECONDITION" :reason "TASK_NOT_CANCELABLE" :message "Task cannot be canceled"}
          :a2a/push-notification-not-supported {:code -32003 :http 400 :grpc "FAILED_PRECONDITION" :alt-grpc #{"UNIMPLEMENTED"} :reason "PUSH_NOTIFICATION_NOT_SUPPORTED" :message "Push Notification is not supported"}
          :a2a/unsupported-operation {:code -32004 :http 400 :grpc "FAILED_PRECONDITION" :reason "UNSUPPORTED_OPERATION" :message "This operation is not supported"}
          :a2a/content-type-not-supported {:code -32005 :http 400 :alt-http #{415} :grpc "INVALID_ARGUMENT" :reason "CONTENT_TYPE_NOT_SUPPORTED" :message "Incompatible content types"}
          :a2a/invalid-agent-response {:code -32006 :http 500 :alt-http #{502} :grpc "INTERNAL" :reason "INVALID_AGENT_RESPONSE" :message "Invalid agent response"}
          :a2a/extended-agent-card-not-configured {:code -32007 :http 400 :grpc "FAILED_PRECONDITION" :reason "EXTENDED_AGENT_CARD_NOT_CONFIGURED" :message "Extended agent card is not configured"}
          :a2a/extension-support-required {:code -32008 :http 400 :grpc "FAILED_PRECONDITION" :reason "EXTENSION_SUPPORT_REQUIRED" :message "A required extension is not supported"}
          :a2a/version-not-supported {:code -32009 :http 400 :grpc "FAILED_PRECONDITION" :reason "VERSION_NOT_SUPPORTED" :message "The requested A2A version is not supported"}}
         errors/a2a-errors)))

(deftest acp-table
  (is (= {:acp/auth-required {:code -32000 :message "Authentication required"}
          :acp/resource-not-found {:code -32002 :message "Resource not found"}
          :acp/request-cancelled {:code -32800 :message "Request cancelled"}
          :acp/unsupported-protocol-version {:code -32022 :message "Unsupported protocol version"}}
         errors/acp-errors)))

(deftest constants
  (is (= "type.googleapis.com/google.rpc.ErrorInfo" errors/error-info-type))
  (is (= "a2a-protocol.org" errors/a2a-error-domain))
  (is (= (keyword "@type") errors/type-key))
  (is (= (merge errors/jsonrpc-errors errors/a2a-errors errors/acp-errors errors/mcp-errors) errors/all-errors))
  (is (= 23 (count errors/all-errors))))

(deftest mcp-table
  (is (= {:mcp/resource-not-found {:code -32002 :message "Resource not found"
                                   :revisions #{"2024-11-05" "2025-03-26" "2025-06-18" "2025-11-25"}}
          :mcp/url-elicitation-required {:code -32042 :message "URL elicitation required" :revisions #{"2025-11-25"}}
          :mcp/header-mismatch {:code -32020 :message "Header mismatch" :http 400 :revisions #{"2026-07-28"}}
          :mcp/missing-required-client-capability {:code -32021 :message "Missing required client capability" :http 400 :revisions #{"2026-07-28"}}
          :mcp/unsupported-protocol-version {:code -32022 :message "Unsupported protocol version" :http 400 :revisions #{"2026-07-28"}}}
         errors/mcp-errors))
  (testing "2026-07-28 allocates MCP codes from -32020 toward -32099"
    (is (every? #(<= -32099 (:code %) -32020)
                (keep (fn [[_ v]] (when ((:revisions v) "2026-07-28") v)) errors/mcp-errors))))
  (testing "-32000 to -32019 is a legacy range: only -32002 has a meaning across implementations"
    (is (= #{-32002} (into #{} (comp (map :code) (filter #(<= -32019 % -32000))) (vals errors/mcp-errors))))
    (is (every? nil? (map #(errors/kind-of :mcp %) (remove #{-32002} (range -32019 -31999))))))
  (testing "no MCP code collides with a JSON-RPC reserved code"
    (is (empty? (filter (set (map :code (vals errors/jsonrpc-errors))) (map :code (vals errors/mcp-errors)))))))

(deftest additive-only-for-existing-kinds
  (testing "every pre-MCP kind keeps its row and its kind-of answer"
    (is (= :a2a/task-not-cancelable (errors/kind-of :a2a -32002)))
    (is (= :acp/resource-not-found (errors/kind-of :acp -32002)))
    (is (= :mcp/resource-not-found (errors/kind-of :mcp -32002)))
    (is (nil? (errors/kind-of :mcp -32001)))
    (is (= :jsonrpc/invalid-params (errors/kind-of :mcp -32602)))))

;; ---------------------------------------------------------------------------
;; code-of

(deftrifecta code-of errors/code-of
  {:golden-path "test/golden/errors/code-of.edn"
   :cases (assoc (into (sorted-map) (map (fn [k] [(str k) k])) kinds) "unknown" :nope "nil" nil)
   :gen gen-kind :pred int?
   :mutations [["always-nil" (constantly nil)]
               ["always-internal" (constantly -32603)]
               ["a2a-only" #(get-in errors/a2a-errors [% :code])]]})

(defspec code-of-agrees-with-the-table 100
  (prop/for-all [k gen-kind] (= (get-in errors/all-errors [k :code]) (errors/code-of k))))

;; ---------------------------------------------------------------------------
;; kind-of

(def kind-of-cases
  (into (sorted-map)
        (for [p [:a2a :acp :mcp] c [-32700 -32600 -32601 -32602 -32603 -32000 -32001 -32002 -32003
                                    -32004 -32005 -32006 -32007 -32008 -32009 -32800 -32020 -32021
                                    -32022 -32042 -1 0]]
          [(str (name p) " " c) [p c]])))

(deftrifecta kind-of errors/kind-of
  {:golden-path "test/golden/errors/kind-of.edn" :cases kind-of-cases :apply? true
   :gen (gen/tuple (gen/elements [:a2a :acp :mcp]) (gen/elements (map :code (vals errors/all-errors))))
   :pred #(or (nil? %) (contains? errors/all-errors %))
   :mutations [["always-nil" (constantly nil)]
               ["ignores-protocol" (fn [_ c] (some (fn [[k v]] (when (= c (:code v)) k)) errors/all-errors))]
               ["a2a-always" (fn [_ c] (errors/kind-of :a2a c))]]})

(defspec kind-of-inverts-code-of-within-a-protocol 200
  (prop/for-all [k gen-kind]
    (let [p (keyword (namespace k))]
      (if (= :jsonrpc p)
        (every? #(= k (errors/kind-of % (errors/code-of k))) [:a2a :acp])
        (= k (errors/kind-of p (errors/code-of k)))))))

(deftest minus-32002-differs-by-protocol
  (is (= :a2a/task-not-cancelable (errors/kind-of :a2a -32002)))
  (is (= :acp/resource-not-found (errors/kind-of :acp -32002)))
  (is (nil? (errors/kind-of :acp -32001)) "an A2A code is not an ACP kind")
  (is (nil? (errors/kind-of :a2a -32800)) "an ACP code is not an A2A kind"))

;; ---------------------------------------------------------------------------
;; error

(def error-cases
  (merge (into (sorted-map) (map (fn [k] [(str k) [k]])) kinds)
         {"a2a with metadata" [:a2a/task-not-found {:metadata {:taskId "t"}}]
          "a2a with message and data" [:a2a/unsupported-operation {:message "terminal" :data [{:x 1}]}]
          "jsonrpc with data" [:jsonrpc/invalid-params {:data ["bad"]}]
          "acp with empty metadata" [:acp/auth-required {:metadata {}}]}))

(deftrifecta error errors/error
  {:golden-path "test/golden/errors/error.edn" :cases error-cases :apply? true :xf edn-safe
   :gen (gen/tuple gen-kind gen-opts) :pred (m/validator ErrorValue)
   :mutations [["drops-info" (fn [& args] (update (apply errors/error args) :data #(some-> % pop not-empty)))]
               ["ignores-message" (fn [k & _] (errors/error k))]
               ["info-on-every-kind" (fn [k & [o]] (let [e (errors/error k o)]
                                                     (if (:data e) e (assoc e :data [{:reason "X"}]))))]
               ["no-kind" (fn [& args] (dissoc (apply errors/error args) :propolis/error))]]})

(deftrifecta-from-schema error-schema errors/error
  {:in [:cat Kind] :out ErrorValue
   :rel (fn [[k] e] (and (= k (:propolis/error e)) (= (errors/code-of k) (:code e))
                         (= (boolean (get-in errors/all-errors [k :reason])) (contains? e :data))))})

(defspec error-over-every-kind 200
  (prop/for-all [k gen-kind o gen-opts]
    (let [e (errors/error k o) row (errors/all-errors k) info (peek (:data e))]
      (and (= k (:propolis/error e))
           (= (:code row) (:code e))
           (= (:message o) (:message e))
           (if (:reason row)
             (and (= {errors/type-key errors/error-info-type :reason (:reason row)
                      :domain errors/a2a-error-domain :metadata (:metadata o)}
                     (cond-> info (empty? (:metadata o)) (assoc :metadata (:metadata o))))
                  (= (:data o) (pop (:data e))))
             (= (not-empty (:data o)) (:data e)))))))

(deftest error-refuses-an-unknown-kind
  (is (thrown? clojure.lang.ExceptionInfo (errors/error :nope)))
  (is (= :nope (:kind (try (errors/error :nope) (catch clojure.lang.ExceptionInfo e (ex-data e)))))))

;; ---------------------------------------------------------------------------
;; error?

(deftrifecta error-pred errors/error?
  {:golden-path "test/golden/errors/error-pred.edn"
   :cases {"error" (errors/error :a2a/task-not-found) "nil-kind" {:propolis/error nil}
           "plain map" {:code -32001} "nil" nil "vector" [:propolis/error] "string" "x"}
   :gen (gen/fmap (fn [[k o]] (errors/error k o)) (gen/tuple gen-kind gen-opts))
   :pred true?
   :mutations [["always-true" (constantly true)] ["map?" map?] ["always-false" (constantly false)]]})

(defspec error-pred-holds-for-every-error-value 100
  (prop/for-all [k gen-kind o gen-opts] (true? (errors/error? (errors/error k o)))))

;; ---------------------------------------------------------------------------
;; ->jsonrpc and ->error-object

(deftrifecta to-jsonrpc errors/->jsonrpc
  {:golden-path "test/golden/errors/to-jsonrpc.edn" :apply? true :xf edn-safe
   :cases {"id 7 task-not-found" [7 (errors/error :a2a/task-not-found)]
           "nil id parse" [nil (errors/error :jsonrpc/parse-error)]
           "string id with data" ["a" (errors/error :jsonrpc/invalid-params {:data [1]})]}
   :gen (gen/tuple (gen/one-of [gen/small-integer gen/string-alphanumeric (gen/return nil)])
                   (gen/fmap (fn [[k o]] (errors/error k o)) (gen/tuple gen-kind gen-opts)))
   :pred (m/validator rpc/ErrorResponse)
   :mutations [["keeps-kind" (fn [id e] (assoc (errors/->jsonrpc id e) :propolis/error true))]
               ["drops-id" (fn [_ e] (errors/->jsonrpc nil e))]]})

(def ^:private error-object-in
  [:map [:propolis/error {:optional true} Kind] [:code :int] [:message :string]
   [:data {:optional true} [:maybe [:vector :int]]]])

(deftrifecta to-error-object errors/->error-object
  {:golden-path "test/golden/errors/to-error-object.edn" :xf edn-safe
   :cases {"no data" (errors/error :jsonrpc/internal-error)
           "a2a info" (errors/error :a2a/version-not-supported)
           "nil data" {:propolis/error :jsonrpc/internal-error :code -32603 :message "m" :data nil}
           "bare" {:code 1 :message "m" :extra 2}}
   :gen (input-gen error-object-in) :pred (m/validator rpc/ErrorObject)
   :mutations [["select-keys" #(select-keys % [:code :message :data])]
               ["identity" identity]
               ["drops-data" #(select-keys % [:code :message])]]})

(deftrifecta-from-schema to-error-object-schema errors/->error-object
  {:in error-object-in
   :out [:map {:closed true} [:code :int] [:message :string] [:data {:optional true} [:vector :int]]]
   :rel (fn [in out]
          (and (not (contains? out :propolis/error))
               (= (contains? out :data) (some? (:data in)))
               (= (select-keys in [:code :message]) (select-keys out [:code :message]))))})
