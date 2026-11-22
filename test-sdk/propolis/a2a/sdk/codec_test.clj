(ns propolis.a2a.sdk.codec-test
  "Round-trip properties over the REAL a2a-java SDK as the oracle (stub
  fidelity, axiom 20260729111910-400b5763): map -> SDK record (SDK builders)
  -> JSON-RPC ProtoJSON (SDK JSONRPCUtils / ProtoUtils / JsonUtil) -> record
  -> map, equal to the input up to the documented normalisations
  (propolis.a2a.sdk.codec ns doc). Generators come from malli schemas of the
  lf.a2a.v1 shapes below."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [propolis.a2a.sdk.codec :as c]
            [propolis.conformance.cases :as cases]
            [propolis.core.content :as content]
            [malli.core :as m]
            [malli.generator :as mg]
            [malli.util :as mu])
  (:import (java.time Instant)
           (java.util Base64)
           (org.a2aproject.sdk.grpc.utils JSONRPCUtils ProtoUtils$FromProto ProtoUtils$ToProto)
           (org.a2aproject.sdk.jsonrpc.common.json JsonUtil)
           (org.a2aproject.sdk.spec AgentCard)))

;; ---------------------------------------------------------------------------
;; lf.a2a.v1 shapes as malli (the wire subset this layer maps; mirrors the
;; generated propolis.a2a.v1.schema on branch wip/codegen-paused)

