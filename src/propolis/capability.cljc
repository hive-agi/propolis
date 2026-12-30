(ns propolis.capability
  "Capability flags derived from the ports an implementation satisfies (the
  single-source lever): a flag can never be advertised without its port.

  Sits above the protocol contexts (A2A, ACP, MCP) (it reads their ports), so it is not in
  propolis.core, which names no protocol."
  (:require [propolis.a2a.v1.ports :as a2a]
            [propolis.acp.v1.ports :as acp]
            [propolis.mcp.ports :as mcp]
            [propolis.mcp.revisions :as mcp-rev]))

(defn a2a-capabilities
  "impl -> lf.a2a.v1 AgentCapabilities flags."
  [impl]
  {:streaming         (satisfies? a2a/IA2AStreamer impl)
   :pushNotifications (satisfies? a2a/IA2APushConfigs impl)
   :extendedAgentCard (satisfies? a2a/IA2AExtendedCard impl)})

(defn acp-agent-capabilities
  "impl -> the port-derived part of ACP v1 InitializeResponse.agentCapabilities:
  - IAcpSessionRestore -> :loadSession true, :sessionCapabilities {:resume {}}
  - IAcpSessionCatalog -> :sessionCapabilities {:list {} :delete {} :close {}}
  - IAcpSessionOptions -> :sessionCapabilities {:options {}}
  - IAcpSessionTitler  -> :sessionCapabilities {:title {}}
  - IAcpAuthStatus     -> :auth {:status {}}, :auth absent without the port"
  [impl]
  (let [catalog? (satisfies? acp/IAcpSessionCatalog impl)
        restore? (satisfies? acp/IAcpSessionRestore impl)]
    (cond-> {:loadSession restore?
             :sessionCapabilities (cond-> {}
                                    catalog? (assoc :list {} :delete {} :close {})
                                    restore? (assoc :resume {})
                                    (satisfies? acp/IAcpSessionOptions impl) (assoc :options {})
                                    (satisfies? acp/IAcpSessionTitler impl) (assoc :title {}))}
      (satisfies? acp/IAcpAuthStatus impl) (assoc :auth {:status {}}))))

(defn a2a-honest?
  "True when no flag in `caps` is claimed without its port."
  [impl caps]
  (let [real (a2a-capabilities impl)]
    (every? (fn [[k v]] (or (not v) (get real k))) (select-keys caps (keys real)))))

(defn acp-client-capabilities
  "client impl -> the port-derived part of ACP v1 ClientCapabilities (the
  clientCapabilities an editor sends in initialize). Absent flags are omitted:
  - IAcpFileSystem -> :fs {:readTextFile true :writeTextFile true}
  - IAcpTerminals  -> :terminal true
  - IAcpElicitor   -> :elicitation {:form {}} (form, the base mode; the port is
    mode-agnostic, so a client that also serves url mode adds :url {})."
  [impl]
  (cond-> {}
    (satisfies? acp/IAcpFileSystem impl) (assoc :fs {:readTextFile true :writeTextFile true})
    (satisfies? acp/IAcpTerminals impl) (assoc :terminal true)
    (satisfies? acp/IAcpElicitor impl) (assoc :elicitation {:form {}})))

(defn acp-client-honest?
  "True when `caps` (a ClientCapabilities map) claims nothing the client impl
  does not implement (ACP-CLIENTCAP-001..003): an fs flag needs IAcpFileSystem,
  terminal needs IAcpTerminals, any elicitation mode needs IAcpElicitor.
  Capabilities with no port here (session, plan, auth, subagents) are not judged."
  [impl caps]
  (let [real (acp-client-capabilities impl)
        fs? (some true? (vals (select-keys (:fs caps) [:readTextFile :writeTextFile])))
        elicit? (some some? (vals (select-keys (:elicitation caps) [:form :url])))]
    (and (or (not fs?) (contains? real :fs))
         (or (not (true? (:terminal caps))) (contains? real :terminal))
         (or (not elicit?) (contains? real :elicitation)))))

(defn mcp-server-capabilities
  "(server impl, revision) -> the port-derived part of MCP ServerCapabilities
  (InitializeResult.capabilities in the legacy era, DiscoverResult.capabilities
  in the modern one). Absent flags are omitted:
  - IMcpToolCatalog and IMcpToolCaller     -> :tools {}
  - IMcpResourceCatalog and IMcpResourceReader -> :resources {}
  - IMcpPromptCatalog                      -> :prompts {}
  - IMcpCompleter                          -> :completions {} (from 2025-03-26)
  listChanged and subscribe are not derived: no port says a server emits
  change notifications, so the caller adds them."
  [impl revision]
  (cond-> {}
    (and (satisfies? mcp/IMcpToolCatalog impl) (satisfies? mcp/IMcpToolCaller impl)) (assoc :tools {})
    (and (satisfies? mcp/IMcpResourceCatalog impl) (satisfies? mcp/IMcpResourceReader impl)) (assoc :resources {})
    (satisfies? mcp/IMcpPromptCatalog impl) (assoc :prompts {})
    (and (satisfies? mcp/IMcpCompleter impl) (mcp-rev/feature? revision :completions-capability))
    (assoc :completions {})))

(defn mcp-client-capabilities
  "(client impl, revision) -> the port-derived part of MCP ClientCapabilities:
  - IMcpSampler       -> :sampling {}
  - IMcpRootsProvider -> :roots {}
  - IMcpElicitor      -> :elicitation {} (from 2025-06-18; form is the base
                         mode, so a client that also serves url mode adds it)."
  [impl revision]
  (cond-> {}
    (satisfies? mcp/IMcpSampler impl) (assoc :sampling {})
    (satisfies? mcp/IMcpRootsProvider impl) (assoc :roots {})
    (and (satisfies? mcp/IMcpElicitor impl) (mcp-rev/feature? revision :elicitation)) (assoc :elicitation {})))

(defn mcp-honest?
  "True when `caps` (a ServerCapabilities or ClientCapabilities map) claims
  none of tools, resources, prompts, completions, sampling, roots or
  elicitation without its ports. `side` is :server or :client. Capabilities
  with no port here (logging, experimental, extensions, tasks) are not judged."
  [impl side revision caps]
  (let [real (case side
               :server (mcp-server-capabilities impl revision)
               :client (mcp-client-capabilities impl revision))
        judged (case side
                 :server [:tools :resources :prompts :completions]
                 :client [:sampling :roots :elicitation])]
    (every? #(or (not (contains? caps %)) (contains? real %)) judged)))
