(ns propolis.core.jsonrpc-test
  "Trifectas over propolis.core.jsonrpc: the constructors are derived from the
  envelope schemas (their output must classify as what they build), classify is
  pinned on a golden over every envelope shape and an oracle property."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hive-schemas.test :refer [deftrifecta-from-schema input-gen]]
            [hive-test.trifecta :refer [deftrifecta]]
            [malli.core :as m]
            [malli.generator :as mg]
            [propolis.core.jsonrpc :as rpc]))

(def method [:and [:string {:min 1 :max 12}] [:fn #(not (re-find #"^rpc\." %))]])
(def id [:or [:string {:max 6}] :int])
(def params [:or [:map-of :keyword :int] [:vector :int]])

(deftest schemas-and-constants
  (is (= "2.0" rpc/version))
  (is (m/validate rpc/MethodName "session/new"))
  (is (not (m/validate rpc/MethodName "rpc.discover")) "rpc.* reserved")
  (is (m/validate rpc/MethodName "xrpc.discover") "only the prefix is reserved")
  (is (not (m/validate rpc/MethodName 1)))
  (is (m/validate rpc/Id nil))
  (is (not (m/validate rpc/RequestId nil)) "a request id is never null")
  (is (m/validate rpc/RequestId 1.5))
  (is (m/validate rpc/Params []))
  (is (m/validate rpc/Params {}))
  (is (not (m/validate rpc/Params "x")) "params are structured")
  (is (m/validate rpc/ErrorObject {:code 1 :message "m" :data nil}))
  (is (not (m/validate rpc/ErrorObject {:code 1.0 :message "m"})) "code is an integer")
  (is (m/validate rpc/Response {:jsonrpc "2.0" :id 1 :result nil}))
  (is (= {:jsonrpc/parse-error {:code -32700 :message "Parse error"}
          :jsonrpc/invalid-request {:code -32600 :message "Invalid Request"}
          :jsonrpc/method-not-found {:code -32601 :message "Method not found"}
          :jsonrpc/invalid-params {:code -32602 :message "Invalid params"}
          :jsonrpc/internal-error {:code -32603 :message "Internal error"}}
         rpc/standard-errors)))

;; ---------------------------------------------------------------------------
;; server-error-code?

(deftrifecta server-error-code rpc/server-error-code?
  {:golden-path "test/golden/jsonrpc/server-error-code.edn"
   :cases {"-32100" -32100 "-32099" -32099 "-32050" -32050 "-32000" -32000 "-31999" -31999
           "-32601" -32601 "0" 0 "double" -32050.0 "nil" nil "string" "-32000"}
   :gen (gen/choose -33000 -31000) :pred boolean?
   :mutations [["always-true" (constantly true)]
               ["open-upper" #(and (int? %) (<= -32099 % -32001))]
               ["open-lower" #(and (int? %) (<= -32098 % -32000))]
               ["any-number" #(and (number? %) (<= -32099 % -32000))]]})

(defspec server-error-code-oracle 300
  (prop/for-all [c (gen/choose -33000 -31000)]
    (= (rpc/server-error-code? c) (and (>= c -32099) (<= c -32000)))))

;; ---------------------------------------------------------------------------
;; Constructors: schema-derived

(deftrifecta-from-schema request-2 rpc/request
  {:in [:cat id method] :out rpc/Request
   :rel (fn [[i mth] r] (and (= :request (rpc/classify r)) (= i (:id r)) (= mth (:method r))
                             (not (contains? r :params))))})

(deftrifecta-from-schema request-3 rpc/request
  {:in [:cat id method params] :out rpc/Request
   :rel (fn [[i mth p] r] (and (= :request (rpc/classify r)) (= [i mth p] ((juxt :id :method :params) r))))})

(deftrifecta-from-schema notification-1 rpc/notification
  {:in [:cat method] :out rpc/Notification
   :rel (fn [[mth] n] (and (= :notification (rpc/classify n)) (= {:jsonrpc "2.0" :method mth} n)))})

(deftrifecta-from-schema notification-2 rpc/notification
  {:in [:cat method params] :out rpc/Notification
   :rel (fn [[mth p] n] (= {:jsonrpc "2.0" :method mth :params p} n))})

(deftrifecta-from-schema result rpc/result
  {:in [:cat id [:or :int :string [:map-of :keyword :int]]] :out rpc/SuccessResponse
   :rel (fn [[i v] r] (and (= :success (rpc/classify r)) (= {:jsonrpc "2.0" :id i :result v} r)))})

(deftrifecta-from-schema error-object-2 rpc/error-object
  {:in [:cat :int :string] :out rpc/ErrorObject
   :rel (fn [[c msg] o] (= {:code c :message msg} o))})

(deftrifecta-from-schema error-object-3 rpc/error-object
  {:in [:cat :int :string [:maybe [:vector :int]]] :out rpc/ErrorObject
   :rel (fn [[c msg d] o] (= (cond-> {:code c :message msg} (some? d) (assoc :data d)) o))})

(deftrifecta-from-schema error-response rpc/error-response
  {:in [:cat [:maybe id] [:map [:code :int] [:message :string] [:data {:optional true} :int]
                          [:propolis/error {:optional true} :keyword]]]
   :out rpc/ErrorResponse
   :rel (fn [[i e] r] (and (= :error (rpc/classify r)) (= i (:id r))
                           (= (select-keys e [:code :message :data]) (:error r))))})

(def ^:private std-kinds (vec (sort (keys rpc/standard-errors))))

(deftrifecta standard-error rpc/standard-error
  {:golden-path "test/golden/jsonrpc/standard-error.edn" :apply? true
   :cases (merge (into (sorted-map) (map (fn [k] [(str k) [k]])) std-kinds)
                 {"with data" [:jsonrpc/invalid-params {:field "x"}] "nil data" [:jsonrpc/internal-error nil]})
   :gen (gen/tuple (gen/elements std-kinds) (gen/one-of [(gen/return nil) gen/small-integer]))
   :pred (m/validator rpc/ErrorObject)
   :mutations [["drops-data" (fn [k & _] (rpc/standard-error k))]
               ["always-internal" (fn [_ & [d]] (rpc/standard-error :jsonrpc/internal-error d))]]})

(defspec standard-error-agrees-with-the-table 100
  (prop/for-all [k (gen/elements std-kinds)]
    (= (rpc/standard-errors k) (rpc/standard-error k))))

;; ---------------------------------------------------------------------------
;; classify

(def classify-cases
  {"request" {:jsonrpc "2.0" :id 1 :method "m"}
   "request with params" {:jsonrpc "2.0" :id "a" :method "m" :params [1]}
   "request with null id" {:jsonrpc "2.0" :id nil :method "m"}
   "request with rpc. method" {:jsonrpc "2.0" :id 1 :method "rpc.x"}
   "request with string params" {:jsonrpc "2.0" :id 1 :method "m" :params "x"}
   "notification" {:jsonrpc "2.0" :method "m"}
   "notification with params" {:jsonrpc "2.0" :method "m" :params {:a 1}}
   "success" {:jsonrpc "2.0" :id 1 :result {}}
   "success with null result" {:jsonrpc "2.0" :id 1 :result nil}
   "success null id" {:jsonrpc "2.0" :id nil :result 1}
   "error" {:jsonrpc "2.0" :id nil :error {:code -32700 :message "Parse error"}}
   "error with data" {:jsonrpc "2.0" :id 1 :error {:code 1 :message "m" :data [1]}}
   "error bad code" {:jsonrpc "2.0" :id 1 :error {:code "x" :message "m"}}
   "both result and error" {:jsonrpc "2.0" :id 1 :result {} :error {:code 1 :message "m"}}
   "no version" {:id 1 :method "m"}
   "version 1.0" {:jsonrpc "1.0" :id 1 :method "m"}
   "empty" {}
   "nil" nil
   "vector" [1]})

(def ^:private msg-gen
  ;; The envelope schemas forbid keys with [:not :any], which malli cannot
  ;; generate; these generator shapes are the same envelopes without them, plus
  ;; near misses (wrong version, a forbidden extra member).
  (let [v [:enum "2.0" "1.0"]
        mth [:enum "m" "session/new" "rpc.discover"]
        err [:map [:code [:or :int :string]] [:message :string]]]
    (gen/one-of (mapv mg/generator
                      [[:map [:jsonrpc v] [:id [:maybe id]] [:method mth] [:params {:optional true} params]]
                       [:map [:jsonrpc v] [:method mth] [:params {:optional true} params]]
                       [:map [:jsonrpc v] [:id [:maybe id]] [:result :any] [:error {:optional true} err]]
                       [:map [:jsonrpc v] [:id [:maybe id]] [:error err]]
                       [:map-of :keyword :int]]))))

(deftrifecta classify rpc/classify
  {:golden-path "test/golden/jsonrpc/classify.edn" :cases classify-cases
   :gen msg-gen :pred #{:request :notification :success :error :invalid}
   :mutations [["always-invalid" (constantly :invalid)]
               ["no-notification" #(let [c (rpc/classify %)] (if (= :notification c) :request c))]
               ["error-is-success" #(let [c (rpc/classify %)] (if (= :error c) :success c))]]})

(defspec classify-agrees-with-the-schemas 300
  (prop/for-all [msg msg-gen]
    (= (rpc/classify msg)
       (cond (m/validate rpc/Request msg) :request
             (m/validate rpc/Notification msg) :notification
             (m/validate rpc/SuccessResponse msg) :success
             (m/validate rpc/ErrorResponse msg) :error
             :else :invalid))))

(deftest constructors-classify-as-what-they-build
  (is (= :request (rpc/classify (rpc/request 1 "m" {}))))
  (is (= :notification (rpc/classify (rpc/notification "m"))))
  (is (= :success (rpc/classify (rpc/result 1 nil))))
  (is (= :error (rpc/classify (rpc/error-response nil (rpc/standard-error :jsonrpc/parse-error))))))