(def ^:private s [:string {:min 1 :max 10}])
(def ^:private b64 [:string {:min 0 :max 12
                             :gen/fmap #(.encodeToString (Base64/getEncoder) (.getBytes ^String %))}])
(def ^:private ts [:int {:min 1 :max 4102444800000
                         :gen/fmap #(str (Instant/ofEpochMilli %))}])

(def registry
  {::leaf [:or s :boolean [:double {:gen/NaN? false :gen/infinite? false}] :nil]
   ::value [:or ::leaf [:vector {:max 3} ::leaf] [:map-of {:max 3} s ::leaf]]
   ::struct [:map-of {:max 3} s ::value]
   ::part-common [:map [:metadata {:optional true} ::struct] [:filename {:optional true} s]
                  [:mediaType {:optional true} s]]
   ::part [:or
           [:merge ::part-common [:map [:text :string]]]
           [:merge ::part-common [:map [:raw b64]]]
           [:merge ::part-common [:map [:url s]]]
           [:merge ::part-common [:map [:data [:or s :boolean [:vector {:max 3} ::leaf] [:map-of {:max 3} s ::value]]]]]]
   ::strs [:vector {:max 3} s]
   ::message [:map [:messageId s] [:contextId {:optional true} s] [:taskId {:optional true} s]
              [:role [:enum "ROLE_USER" "ROLE_AGENT"]]
              [:parts [:vector {:min 1 :max 3} ::part]]
              [:metadata {:optional true} ::struct]
              [:extensions {:optional true} ::strs]
              [:referenceTaskIds {:optional true} ::strs]]
   ::artifact [:map [:artifactId s] [:name {:optional true} s] [:description {:optional true} s]
               [:parts [:vector {:min 1 :max 3} ::part]]
               [:metadata {:optional true} ::struct] [:extensions {:optional true} ::strs]]
   ::state (into [:enum] (remove #{"TASK_STATE_UNSPECIFIED"}) propolis.core.lifecycle/a2a-task-states)
   ::status [:map [:state ::state] [:message {:optional true} ::message] [:timestamp ts]]
   ::task [:map [:id s] [:contextId s] [:status ::status]
           [:artifacts {:optional true} [:vector {:max 2} ::artifact]]
           [:history {:optional true} [:vector {:max 2} ::message]]
           [:metadata {:optional true} ::struct]]
   ::status-update [:map [:taskId s] [:contextId s] [:status ::status] [:metadata {:optional true} ::struct]]
   ::artifact-update [:map [:taskId s] [:contextId s] [:artifact ::artifact]
                      [:append {:optional true} :boolean] [:lastChunk {:optional true} :boolean]
                      [:metadata {:optional true} ::struct]]
   ::stream [:or [:map [:task ::task]] [:map [:message ::message]]
             [:map [:statusUpdate ::status-update]] [:map [:artifactUpdate ::artifact-update]]]
   ::sec-req [:map [:schemes [:map-of {:min 1 :max 2} s [:map [:list {:optional true} ::strs]]]]]
   ::card [:map [:name s] [:description s] [:version s]
           [:supportedInterfaces [:vector {:min 1 :max 2}
                                  [:map [:url s] [:protocolBinding [:enum "JSONRPC" "GRPC" "HTTP+JSON"]]
                                   [:tenant {:optional true} s] [:protocolVersion [:enum "1.0"]]]]]
           [:provider {:optional true} [:map [:organization s] [:url s]]]
           [:documentationUrl {:optional true} s]
           [:capabilities [:map [:streaming {:optional true} :boolean]
                           [:pushNotifications {:optional true} :boolean]
                           [:extendedAgentCard {:optional true} :boolean]
                           [:extensions {:optional true}
                            [:vector {:max 2} [:map [:uri s] [:description {:optional true} s]
                                               [:required {:optional true} :boolean]
                                               [:params {:optional true} ::struct]]]]]]
           [:securitySchemes {:optional true}
            [:map-of {:max 2} s [:or
                                 [:map [:httpAuthSecurityScheme [:map [:scheme s] [:bearerFormat {:optional true} s]
                                                                 [:description {:optional true} s]]]]
                                 [:map [:apiKeySecurityScheme [:map [:location [:enum "header" "query" "cookie"]]
                                                               [:name s] [:description {:optional true} s]]]]]]]
           [:securityRequirements {:optional true} [:vector {:max 2} ::sec-req]]
           [:defaultInputModes [:vector {:min 1 :max 2} s]]
           [:defaultOutputModes [:vector {:min 1 :max 2} s]]
           [:skills [:vector {:min 1 :max 2}
                     [:map [:id s] [:name s] [:description s] [:tags [:vector {:min 1 :max 2} s]]
                      [:examples {:optional true} ::strs] [:inputModes {:optional true} ::strs]
                      [:outputModes {:optional true} ::strs]]]]
           [:iconUrl {:optional true} s]]})

(defn schema [k] (m/schema [:ref k] {:registry (merge (m/default-schemas) (mu/schemas) registry)}))

;; ---------------------------------------------------------------------------
;; The documented normalisations, as one function

(def ^:private json-content-keys #{:metadata :data :params :header})

(defn- empty-ish? [v] (or (nil? v) (= "" v) (false? v) (and (coll? v) (empty? v))))

(defn- json-norm [v]
  (cond (map? v) (into {} (map (fn [[k x]] [(if (keyword? k) (subs (str k) 1) (str k)) (json-norm x)])) v)
        (sequential? v) (mapv json-norm v)
        (number? v) (double v)
        :else v))

(defn normalise
  "What the round trip preserves: empties dropped, Struct content numbers as
  doubles and keys as strings, map-of keys as strings, no filename on
  text/data parts."
  [x]
  (cond
    (map? x)
    (let [x (if (or (contains? x :text) (contains? x :data)) (dissoc x :filename) x)]
      (into {} (keep (fn [[k v]]
                       (let [v' (if (json-content-keys k) (if (= :data k) (json-norm v) (when-not (empty-ish? v) (json-norm v)))
                                    (normalise v))
                             k' (if (keyword? k) k (str k))]
                         (when (or (#{:text :raw :url :data :capabilities} k) (string? k)
                                   (not (empty-ish? v')))
                           [k' v']))))
            x))
    (sequential? x) (mapv normalise x)
    :else x))

;; ---------------------------------------------------------------------------
;; Through the SDK's own JSON-RPC wire

(defn wire-message-or-task
  "SendMessageResponse over JSON-RPC: ToProto/taskOrMessage -> JSONRPCUtils."
  [record]
  (let [wire (JSONRPCUtils/toJsonRPCResultResponse "1" (ProtoUtils$ToProto/taskOrMessage record))]
    (.getResult (JSONRPCUtils/parseResponseBody wire "SendMessage"))))

(defn wire-stream
  "One SSE StreamResponse frame: ToProto/streamResponse -> JSONRPCUtils."
  [record]
  (let [wire (JSONRPCUtils/toJsonRPCResultResponse "1" (ProtoUtils$ToProto/streamResponse record))]
    (ProtoUtils$FromProto/streamingEventKind (JSONRPCUtils/parseResponseEvent wire))))

(defn wire-card-json [^AgentCard card] (JsonUtil/fromJson (JsonUtil/toJson card) AgentCard))
(defn wire-card-proto [^AgentCard card] (ProtoUtils$FromProto/agentCard (ProtoUtils$ToProto/agentCard card)))

(defn- rt [encode wire decode x] (decode (wire (encode x))))

;; ---------------------------------------------------------------------------
;; Properties

(def ^:private n 60)

(defspec message-round-trips n
  (prop/for-all [msg (mg/generator (schema ::message))]
    (= (normalise msg) (rt c/->message wire-message-or-task c/message->map msg))))

(defspec task-round-trips n
  (prop/for-all [t (mg/generator (schema ::task))]
    (= (normalise t) (rt c/->task wire-message-or-task c/task->map t))))

(defspec stream-events-round-trip n
  (prop/for-all [sr (mg/generator (schema ::stream))]
    (= (normalise sr) (rt c/->stream-event wire-stream c/stream-event->map sr))))

(defspec agent-card-round-trips-well-known-json n
  (prop/for-all [card (mg/generator (schema ::card))]
    (= (normalise card) (rt c/->agent-card wire-card-json c/agent-card->map card))))

(defn- api-key-scheme? [[_ v]] (contains? v :apiKeySecurityScheme))

(defspec agent-card-round-trips-proto n
  ;; apiKey schemes excluded: see sdk-apikey-location-proto-asymmetry
  (prop/for-all [card (gen/fmap (fn [c] (update c :securitySchemes #(into {} (remove api-key-scheme?) %)))
                                (mg/generator (schema ::card)))]
    (= (normalise card) (rt c/->agent-card wire-card-proto c/agent-card->map card))))

(deftest sdk-apikey-location-proto-asymmetry
  (testing "a2a-java 1.5.1: ToProto writes APIKey location HEADER, FromProto accepts only header.
            The well-known JSON path (JsonUtil) is fine. Pinned so an SDK bump that fixes it is noticed."
    (let [card {:name "n" :description "d" :version "1" :capabilities {}
                :supportedInterfaces [{:url "u" :protocolBinding "JSONRPC" :protocolVersion "1.0"}]
                :defaultInputModes ["text"] :defaultOutputModes ["text"]
                :skills [{:id "s" :name "s" :description "d" :tags ["t"]}]
                :securitySchemes {"k" {:apiKeySecurityScheme {:location "header" :name "X-Key"}}}}]
      (is (= (normalise card) (rt c/->agent-card wire-card-json c/agent-card->map card)))
      (is (thrown? org.a2aproject.sdk.spec.A2AError (rt c/->agent-card wire-card-proto c/agent-card->map card))))))

(defspec parts-agree-with-core-projection n
  (prop/for-all [part (mg/generator (schema ::part))]
    (= (content/a2a-part->block (normalise part))
       (content/a2a-part->block (c/part->map (c/->part part))))))

;; ---------------------------------------------------------------------------
;; Golden vectors

(deftest conformance-part-vectors
  (testing "the propolis.conformance DM-PART-001 vectors: the codec accepts exactly what the core accepts"
    (doseq [{:keys [id part expect]} (filter #(= :a2a-part (:check %)) cases/cases)]
      (let [r (c/encode c/->part part)]
        (if expect
          (is (= (normalise part) (c/part->map r)) id)
          (is (= -32602 (:code r)) id))))))

(deftest tck-executor-vectors
  (testing "the a2a-tck executor's fixed outputs (spike sut.clj) survive the wire"
    (doseq [part [{:raw "dGNr" :mediaType "text/plain" :filename "output.txt"}
                  {:url "https://example.com/output.txt" :mediaType "text/plain" :filename "output.txt"}
                  {:data {"key" "value" "count" 42}}
                  {:text "Streamed text content"}]]
      (let [msg {:messageId "tck-artifact" :role "ROLE_AGENT" :parts [part]}]
        (is (= (normalise msg) (rt c/->message wire-message-or-task c/message->map msg)))))
    (is (= {:data {"key" "value" "count" 42.0}} (normalise {:data {"key" "value" "count" 42}})))))

(deftest sdk-refusals-become-error-values
  (is (= -32602 (:code (c/encode c/->message {:messageId "m" :role "ROLE_USER" :parts []}))))
  (is (= -32602 (:code (c/encode c/->message {:messageId "m" :role "ROLE_UNSPECIFIED" :parts [{:text "x"}]}))))
  (is (= -32602 (:code (c/encode c/->task {:id "t" :status {:state "TASK_STATE_WORKING"}}))) "contextId required")
  (is (= -32602 (:code (c/encode c/->part {:text "a" :url "u"})))))

(deftest timestamp-defaults-to-now
  (let [t (c/task->map (c/->task {:id "t" :contextId "c" :status {:state "TASK_STATE_WORKING"}}))]
    (is (string? (get-in t [:status :timestamp])))))
