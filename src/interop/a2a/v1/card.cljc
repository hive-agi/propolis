(ns interop.a2a.v1.card
  "Pure AgentCard builders and validators (spec 4.4, 8).

  The capability flags are DERIVED from the ports an implementation satisfies
  (single-source lever): a card built here cannot advertise streaming without
  IA2AStreamer."
  (:require [interop.a2a.v1.ports :as ports]
            [interop.a2a.v1.validate :as v]))

(def well-known-path "/.well-known/agent-card.json")

(def protocol-version
  "Major.Minor only: patch versions MUST NOT appear in cards (spec 3.6)."
  "1.0")

(def bindings
  "The core protocolBinding strings (open set: AgentInterface.protocolBinding is
  an open-form string)."
  #{"JSONRPC" "GRPC" "HTTP+JSON"})

(def port-protocols
  "Port name -> protocol, for the ports this package defines."
  {:IAgentDescriptor  ports/IAgentDescriptor
   :IA2AMessageSender ports/IA2AMessageSender
   :IA2ATaskReader    ports/IA2ATaskReader
   :IA2ATaskCanceller ports/IA2ATaskCanceller
   :IA2AStreamer      ports/IA2AStreamer})

(defn implemented-ports
  "impl -> set of port names it satisfies. Feed it to methods/route."
  [impl]
  (into #{} (keep (fn [[k p]] (when (satisfies? p impl) k))) port-protocols))

(defn capabilities
  "Derive lf.a2a.v1/AgentCapabilities from the ports `impl` satisfies.
  pushNotifications and extendedAgentCard are false: their ports are not part
  of v0.1. `extensions` is passed through."
  ([impl] (capabilities impl nil))
  ([impl extensions]
   (cond-> {:streaming         (satisfies? ports/IA2AStreamer impl)
            :pushNotifications false
            :extendedAgentCard false}
     (seq extensions) (assoc :extensions (vec extensions)))))

(defn interface
  ([url] (interface url "JSONRPC"))
  ([url binding] {:url url :protocolBinding binding :protocolVersion protocol-version}))

(defn skill
  [{:keys [id name description tags] :as s}]
  (merge {:id id :name name :description description :tags (vec tags)}
         (select-keys s [:examples :inputModes :outputModes :securityRequirements])))

(defn card
  "Build a card map. `impl` decides the capability flags.
  opts: :name :description :version :interfaces [AgentInterface]
        :skills [AgentSkill] :default-input-modes :default-output-modes
        :extensions [AgentExtension] + any optional card key passed through
        (:provider :documentationUrl :iconUrl :securitySchemes :securityRequirements)."
  [impl {:keys [name description version interfaces skills
                default-input-modes default-output-modes extensions]
         :or {default-input-modes ["text/plain"] default-output-modes ["text/plain"]}
         :as opts}]
  (merge
   {:name                name
    :description         description
    :supportedInterfaces (vec interfaces)
    :version             version
    :capabilities        (capabilities impl extensions)
    :defaultInputModes   (vec default-input-modes)
    :defaultOutputModes  (vec default-output-modes)
    :skills              (mapv skill skills)}
   (select-keys opts [:provider :documentationUrl :iconUrl :securitySchemes
                      :securityRequirements :signatures])))

(defn valid? [card] (v/valid? :lf.a2a.v1/AgentCard card))
(defn explain [card] (v/explain :lf.a2a.v1/AgentCard card))

(defn honest?
  "True when every capability flag the card claims is backed by a port of impl."
  [impl card]
  (let [caps (:capabilities card)]
    (not (or (and (:streaming caps) (not (satisfies? ports/IA2AStreamer impl)))
             (:pushNotifications caps)
             (:extendedAgentCard caps)))))
