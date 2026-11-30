(ns propolis.acp.sdk.codec-test
  "The ACP codec against the official java-sdk (acp-core 0.81.0) as the oracle:
  map -> SDK record -> AcpJsonMapper wire JSON -> record -> map round trips
  over malli-generated maps, the method table against AcpSchema/METHOD_*, the
  error table against the ACP code table, and mutants of the codec that the
  round trip must catch."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.properties :as prop]
            [hive-test.trifecta :refer [deftrifecta]]
            [malli.generator :as mg]
            [propolis.acp.sdk.codec :as c]
            [propolis.acp.v1.methods :as methods]
            [propolis.acp.v1.schema :as schema]
            [propolis.core.errors :as errors])
  (:import (com.agentclientprotocol.sdk.json AcpJsonMapper)
           (com.agentclientprotocol.sdk.spec AcpSchema AcpSchema$CancelNotification AcpSchema$InitializeRequest
                                             AcpSchema$NewSessionRequest AcpSchema$NewSessionResponse
                                             AcpSchema$PromptRequest AcpSchema$PromptResponse
                                             AcpSchema$SessionNotification)
           (java.lang.reflect Field Modifier)))

(def ^AcpJsonMapper mapper (AcpJsonMapper/createDefault))

(defn- wire-trip
  "map -> record (codec) -> JSON (SDK) -> record (SDK) -> map (codec)."
  [to-rec from-rec ^Class cls m]
  (let [json (.writeValueAsString mapper (to-rec m))]
    (from-rec (.readValue mapper json cls))))

(def shapes
  [["SessionNotification" schema/SessionNotification c/->session-notification c/session-notification->map AcpSchema$SessionNotification]
   ["InitializeRequest" schema/InitializeRequest c/->initialize-request c/initialize-request->map AcpSchema$InitializeRequest]
   ["NewSessionRequest" schema/NewSessionRequest c/->new-session-request c/new-session-request->map AcpSchema$NewSessionRequest]
   ["NewSessionResponse" schema/NewSessionResponse c/->new-session-response c/new-session-response->map AcpSchema$NewSessionResponse]
   ["PromptRequest" schema/PromptRequest c/->prompt-request c/prompt-request->map AcpSchema$PromptRequest]
   ["PromptResponse" schema/PromptResponse c/->prompt-response c/prompt-response->map AcpSchema$PromptResponse]
   ["CancelNotification" schema/CancelNotification c/->cancel-notification c/cancel-notification->map AcpSchema$CancelNotification]])

(defmacro ^:private round-trip-spec [sym idx]
  `(defspec ~sym 100
     (let [[_# s# to# from# cls#] (nth shapes ~idx)]
       (prop/for-all [m# (mg/generator s#)]
         (= m# (wire-trip to# from# cls# m#))))))

(round-trip-spec session-notification-round-trip 0)
(round-trip-spec initialize-request-round-trip 1)
(round-trip-spec new-session-request-round-trip 2)
(round-trip-spec new-session-response-round-trip 3)
(round-trip-spec prompt-request-round-trip 4)
(round-trip-spec prompt-response-round-trip 5)
(round-trip-spec cancel-notification-round-trip 6)

;; ---------------------------------------------------------------------------
;; Method table vs AcpSchema/METHOD_*

(defn- sdk-method-constants []
  (set (for [^Field f (.getFields AcpSchema)
             :when (and (str/starts-with? (.getName f) "METHOD_")
                        (Modifier/isStatic (.getModifiers f)))]
         (.get f nil))))

(deftest methods-match-the-sdk
  (let [ours (set (map :method (vals methods/methods)))]
    (is (= (sdk-method-constants) ours) "every SDK method constant, and nothing else")
    (is (= (count ours) (count methods/methods)) "wire names are unique")
    (doseq [[k {:keys [method]}] methods/methods]
      (is (= k (methods/by-name method))))
    (is (every? methods/notification? ["session/cancel" "session/update"]))
    (is (not (methods/notification? "session/prompt")))))

;; ---------------------------------------------------------------------------
;; Errors

(deftest error-codes-match-the-core-table
  (doseq [[kind code] c/error-codes]
    (is (= code (errors/code-of kind)) (str kind))))

(defn error-round-trip* [e] (c/protocol-exception->error (c/->protocol-exception e)))

(deftrifecta error-round-trip propolis.acp.sdk.codec-test/error-round-trip*
  {:golden-path "test/golden/acp-sdk/error-round-trip.edn"
   :cases {"resource-not-found" (errors/error :acp/resource-not-found {:message "Unknown session: s" :data [{:sessionId "s"}]})
           "invalid-request" (errors/error :jsonrpc/invalid-request {:message "before initialize"})
           "internal" (errors/error :jsonrpc/internal-error {:message "boom"})}
   :mutations [["drops-data" (fn [e] (dissoc (c/protocol-exception->error (c/->protocol-exception e)) :data))]
               ["always-internal" (fn [e] (assoc (c/protocol-exception->error (c/->protocol-exception e)) :code -32603))]]})

(deftest encode-answers-a-value-not-a-throw
  ;; NB the SDK is permissive elsewhere: PromptRequest with no prompt, a text
  ;; block with no text and an unknown stopReason all build (StopReason/of).
  (let [r (c/encode c/->session-update {:sessionUpdate "agent_message_chunk"})]
    (is (errors/error? r))
    (is (= -32602 (:code r)))))

;; ---------------------------------------------------------------------------
;; Goldens: the wire JSON the SDK writes, captured, never hand-written

(defn session-update-wire* [u] (into (sorted-map) (c/record->map mapper (c/->session-update u))))

(deftrifecta session-update-wire propolis.acp.sdk.codec-test/session-update-wire*
  {:golden-path "test/golden/acp-sdk/session-update-wire.edn"
   :cases {"agent chunk" {:sessionUpdate "agent_message_chunk" :content {:type "text" :text "hi"}}
           "thought" {:sessionUpdate "agent_thought_chunk" :content {:type "text" :text "hmm"}}
           "tool call" {:sessionUpdate "tool_call" :toolCallId "t1" :title "read" :kind "read" :status "pending"}
           "plan" {:sessionUpdate "plan" :entries [{:content "step" :priority "high" :status "pending"}]}}
   :mutations [["drops-kind" (fn [u] (dissoc (c/record->map mapper (c/->session-update u)) :sessionUpdate))]]})

(deftest stop-reasons-are-the-sdk-values
  (doseq [sr schema/stop-reasons]
    (is (= sr (c/stop-reason->str (c/->stop-reason sr))))))
