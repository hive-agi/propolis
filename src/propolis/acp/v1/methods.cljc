(ns propolis.acp.v1.methods
  "ACP protocol-v1 JSON-RPC method names as closed data. Source: the ACP v1
  schema, cross-checked against the official java-sdk constants
  (com.agentclientprotocol.sdk.spec.AcpSchema/METHOD_*, acp-core 0.84.0) by
  propolis.acp.sdk.codec-test/methods-match-the-sdk in test-sdk, which names
  the methods that SDK release lacks, and against
  schema/v1/meta.json (agentMethods, clientMethods, protocolMethods) plus
  meta.unstable.json (session/fork, providers/*) of release schema-v1.39.1.
  No SDK here.

  :side says who SERVES the method: :agent methods an editor calls on the
  agent, :client methods an agent calls back on the editor. :kind is
  :request (has a response) or :notification (never answered).
  $/cancel_request is :both: either peer may send it."
  (:refer-clojure :exclude [methods]))

(def protocol-version
  "The ACP protocol version these tables describe (meta.json `version`): the
  integer protocolVersion of initialize."
  1)

(def methods
  "kw -> {:method wire-name :side :agent|:client :kind :request|:notification}."
  {:initialize                 {:method "initialize"                 :side :agent  :kind :request}
   :authenticate               {:method "authenticate"               :side :agent  :kind :request}
   :logout                     {:method "logout"                     :side :agent  :kind :request}
   :session/new                {:method "session/new"                :side :agent  :kind :request}
   :session/load               {:method "session/load"               :side :agent  :kind :request}
   :session/resume             {:method "session/resume"             :side :agent  :kind :request}
   :session/fork               {:method "session/fork"               :side :agent  :kind :request}
   :session/list               {:method "session/list"               :side :agent  :kind :request}
   :session/close              {:method "session/close"              :side :agent  :kind :request}
   :session/delete             {:method "session/delete"             :side :agent  :kind :request}
   :session/prompt             {:method "session/prompt"             :side :agent  :kind :request}
   :session/set-mode           {:method "session/set_mode"           :side :agent  :kind :request}
   :session/set-config-option  {:method "session/set_config_option"  :side :agent  :kind :request}
   :session/options            {:method "session/options"            :side :agent  :kind :request}
   :session/set-title          {:method "session/set_title"          :side :agent  :kind :request}
   :auth/status                {:method "auth/status"                :side :agent  :kind :request}
   :session/cancel             {:method "session/cancel"             :side :agent  :kind :notification}
   :providers/list             {:method "providers/list"             :side :agent  :kind :request}
   :providers/set              {:method "providers/set"              :side :agent  :kind :request}
   :providers/disable          {:method "providers/disable"          :side :agent  :kind :request}
   :session/update             {:method "session/update"             :side :client :kind :notification}
   :session/request-permission {:method "session/request_permission" :side :client :kind :request}
   :fs/read-text-file          {:method "fs/read_text_file"          :side :client :kind :request}
   :fs/write-text-file         {:method "fs/write_text_file"         :side :client :kind :request}
   :terminal/create            {:method "terminal/create"            :side :client :kind :request}
   :terminal/output            {:method "terminal/output"            :side :client :kind :request}
   :terminal/release           {:method "terminal/release"           :side :client :kind :request}
   :terminal/wait-for-exit     {:method "terminal/wait_for_exit"     :side :client :kind :request}
   :terminal/kill              {:method "terminal/kill"              :side :client :kind :request}
   :elicitation/create         {:method "elicitation/create"         :side :client :kind :request}
   :elicitation/complete       {:method "elicitation/complete"       :side :client :kind :notification}
   :auth/status-update         {:method "auth/status_update"         :side :client :kind :notification}
   :$/cancel-request           {:method "$/cancel_request"           :side :both   :kind :notification}})

(defn method-name "kw -> wire method name, or nil." [kw] (get-in methods [kw :method]))

(def by-name "wire method name -> kw." (into {} (map (fn [[k v]] [(:method v) k])) methods))

(defn agent-methods "Wire names the agent serves." []
  (into (sorted-set) (keep (fn [[_ v]] (when (#{:agent :both} (:side v)) (:method v)))) methods))

(defn client-methods "Wire names the client serves." []
  (into (sorted-set) (keep (fn [[_ v]] (when (#{:client :both} (:side v)) (:method v)))) methods))

(defn notification? "True when the wire method is a notification." [method]
  (= :notification (get-in methods [(by-name method) :kind])))
