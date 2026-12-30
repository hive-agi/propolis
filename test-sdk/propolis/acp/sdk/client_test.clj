(ns propolis.acp.sdk.client-test
  "propolis.acp.sdk.client driven in-process against the propolis agent
  (propolis.acp.sdk.agent, the mirror) over the SDK's own JSON-RPC framing on
  piped streams: loopback, both sides propolis.

  What is checked here is what the client ADAPTER owns: honest client
  capabilities derived from ports, the caller-supplied handler fns (the
  hive-guard hook point for session/request_permission, the fs handlers),
  session/update streaming, session/cancel, the PromptResponse._meta decode
  (the trap behind hive-agent PR 324), and the error mapping of an SDK
  failure onto propolis.core.errors."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [malli.core :as m]
            [propolis.acp.sdk.agent :as agent]
            [propolis.acp.sdk.client :as client]
            [propolis.acp.sdk.codec :as c]
            [propolis.acp.v1.ports :as ports]
            [propolis.acp.v1.schema :as schema]
            [propolis.core.errors :as errors])
  (:import (com.agentclientprotocol.sdk.agent AcpAgent AcpAgent$InitializeHandler
                                              AcpAgent$NewSessionHandler AcpAgent$PromptHandler
                                              AcpAsyncAgent PromptContext SessionClient)
           (com.agentclientprotocol.sdk.agent.transport StdioAcpAgentTransport)
           (com.agentclientprotocol.sdk.error AcpCapabilityException AcpProtocolException
                                              AcpTimeoutException)
           (com.agentclientprotocol.sdk.json AcpJsonMapper TypeRef)
           (com.agentclientprotocol.sdk.spec AcpClientTransport AcpSchema AcpSchema$InitializeResponse
                                             AcpSchema$NewSessionResponse AcpSchema$PermissionOption
                                             AcpSchema$PermissionOptionKind AcpSchema$PromptResponse
                                             AcpSchema$ReadTextFileRequest
                                             AcpSchema$RequestPermissionRequest AcpSchema$StopReason
                                             AcpSchema$ToolCallUpdate)
           (java.io BufferedReader InputStreamReader PipedInputStream PipedOutputStream PrintWriter)
           (java.util.concurrent CountDownLatch TimeUnit)
           (java.util.function Consumer Function)
           (reactor.core.publisher Mono)))

(def ^AcpJsonMapper mapper (AcpJsonMapper/createDefault))

;; ---------------------------------------------------------------------------
;; A loopback AcpClientTransport over two pipes

(defn- loopback-transport
  ^AcpClientTransport [^PipedOutputStream to-agent ^PipedInputStream from-agent]
  (let [out (PrintWriter. to-agent true)
        closed (atom false)]
    (reify AcpClientTransport
      (connect [_ handler]
        (let [rdr (BufferedReader. (InputStreamReader. from-agent "UTF-8"))
              ^Function f handler]
          (doto (Thread. (fn []
                           (try
                             (loop []
                               (when-let [line (.readLine rdr)]
                                 (when-let [msg (try (AcpSchema/deserializeJsonRpcMessage mapper line)
                                                     (catch Throwable _ nil))]
                                   (.subscribe ^Mono (.apply f (Mono/just msg))
                                               (reify Consumer (accept [_ _] nil))
                                               (reify Consumer (accept [_ _] nil))))
                                 (recur)))
                             (catch Throwable _ nil))))
            (.setDaemon true)
            (.start)))
        (Mono/empty))
      (sendMessage [_ msg]
        (locking out
          (when-not @closed
            (.println out (.writeValueAsString mapper msg))
            (.flush out)))
        (Mono/empty))
      (closeGracefully [_]
        (reset! closed true) (locking out (.flush out)) (Mono/empty))
      (close [_] (reset! closed true))
      (unmarshalFrom [_ v ref] (.convertValue mapper v ^TypeRef ref)))))

;; ---------------------------------------------------------------------------
;; A propolis.acp.v1 AGENT impl (what the client talks to in the loopback)

