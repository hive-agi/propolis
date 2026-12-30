(ns propolis.acp.sdk.codec-test
  "The ACP codec against the official java-sdk (acp-core 0.84.0) as the oracle:
  map -> SDK record -> AcpJsonMapper wire JSON -> record -> map round trips
  over malli-generated maps, the method table against AcpSchema/METHOD_*, the
  error table against the ACP code table, and mutants of the codec that the
  round trip must catch."
  (:require [clojure.set :as set]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.properties :as prop]
            [hive-test.trifecta :refer [deftrifecta]]
            [malli.generator :as mg]
            [malli.util :as mu]
            [propolis.acp.sdk.codec :as c]
            [propolis.acp.v1.methods :as methods]
            [propolis.acp.v1.schema :as schema]
            [propolis.core.errors :as errors])
  (:import (com.agentclientprotocol.sdk.json AcpJsonMapper)
           (com.agentclientprotocol.sdk.spec AcpSchema AcpSchema$CancelNotification AcpSchema$InitializeRequest
                                             AcpSchema$InitializeResponse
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

;; acp-core 0.84.0 lacks part of schema-v1.39.1: it has no record for the
;; update kinds plan_update .. session_message_chunk (they cross as
;; UnknownSessionUpdate, nested maps string-keyed), no member for the client
;; capabilities session, subagents and plan, no systemPrompt or configOptions
;; on a session setup request, no agent capability auth.status,
;; sessionCapabilities.options, title or systemPrompt, and none of
;; `methods-the-sdk-lacks`. The oracle
;; judges the subset it models; propolis.acp.v1.schema-test checks the rest
;; against the upstream schema itself.

(def sdk-update-kinds
  #{"user_message_chunk" "agent_message_chunk" "agent_thought_chunk" "tool_call" "tool_call_update"
    "plan" "available_commands_update" "current_mode_update" "config_option_update"
    "session_info_update" "usage_update"})

(def SdkSessionNotification
  (let [[t props & variants] schema/SessionUpdate]
    (mu/assoc schema/SessionNotification :update
              (into [t props] (filter (comp sdk-update-kinds first)) variants))))

(def SdkInitializeRequest
  (mu/assoc schema/InitializeRequest [:clientCapabilities {:optional true}]
            (reduce mu/dissoc schema/ClientCapabilities [:session :subagents :plan])))

(def SdkNewSessionRequest (reduce mu/dissoc schema/NewSessionRequest [:systemPrompt :configOptions]))

(def shapes
  [["SessionNotification" SdkSessionNotification c/->session-notification c/session-notification->map AcpSchema$SessionNotification]
   ["InitializeRequest" SdkInitializeRequest c/->initialize-request c/initialize-request->map AcpSchema$InitializeRequest]
   ["NewSessionRequest" SdkNewSessionRequest c/->new-session-request c/new-session-request->map AcpSchema$NewSessionRequest]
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

(deftest agent-capabilities-the-sdk-models
  (let [trip #(:agentCapabilities
               (wire-trip c/->initialize-response c/initialize-response->map AcpSchema$InitializeResponse
                          {:protocolVersion 1 :agentCapabilities %}))
        base {:loadSession true
              :mcpCapabilities {:http false :sse false}
              :promptCapabilities {:image false :audio false :embeddedContext false}}
        modelled (assoc base
                        :auth {:logout {}}
                        :sessionCapabilities {:list {} :close {} :resume {} :delete {} :fork {} :additionalDirectories {}})]
    (is (= modelled (trip modelled)))
    (testing "the members acp-core 0.84.0 has no field for do not reach the wire"
      (is (= modelled (trip (-> modelled
                                (assoc-in [:auth :status] {})
                                (update :sessionCapabilities assoc :options {} :title {} :systemPrompt {}))))))
    (is (= base (trip (assoc base :auth {:status {}}))))
    (testing "null means not supported, so it is not advertised"
      (is (= (assoc base :sessionCapabilities {:list {}})
             (trip (assoc base :sessionCapabilities {:list {} :additionalDirectories nil}))))
      (is (= base (trip (assoc base :auth {:logout nil :_meta nil})))))
    (is (not (contains? (trip base) :auth)))))

;; ---------------------------------------------------------------------------
;; Method table vs AcpSchema/METHOD_*

(defn- sdk-method-constants []
  (set (for [^Field f (.getFields AcpSchema)
             :when (and (str/starts-with? (.getName f) "METHOD_")
                        (Modifier/isStatic (.getModifiers f)))]
         (.get f nil))))

(def methods-the-sdk-lacks
  "Stable methods of schema-v1.39.1 with no METHOD_ constant in acp-core
  0.84.0. Remove a name here when the SDK gains it."
  #{"session/options" "session/set_title" "auth/status" "auth/status_update"})

(deftest methods-match-the-sdk
  (let [ours (set (map :method (vals methods/methods)))
        sdk (sdk-method-constants)]
    (is (= #{} (set/intersection sdk methods-the-sdk-lacks)) "the SDK still lacks every method named here")
    (is (= (set/union sdk methods-the-sdk-lacks) ours)
        "every SDK method constant, the named missing ones, and nothing else")
    (is (= (count ours) (count methods/methods)) "wire names are unique")
    (doseq [[k {:keys [method]}] methods/methods]
      (is (= k (methods/by-name method))))
    (is (every? methods/notification? ["session/cancel" "session/update" "auth/status_update"]))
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

(deftest a-refused-protocol-version-keeps-its-kind-and-data
  (let [refusal {:propolis/error :acp/unsupported-protocol-version :code -32022
                 :message "Unsupported protocol version" :data {:requested 1 :supported [2]}}]
    (is (= (assoc refusal :data {"requested" 1 "supported" [2]}) (error-round-trip* refusal))
        "data read from the SDK has string keys")))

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
