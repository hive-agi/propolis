(ns propolis.acp.sdk.agent-test
  "propolis.acp.sdk.agent driven over the REAL acp-core StdioAcpAgentTransport
  on piped streams: the test writes raw JSON-RPC lines (what Zed would send)
  and reads the lines the SDK writes back."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [clojure.walk]
            [propolis.acp.sdk.agent :as agent]
            [propolis.acp.sdk.codec :as c]
            [propolis.acp.v1.ports :as ports]
            [propolis.core.errors :as errors])
  (:import (com.agentclientprotocol.sdk.agent.transport StdioAcpAgentTransport)
           (com.agentclientprotocol.sdk.json AcpJsonMapper)
           (java.io BufferedReader InputStreamReader PipedInputStream PipedOutputStream PrintWriter)
           (java.util Map)
           (java.util.concurrent CountDownLatch LinkedBlockingQueue TimeUnit)))

(def ^AcpJsonMapper mapper (AcpJsonMapper/createDefault))

(defn- ->json ^String [m] (.writeValueAsString mapper (c/->json m)))
(defn- <-json [^String s] (clojure.walk/keywordize-keys (c/json->clj (.readValue mapper s Map))))

(defrecord Echo [cancelled release]
  ports/IAcpSessions
  (new-session [_ _] {:sessionId "s-1"})
  ports/IAcpPrompter
  (prompt [_ {:keys [prompt]} emit!]
    (let [text (get-in prompt [0 :text])]
      (if (= text "wait")
        (do (.await ^CountDownLatch release 5 TimeUnit/SECONDS) {:stopReason "end_turn"})
        (do (emit! {:sessionUpdate "agent_message_chunk" :content {:type "text" :text (str "echo " text)}})
            (emit! {:sessionUpdate "agent_message_chunk" :content {:type "text" :text "done"}})
            {:stopReason "end_turn"}))))
  (cancel [_ notif] (reset! cancelled notif) (.countDown ^CountDownLatch release) nil))

(def ^:dynamic *io* nil)

(use-fixtures :each
  (fn [t]
    (let [to-agent (PipedOutputStream.)
          agent-in (PipedInputStream. to-agent 65536)
          from-agent (PipedInputStream. 65536)
          agent-out (PipedOutputStream. from-agent)
          impl (->Echo (atom nil) (CountDownLatch. 1))
          a (agent/build-agent impl {:transport (StdioAcpAgentTransport. mapper agent-in agent-out)
                                     :agent-info {:name "echo" :version "0.0.1"}
                                     :cancel-grace-ms 300})
          lines (LinkedBlockingQueue.)
          rdr (BufferedReader. (InputStreamReader. from-agent "UTF-8"))
          pump (doto (Thread. #(try (loop [] (when-let [l (.readLine rdr)] (.put lines l) (recur)))
                                    (catch Throwable _ nil)))
                 (.setDaemon true) (.start))]
      (.block (.start a))
      (try
        (binding [*io* {:out (PrintWriter. to-agent true) :lines lines :impl impl}]
          (t))
        (finally
          (.interrupt pump)
          (try (.close a) (catch Throwable _ nil)))))))

(defn- send! [m] (doto ^PrintWriter (:out *io*) (.println (->json (merge {:jsonrpc "2.0"} m))) (.flush)))

(defn- next-msg []
  (some-> ^LinkedBlockingQueue (:lines *io*) (.poll 5 TimeUnit/SECONDS) <-json))

(defn- await-response
  "Read lines until the response for `id`; answer [response notifications-seen]."
  [id]
  (loop [seen []]
    (let [m (next-msg)]
      (cond (nil? m) [nil seen]
            (= id (:id m)) [m seen]
            :else (recur (conj seen m))))))

(defn- rpc! [id method params]
  (send! {:id id :method method :params params})
  (await-response id))

(defn- init! []
  (first (rpc! 1 "initialize" {:protocolVersion 1 :clientCapabilities {}})))