(defn- echo-agent
  [state]
  (reify
    ports/IAcpInitializer
    (initialize [_ req]
      {:protocolVersion (:protocolVersion req)
       :agentCapabilities {:loadSession false}
       :authMethods [{:id "login" :name "Login"}]
       :agentInfo {:name "echo" :version "0.0.1"}})
    ports/IAcpSessions
    (new-session [_ _] {:sessionId "s-1"})
    ports/IAcpPrompter
    (prompt [_ req emit!]
      (let [text (get-in req [:prompt 0 :text])]
        (swap! state assoc :last-prompt req)
        (if (= text "wait")
          (do (.await ^CountDownLatch (:release @state) 5 TimeUnit/SECONDS)
              {:stopReason "end_turn"})
          (do (emit! {:sessionUpdate "agent_message_chunk"
                      :content {:type "text" :text (str "echo " text)}})
              (emit! {:sessionUpdate "agent_message_chunk"
                      :content {:type "text" :text "done"}})
              (cond-> {:stopReason "end_turn"}
                (= text "meta") (assoc :_meta {:k "v"}))))))
    (cancel [_ notif]
      (swap! state assoc :cancelled notif)
      (.countDown ^CountDownLatch (:release @state))
      nil)))

;; ---------------------------------------------------------------------------
;; A propolis.acp.v1 CLIENT impl: the ports the client serves for the agent

(defn- client-ports
  []
  (reify
    ports/IAcpPermissionGate
    (request-permission [_ _] {:outcome {:outcome "selected" :optionId "allow"}})
    ports/IAcpFileSystem
    (read-text-file [_ _] {:content "hello from the client"})
    (write-text-file [_ _] {})))

(def ^:dynamic *loop* nil)

(use-fixtures :each
  (fn [t]
    (let [to-agent (PipedOutputStream.)
          agent-in (PipedInputStream. to-agent 65536)
          from-agent (PipedInputStream. 65536)
          agent-out (PipedOutputStream. from-agent)
          state (atom {:release (CountDownLatch. 1)})
          a (agent/build-agent (echo-agent state)
                               {:transport (StdioAcpAgentTransport. mapper agent-in agent-out)
                                :agent-info {:name "echo" :version "0.0.1"}
                                :cancel-grace-ms 300})
          _ (.block (.start ^AcpAsyncAgent a))
          updates (atom [])
          cl (client/build-client (client-ports)
                                  {:transport (loopback-transport to-agent from-agent)
                                   :client-info {:name "propolis-test" :version "0.1"}
                                   :on-update (fn [n] (swap! updates conj n))})]
      (try
        (binding [*loop* {:client cl :state state :updates updates :agent a}]
          (t))
        (finally
          (try (client/close! cl) (catch Throwable _ nil))
          (try (.close ^AcpAsyncAgent a) (catch Throwable _ nil)))))))

;; ---------------------------------------------------------------------------
;; Loopback tests

(deftest initialize-negotiates
  (let [{:keys [client]} *loop*]
    (let [r (client/initialize! client)]
      (is (= 1 (:protocolVersion r)) "ACP-INIT-002")
      (is (= "echo" (get-in r [:agentInfo :name])))
      (is (= [{:id "login" :name "Login"}] (:authMethods r))))))

(deftest client-capabilities-are-derived-not-claimed
  (testing "the loopback impl serves fs only: terminal is never advertised"
    (let [{:keys [client]} *loop*]
      (is (= {:fs {:readTextFile true :writeTextFile true}} (:capabilities client)))))
  (testing "a caller fn advertises fs; terminal needs all five handlers (the SDK's rule)"
    (is (= {:fs {:readTextFile true :writeTextFile true}}
           (client/client-capabilities nil {:read-text-file (fn [_] {}) :write-text-file (fn [_] {})})))
    (is (= {} (client/client-capabilities nil {:create-terminal (fn [_] {})}))
        "one terminal handler is not terminal")
    (is (= {:terminal true}
           (client/client-capabilities nil {:create-terminal (fn [_] {})
                                            :terminal-output (fn [_] {})
                                            :release-terminal (fn [_] {})
                                            :wait-for-exit (fn [_] {})
                                            :kill-terminal (fn [_] {})}))))
  (testing "a port impl derives its own flags through propolis.capability"
    (is (= {:fs {:readTextFile true :writeTextFile true}}
           (client/client-capabilities (client-ports) nil)))))

