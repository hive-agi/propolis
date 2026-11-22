(ns propolis.capability
  "Capability flags derived from the ports an implementation satisfies (the
  single-source lever): a flag can never be advertised without its port.

  Sits above both protocol contexts (it reads their ports), so it is not in
  propolis.core, which names no protocol."
  (:require [propolis.a2a.v1.ports :as a2a]
            [propolis.acp.v1.ports :as acp]))

(defn a2a-capabilities
  "impl -> lf.a2a.v1 AgentCapabilities flags."
  [impl]
  {:streaming         (satisfies? a2a/IA2AStreamer impl)
   :pushNotifications (satisfies? a2a/IA2APushConfigs impl)
   :extendedAgentCard (satisfies? a2a/IA2AExtendedCard impl)})

(defn acp-agent-capabilities
  "impl -> the port-derived part of ACP v1 InitializeResponse.agentCapabilities."
  [impl]
  (let [catalog? (satisfies? acp/IAcpSessionCatalog impl)
        restore? (satisfies? acp/IAcpSessionRestore impl)]
    {:loadSession restore?
     :sessionCapabilities (cond-> {}
                            catalog? (assoc :list {} :delete {} :close {})
                            restore? (assoc :resume {}))}))

(defn a2a-honest?
  "True when no flag in `caps` is claimed without its port."
  [impl caps]
  (let [real (a2a-capabilities impl)]
    (every? (fn [[k v]] (or (not v) (get real k))) (select-keys caps (keys real)))))