(deftest initialize-is-honest
  (let [{:keys [result]} (init!)]
    (is (= 1 (:protocolVersion result)))
    (is (false? (get-in result [:agentCapabilities :loadSession])) "no IAcpSessionRestore -> loadSession false")
    (is (= "echo" (get-in result [:agentInfo :name])))))

(deftest requests-before-initialize-are-refused
  (let [[r] (rpc! 7 "session/new" {:cwd "/tmp" :mcpServers []})]
    (is (= -32600 (get-in r [:error :code])))))

(deftest new-session-and-a-streamed-prompt
  (init!)
  (let [[r] (rpc! 2 "session/new" {:cwd "/tmp" :mcpServers []})
        sid (get-in r [:result :sessionId])
        [p seen] (rpc! 3 "session/prompt" {:sessionId sid :prompt [{:type "text" :text "hi"}]})]
    (is (= "s-1" sid))
    (is (= "end_turn" (get-in p [:result :stopReason])))
    (testing "updates arrive in order, before the response"
      (is (= ["echo hi" "done"]
             (->> seen (filter #(= "session/update" (:method %)))
                  (map #(get-in % [:params :update :content :text]))))))))

(deftest unknown-session-is-resource-not-found
  (init!)
  (let [[p] (rpc! 4 "session/prompt" {:sessionId "nope" :prompt [{:type "text" :text "hi"}]})]
    (is (= -32002 (get-in p [:error :code])))))

(deftest unimplemented-method-is-method-not-found
  (init!)
  (let [[r] (rpc! 5 "session/load" {:sessionId "s-1" :cwd "/tmp" :mcpServers []})]
    (is (= -32601 (get-in r [:error :code])) "no IAcpSessionRestore -> no handler registered")))

(deftest methods-the-sdk-cannot-route-are-not-advertised
  (let [impl (reify
               ports/IAcpSessionOptions (session-options [_ _] {})
               ports/IAcpSessionTitler (set-title [_ {:keys [title]}] {:title title})
               ports/IAcpAuthStatus (auth-status [_ _] {:state "not_required"})
               ports/IAcpAuthenticator (authenticate [_ _] {}) (logout [_ _] {}))]
    (is (= {:loadSession false} (agent/agent-capabilities impl nil)))
    (is (= {:loadSession false :auth {:logout {}}}
           (agent/agent-capabilities impl {:auth {:logout {} :status {}}}))
        "logout has a handler, auth/status has none")
    (is (= {:loadSession false} (agent/agent-capabilities (reify ports/IAcpSessions (new-session [_ _] {}))
                                                          {:auth {:logout {}}}))
        "logout without IAcpAuthenticator is not claimed"))
  (init!)
  (doseq [[id method params] [[11 "session/options" {:cwd "/tmp"}]
                              [12 "session/set_title" {:sessionId "s-1" :title "t"}]
                              [13 "auth/status" {}]]]
    (is (= -32601 (get-in (first (rpc! id method params)) [:error :code])) method)))

(deftest cancel-answers-cancelled
  (init!)
  (rpc! 2 "session/new" {:cwd "/tmp" :mcpServers []})
  (send! {:id 6 :method "session/prompt" :params {:sessionId "s-1" :prompt [{:type "text" :text "wait"}]}})
  (Thread/sleep 200)
  (send! {:method "session/cancel" :params {:sessionId "s-1"}})
  (let [[p] (await-response 6)]
    (is (= "cancelled" (get-in p [:result :stopReason])) "ACP-CANCEL-002")
    (is (= "s-1" (:sessionId @(:cancelled (:impl *io*)))) "the port saw the cancel")))

(deftest pure-helpers
  (is (= {:stopReason "cancelled"} (agent/final-stop-reason true {:stopReason "end_turn"})))
  (is (= {:stopReason "end_turn"} (agent/final-stop-reason false {:stopReason "end_turn"})))
  (is (= 1 (agent/negotiate-version 1)))
  (is (= 1 (agent/negotiate-version 99)))
  (testing "a port error from initialize passes through as a value"
    (let [e (errors/error :jsonrpc/internal-error {:message "x"})]
      (is (= e (agent/initialize-response (reify ports/IAcpInitializer (initialize [_ _] e)) {:protocolVersion 1}))))))
