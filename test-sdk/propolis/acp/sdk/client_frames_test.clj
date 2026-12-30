(ns propolis.acp.sdk.client-frames-test
  "The client-side ACP frames of propolis.acp.v1.schema against the official
  java-sdk records (acp-core 0.84.0) as a second oracle: map -> record
  (AcpJsonMapper convertValue) -> map, over malli-generated maps. This is
  the codec's generic path (record->map / map->record) for every method with
  no hand codec.

  Where acp-core 0.84.0 lags the upstream schema (release schema-v1.39.1)
  the generator is narrowed, and says so: systemPrompt and configOptions are
  not members of its session-setup requests, and session/options,
  session/set_title, auth/status and auth/status_update have no records. The
  generic path keywordizes every key, so a payload's string keys come back as
  keywords: compared after <-wire."
  (:require [clojure.test :refer [deftest is]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.properties :as prop]
            [malli.generator :as mg]
            [malli.util :as mu]
            [propolis.acp.sdk.codec :as c]
            [propolis.acp.v1.schema :as s]
            [propolis.acp.v1.schema-test :as st])
  (:import (com.agentclientprotocol.sdk.json AcpJsonMapper)))

(def ^AcpJsonMapper mapper (AcpJsonMapper/createDefault))

(defn- record-class ^Class [n] (Class/forName (str "com.agentclientprotocol.sdk.spec.AcpSchema$" n)))

(defn- sdk-setup
  "The members of a session setup request acp-core 0.84.0 models: no
  systemPrompt and no configOptions."
  [schema]
  (reduce mu/dissoc schema [:systemPrompt :configOptions]))

(def frames
  "[SDK record name, propolis schema]. KillTerminalCommand* is the SDK's name
  for terminal/kill."
  [["RequestPermissionRequest" s/RequestPermissionRequest] ["RequestPermissionResponse" s/RequestPermissionResponse]
   ["ReadTextFileRequest" s/ReadTextFileRequest] ["ReadTextFileResponse" s/ReadTextFileResponse]
   ["WriteTextFileRequest" s/WriteTextFileRequest] ["WriteTextFileResponse" s/WriteTextFileResponse]
   ["CreateTerminalRequest" s/CreateTerminalRequest] ["CreateTerminalResponse" s/CreateTerminalResponse]
   ["TerminalOutputRequest" s/TerminalOutputRequest] ["TerminalOutputResponse" s/TerminalOutputResponse]
   ["WaitForTerminalExitRequest" s/WaitForTerminalExitRequest] ["WaitForTerminalExitResponse" s/WaitForTerminalExitResponse]
   ["KillTerminalCommandRequest" s/KillTerminalRequest] ["KillTerminalCommandResponse" s/KillTerminalResponse]
   ["ReleaseTerminalRequest" s/ReleaseTerminalRequest] ["ReleaseTerminalResponse" s/ReleaseTerminalResponse]
   ["LoadSessionRequest" (sdk-setup s/LoadSessionRequest)] ["LoadSessionResponse" s/LoadSessionResponse]
   ["ResumeSessionRequest" (sdk-setup s/ResumeSessionRequest)] ["ResumeSessionResponse" s/ResumeSessionResponse]
   ["ListSessionsRequest" s/ListSessionsRequest] ["ListSessionsResponse" s/ListSessionsResponse]
   ["CloseSessionRequest" s/CloseSessionRequest] ["CloseSessionResponse" s/CloseSessionResponse]
   ["DeleteSessionRequest" s/DeleteSessionRequest] ["DeleteSessionResponse" s/DeleteSessionResponse]
   ["SetSessionModeRequest" s/SetSessionModeRequest] ["SetSessionModeResponse" s/SetSessionModeResponse]
   ["SetSessionConfigOptionRequest" s/SetSessionConfigOptionRequest]
   ["SetSessionConfigOptionResponse" s/SetSessionConfigOptionResponse]
   ["AuthenticateRequest" s/AuthenticateRequest] ["AuthenticateResponse" s/AuthenticateResponse]
   ["LogoutRequest" s/LogoutRequest] ["LogoutResponse" s/LogoutResponse]
   ["CreateElicitationRequest" s/CreateElicitationRequest] ["CreateElicitationResponse" s/CreateElicitationResponse]
   ["CompleteElicitationNotification" s/CompleteElicitationNotification]
   ["CancelRequestNotification" s/CancelRequestNotification]])

(defn- drop-nil-vals
  "The SDK writes no member for null: a null-valued key (requestId nil) comes
  back absent."
  [m]
  (into {} (remove (comp nil? val)) m))

(defn sdk-trip [n m]
  (c/record->map mapper (c/map->record mapper m (record-class n))))

(defn agrees? [n m] (= (st/<-wire (drop-nil-vals m)) (sdk-trip n m)))

(defspec client-frames-agree-with-the-sdk 200
  (prop/for-all [[n m] (mg/generator (into [:or] (for [[n sch] frames] [:tuple [:= n] sch])))]
    (agrees? n m)))

(deftest every-frame-has-a-record-and-agrees
  (doseq [[n schema] frames
          m (mg/sample schema {:size 10 :seed 11})]
    (is (agrees? n m) n)))

(deftest elicitation-capabilities-cross-the-hand-codec
  (let [caps {:fs {:readTextFile true :writeTextFile false} :terminal true
              :auth {:terminal true} :elicitation {:form {} :url {}}}]
    (is (= caps (:clientCapabilities
                 (c/initialize-request->map
                  (.readValue mapper (.writeValueAsString mapper (c/->initialize-request {:protocolVersion 1 :clientCapabilities caps}))
                              com.agentclientprotocol.sdk.spec.AcpSchema$InitializeRequest)))))))