(deftest new-session-and-a-streamed-prompt
  (let [{:keys [client updates]} *loop*]
    (client/initialize! client)
    (let [s (client/new-session! client {:cwd "/tmp" :mcpServers []})
          r (client/prompt! client {:sessionId (:sessionId s)
                                    :prompt [{:type "text" :text "hi"}]})]
      (is (= "s-1" (:sessionId s)))
      (is (= "end_turn" (:stopReason r)))
      (testing "updates arrive in order, decoded through the propolis codec"
        (is (= ["echo hi" "done"]
               (->> @updates
                    (filter #(= "agent_message_chunk" (get-in % [:update :sessionUpdate])))
                    (map #(get-in % [:update :content :text]))))))
      (is (= "s-1" (:sessionId (first @updates))))
      (is (every? #(m/validate schema/SessionNotification %) @updates)
          "every streamed notification validates against the v1 schema"))))

(deftest prompt-response-meta-is-decoded-not-refused
  ;; hive-agent PR 324 NO-SHIP: {"stopReason":"end_turn","_meta":{"k":"v"}}
  ;; read as :failed when _meta is typed string-keyed and the reader
  ;; keywordizes JSON keys.
  (let [{:keys [client]} *loop*]
    (client/initialize! client)
    (client/new-session! client {:cwd "/tmp" :mcpServers []})
    (let [r (client/prompt! client {:sessionId "s-1" :prompt [{:type "text" :text "meta"}]})]
      (is (not (errors/error? r)) "a response with _meta is a prompt response, not an error")
      (is (= "end_turn" (:stopReason r)))
      (is (= {"k" "v"} (:_meta r)) "_meta crosses the schema"))
    (testing "prompt-response refuses a stop reason the schema does not name"
      (is (= "end_turn"
             (:stopReason (client/prompt-response
                           (AcpSchema$PromptResponse. (AcpSchema$StopReason/of "end_turn") nil)))))
      (is (errors/error?
           (client/prompt-response
            (AcpSchema$PromptResponse. (AcpSchema$StopReason/of "not_a_stop_reason") nil)))))))

(deftest cancel-during-a-turn
  (let [{:keys [client state]} *loop*]
    (client/initialize! client)
    (client/new-session! client {:cwd "/tmp" :mcpServers []})
    (let [f (future (client/prompt! client {:sessionId "s-1"
                                            :prompt [{:type "text" :text "wait"}]}))]
      (Thread/sleep 300)
      (client/cancel! client "s-1")
      (let [r (deref f 5000 :timeout)]
        (is (map? r) "the prompt still settles")
        (is (= "cancelled" (:stopReason r)) "ACP-CANCEL-002")
        (is (= "s-1" (:sessionId (:cancelled @state))) "the agent's cancel port saw the cancel")))))

(deftest protocol-error-keeps-its-code
  (let [{:keys [client]} *loop*]
    (client/initialize! client)
    (let [r (client/prompt! client {:sessionId "nope" :prompt [{:type "text" :text "hi"}]})]
      (is (errors/error? r))
      (is (= :acp/resource-not-found (:propolis/error r)) "an unknown session is -32002")
      (is (= -32002 (:code r))))))

(deftest an-unnegotiated-method-is-method-not-found
  (let [{:keys [client]} *loop*]
    (client/initialize! client)
    (let [r (client/load-session! client {:sessionId "s-1" :cwd "/tmp" :mcpServers []})]
      (is (errors/error? r))
      (is (= :jsonrpc/method-not-found (:propolis/error r)) "loadSession false: the agent answers -32601")
      (is (= -32601 (:code r))))))

(deftest a-refused-request-map-is-invalid-params
  (let [{:keys [client]} *loop*]
    (client/initialize! client)
    (is (= -32602 (:code (client/new-session! client {:cwd "/tmp"}))) "mcpServers is required")
    (is (= -32602 (:code (client/prompt! client {:sessionId "s-1"}))) "prompt is required")))

(deftest close-is-idempotent
  (let [{:keys [client]} *loop*]
    (client/initialize! client)
    (is (or (nil? (client/close! client)) (errors/error? (client/close! client))))
    (is (or (nil? (client/close! client)) (errors/error? (client/close! client))))))

;; ---------------------------------------------------------------------------
;; Pure mapping: SDK exceptions -> propolis error values

(deftest sdk-error-kinds
  (is (= :acp/auth-required (:propolis/error (client/sdk-error (AcpProtocolException. -32000 "Authentication required")))))
  (is (= :acp/resource-not-found (:propolis/error (client/sdk-error (AcpProtocolException. -32002 "Unknown session")))))
  (is (= :acp/unsupported-protocol-version (:propolis/error (client/sdk-error (AcpProtocolException. -32022 "Unsupported protocol version")))))
  (is (= :jsonrpc/invalid-params (:propolis/error (client/sdk-error (AcpProtocolException. -32602 "bad")))))
  (is (= :jsonrpc/internal-error (:propolis/error (client/sdk-error (AcpTimeoutException. (java.util.concurrent.TimeoutException.))))))
  (is (= :jsonrpc/method-not-found
         (:propolis/error (client/sdk-error (AcpCapabilityException. "terminal" "not negotiated"))))))

;; ---------------------------------------------------------------------------
;; stdio transport: the spawn spec is data, checked without spawning

(deftest agent-parameters-spawn-spec
  (let [p (client/agent-parameters {:command "java" :args ["-cp" "x" "Main"] :env {"A" "b"} :inherit-environment? false})]
    (is (= "java" (.getCommand p)))
    (is (= ["-cp" "x" "Main"] (vec (.getArgs p))))
    (is (= "b" (get (into {} (.getEnv p)) "A")) "the caller's env is merged into the SDK's default set")
    (is (false? (.isInheritEnvironment p))))
  (testing "the environment is inherited by default"
    (is (true? (.isInheritEnvironment (client/agent-parameters {:command "x"})))))
  (testing "a blank command is refused where it is built"
    (is (thrown? clojure.lang.ExceptionInfo (client/agent-parameters {:command ""})))))

(deftest stdio-transport-builds
  (is (some? (client/stdio-transport {:command "echo" :args ["hi"]})))
  (is (some? (client/stdio-transport {:command "echo"} mapper))))

;; ---------------------------------------------------------------------------
;; The agent calls BACK on the client: the caller fns are what answer
;; (a raw SDK agent, built through the SDK's own builder, whose prompt handler
;; calls session/request_permission then fs/read_text_file on its PromptContext)

(defn- agent-that-calls-back
  ^AcpAsyncAgent [^StdioAcpAgentTransport t]
  (let [b (AcpAgent/async t)
        done (Mono/just (AcpSchema$PromptResponse. (AcpSchema$StopReason/of "end_turn")))]
    (.initializeHandler b (reify AcpAgent$InitializeHandler
                            (handle [_ _]
                              (Mono/just (c/->initialize-response
                                          {:protocolVersion 1
                                           :agentInfo {:name "cb" :version "0.0.1"}})))))
    (.newSessionHandler b (reify AcpAgent$NewSessionHandler
                            (handle [_ _] (Mono/just (AcpSchema$NewSessionResponse. "s-1")))))
    (.promptHandler b (reify AcpAgent$PromptHandler
                        (handle [_ req ctx]
                          (let [^SessionClient sc (.client ^PromptContext ctx)
                                perm (AcpSchema$PermissionOption. "allow" "Allow"
                                                                  (AcpSchema$PermissionOptionKind. "allow_once"))
                                tcu (AcpSchema$ToolCallUpdate. "t1" "write" "write"
                                                               nil nil nil nil nil nil nil)]
                            (.flatMap (.flatMap ^Mono
                                                (.requestPermission sc (AcpSchema$RequestPermissionRequest. "s-1" tcu [perm]))
                                                (reify Function
                                                  (apply [_ _]
                                                    (.readTextFile sc (AcpSchema$ReadTextFileRequest.
                                                                       "s-1" "/tmp/notes.txt" nil nil)))))
                                      (reify Function (apply [_ _] done)))))))
    (.build b)))

(defn- with-sdk-agent
  [opts f]
  (let [to-agent (PipedOutputStream.)
        agent-in (PipedInputStream. to-agent 65536)
        from-agent (PipedInputStream. 65536)
        agent-out (PipedOutputStream. from-agent)
        a (agent-that-calls-back (StdioAcpAgentTransport. mapper agent-in agent-out))
        _ (.block (.start a))
        cl (client/build-client nil
                                (merge {:transport (loopback-transport to-agent from-agent)
                                        :client-info {:name "propolis-test" :version "0.1"}}
                                       opts))]
    (try (f cl)
         (finally
           (try (client/close! cl) (catch Throwable _ nil))
           (try (.close a) (catch Throwable _ nil))))))

(deftest caller-fns-answer-the-agent-callbacks
  (let [perm (atom nil)
        rtf (atom nil)
        r (with-sdk-agent
            {:request-permission (fn [req] (reset! perm req) {:outcome {:outcome "selected" :optionId "allow"}})
             :read-text-file (fn [req] (reset! rtf req) {:content "from the caller fn"})}
            (fn [cl]
              (client/initialize! cl)
              (client/new-session! cl {:cwd "/tmp" :mcpServers []})
              (client/prompt! cl {:sessionId "s-1" :prompt [{:type "text" :text "go"}]})))]
    (is (not (errors/error? r)) (str "the turn answered: " (pr-str r)))
    (is (= "s-1" (:sessionId @perm)) "the permission hook got the request")
    (is (= ["allow"] (mapv :optionId (:options @perm))) "options decoded to wire maps")
    (is (= "/tmp/notes.txt" (:path @rtf)) "the fs handler got the request")
    (is (= "s-1" (:sessionId @rtf)))))

(deftest caps-follow-the-handlers-supplied
  (with-sdk-agent
    {:read-text-file (fn [_] {:content ""})
     :request-permission (fn [_] {:outcome {:outcome "cancelled"}})}
    (fn [cl]
      (is (= {:fs {:readTextFile true}} (:capabilities cl))
          "only what was supplied is claimed: writeTextFile and terminal are absent"))))

(defn- auth-status-seen
  "Build a client over a transport that only delivers, hand it one
  auth/status_update line, and answer what `client-args` ([impl opts], built
  from a promise) received. `params` is the params JSON text."
  [params client-args]
  (let [inbound (promise)
        seen (promise)
        transport (reify AcpClientTransport
                    (connect [_ handler] (deliver inbound handler) (Mono/empty))
                    (sendMessage [_ _] (Mono/empty))
                    (closeGracefully [_] (Mono/empty))
                    (close [_])
                    (unmarshalFrom [_ v ref] (.convertValue mapper v ^TypeRef ref)))
        [impl opts] (client-args seen)
        cl (client/build-client impl (assoc opts :transport transport))
        line (str "{\"jsonrpc\":\"2.0\",\"method\":\"auth/status_update\",\"params\":" params "}")]
    (try
      (.subscribe ^Mono (.apply ^Function (deref inbound 5000 nil)
                                (Mono/just (AcpSchema/deserializeJsonRpcMessage mapper line))))
      (deref seen 5000 :timeout)
      (finally (client/close! cl)))))

(deftest auth-status-updates-reach-the-client
  (let [status {:state "unauthenticated" :accounts [{:label "API key" :active false}]}
        params "{\"state\":\"unauthenticated\",\"accounts\":[{\"label\":\"API key\",\"active\":false}]}"]
    (is (m/validate schema/AuthStatusUpdateNotification status))
    (testing "a caller fn"
      (is (= status (auth-status-seen params (fn [seen] [nil {:on-auth-status #(deliver seen %)}])))))
    (testing "the port"
      (is (= status (auth-status-seen
                     params
                     (fn [seen] [(reify ports/IAcpAuthStatusListener
                                   (auth-status-changed [_ notif] (deliver seen notif)))
                                 {}])))))))

(deftest a-malformed-accounts-value-does-not-lose-the-state
  (doseq [[accounts expected]
          {"\"bad\"" {:state "x"}
           "7" {:state "x"}
           "{\"label\":\"a\"}" {:state "x"}
           "null" {:state "x"}
           "[]" {:state "x" :accounts []}
           "[\"bad\",{\"label\":\"a\",\"name\":null,\"active\":\"yes\"},null,{\"name\":\"no label\"}]" {:state "x" :accounts [{:label "a"}]}}
          :let [seen (auth-status-seen (str "{\"state\":\"x\",\"accounts\":" accounts "}")
                                       (fn [seen] [nil {:on-auth-status #(deliver seen %)}]))]]
    (is (= expected seen) accounts)
    (is (m/validate schema/AuthStatusUpdateNotification seen) accounts)))
