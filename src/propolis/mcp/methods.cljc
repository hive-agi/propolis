(ns propolis.mcp.methods
  "MCP JSON-RPC method names per revision, as closed data. Source: the
  ClientRequest, ServerRequest, ClientNotification and ServerNotification
  unions of schema/<revision>/schema.ts (spec commit 2bbace5).

  :side says who SERVES (receives) the method: :server methods a client sends
  to the server, :client methods a server sends to the client, :both either.
  :kind is :request (answered) or :notification (never answered).
  :revisions is the set of revisions whose JSON-RPC unions carry it.
  :input-request is the set of revisions where the method is no longer a
  JSON-RPC request but a request embedded in an InputRequiredResult
  (2026-07-28 multi-round tool results). :side-in overrides :side for a
  revision whose unions narrow it.

  :extension names the MCP extension that defines a method outside the
  core unions (io.modelcontextprotocol/skills: skills/list, skills/get); its
  :revisions are the revisions that extension is specified against, so a
  server that implements it answers it there. `core-methods-in` leaves
  extension methods out."
  (:refer-clojure :exclude [methods]))

(def ^:private legacy #{"2024-11-05" "2025-03-26" "2025-06-18" "2025-11-25"})
(def ^:private every-rev (conj legacy "2026-07-28"))
(def ^:private modern #{"2026-07-28"})
(def ^:private skills-extension "io.modelcontextprotocol/skills")

(def methods
  "kw -> {:method wire-name :side :server|:client|:both :kind :request|:notification
  :revisions #{..}}, plus optional :input-request #{revision} and :side-in
  {revision side}."
  {:initialize               {:method "initialize" :side :server :kind :request :revisions legacy}
   :notifications/initialized {:method "notifications/initialized" :side :server :kind :notification :revisions legacy}
   :ping                     {:method "ping" :side :both :kind :request :revisions legacy}
   :notifications/cancelled  {:method "notifications/cancelled" :side :both :kind :notification :revisions every-rev}
   :notifications/progress   {:method "notifications/progress" :side :both :kind :notification :revisions every-rev
                              :side-in {"2026-07-28" :client}}
   :logging/set-level        {:method "logging/setLevel" :side :server :kind :request :revisions legacy}
   :notifications/message    {:method "notifications/message" :side :client :kind :notification :revisions every-rev}
   :completion/complete      {:method "completion/complete" :side :server :kind :request :revisions every-rev}
   :prompts/list             {:method "prompts/list" :side :server :kind :request :revisions every-rev}
   :prompts/get              {:method "prompts/get" :side :server :kind :request :revisions every-rev}
   :notifications/prompts-list-changed
   {:method "notifications/prompts/list_changed" :side :client :kind :notification :revisions every-rev}
   :resources/list           {:method "resources/list" :side :server :kind :request :revisions every-rev}
   :resources/templates-list {:method "resources/templates/list" :side :server :kind :request :revisions every-rev}
   :resources/read           {:method "resources/read" :side :server :kind :request :revisions every-rev}
   :resources/subscribe      {:method "resources/subscribe" :side :server :kind :request :revisions legacy}
   :resources/unsubscribe    {:method "resources/unsubscribe" :side :server :kind :request :revisions legacy}
   :notifications/resources-list-changed
   {:method "notifications/resources/list_changed" :side :client :kind :notification :revisions every-rev}
   :notifications/resources-updated
   {:method "notifications/resources/updated" :side :client :kind :notification :revisions every-rev}
   :tools/list               {:method "tools/list" :side :server :kind :request :revisions every-rev}
   :tools/call               {:method "tools/call" :side :server :kind :request :revisions every-rev}
   :notifications/tools-list-changed
   {:method "notifications/tools/list_changed" :side :client :kind :notification :revisions every-rev}
   :sampling/create-message  {:method "sampling/createMessage" :side :client :kind :request :revisions legacy
                              :input-request modern}
   :roots/list               {:method "roots/list" :side :client :kind :request :revisions legacy
                              :input-request modern}
   :notifications/roots-list-changed
   {:method "notifications/roots/list_changed" :side :server :kind :notification :revisions legacy}
   :elicitation/create       {:method "elicitation/create" :side :client :kind :request
                              :revisions #{"2025-06-18" "2025-11-25"} :input-request modern}
   :notifications/elicitation-complete
   {:method "notifications/elicitation/complete" :side :client :kind :notification :revisions #{"2025-11-25"}}
   :tasks/get                {:method "tasks/get" :side :both :kind :request :revisions #{"2025-11-25"}}
   :tasks/result             {:method "tasks/result" :side :both :kind :request :revisions #{"2025-11-25"}}
   :tasks/list               {:method "tasks/list" :side :both :kind :request :revisions #{"2025-11-25"}}
   :tasks/cancel             {:method "tasks/cancel" :side :both :kind :request :revisions #{"2025-11-25"}}
   :notifications/tasks-status
   {:method "notifications/tasks/status" :side :both :kind :notification :revisions #{"2025-11-25"}}
   :server/discover          {:method "server/discover" :side :server :kind :request :revisions modern}
   :subscriptions/listen     {:method "subscriptions/listen" :side :server :kind :request :revisions modern}
   :notifications/subscriptions-acknowledged
   {:method "notifications/subscriptions/acknowledged" :side :client :kind :notification :revisions modern}
   ;; io.modelcontextprotocol/skills (SEP-2640), specified against 2026-07-28.
   :skills/list              {:method "skills/list" :side :server :kind :request :revisions modern
                              :extension skills-extension}
   :skills/get               {:method "skills/get" :side :server :kind :request :revisions modern
                              :extension skills-extension}})

(defn method-name "kw -> wire method name, or nil." [kw] (get-in methods [kw :method]))

(def by-name "wire method name -> kw." (into {} (map (fn [[k v]] [(:method v) k])) methods))

(defn methods-in
  "revision -> sorted set of the wire names its JSON-RPC unions carry."
  [revision]
  (into (sorted-set) (keep (fn [[_ v]] (when (contains? (:revisions v) revision) (:method v)))) methods))

(defn core-methods-in
  "revision -> sorted set of the wire names the core JSON-RPC unions of that
  revision carry (no extension method)."
  [revision]
  (into (sorted-set)
        (keep (fn [[_ v]] (when (and (contains? (:revisions v) revision) (nil? (:extension v))) (:method v))))
        methods))

(defn extension-of
  "The extension id that defines wire method `method`, or nil for a core
  method (or an unknown one)."
  [method]
  (get-in methods [(by-name method) :extension]))

(defn extension-methods
  "extension id -> sorted set of the wire names it defines."
  [extension]
  (into (sorted-set) (keep (fn [[_ v]] (when (= extension (:extension v)) (:method v)))) methods))

(defn served-by
  "(revision, :server|:client) -> sorted set of the wire names that side
  serves in that revision (a :both method counts for each side)."
  [revision side]
  (into (sorted-set)
        (keep (fn [[_ v]]
                (let [s (get-in v [:side-in revision] (:side v))]
                  (when (and (contains? (:revisions v) revision) (#{side :both} s)) (:method v)))))
        methods))

(defn notification?
  "True when the wire method is a notification (in any revision)."
  [method]
  (= :notification (get-in methods [(by-name method) :kind])))

(defn input-request?
  "True when, in `revision`, `method` travels inside an InputRequiredResult
  instead of as a JSON-RPC request."
  [revision method]
  (contains? (get-in methods [(by-name method) :input-request] #{}) revision))
