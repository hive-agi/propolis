(ns hive-a2a.card
  "The AgentCard hive-a2a serves, as a pure map in the propolis wire shape
   (propolis.a2a.sdk.codec/->agent-card turns it into the SDK record).

   Skills come from hive presets or RoleCards: each source is a plain map
   {:id :name :description :tags}, so the card needs neither hive-mcp nor the
   preset store, only what the addon host hands it.

   Security: the card always names the bearer scheme it understands
   (httpAuthSecurityScheme, scheme Bearer). It REQUIRES it only when a token
   is configured, so a loopback stub (the TCK) is honest about being open."
  (:require [clojure.string :as str]))

;; SPDX-License-Identifier: LicenseRef-MITNC-1.1

(def bearer-scheme-name "bearer")

(def default-skill
  {:id "hive-ling"
   :name "hive ling"
   :description "Runs the message as a task for a hive ling and streams its turns back as artifacts."
   :tags ["hive" "agent"]})

(defn- slug [s]
  (-> (str s) str/lower-case (str/replace #"[^a-z0-9]+" "-") (str/replace #"(^-|-$)" "")))

(defn source->skill
  "A preset or RoleCard map -> AgentSkill map. Missing name falls back to the
   id; tags always include \"hive\"."
  [{:keys [id name description tags examples]}]
  (let [id (or (some-> id str not-empty) (slug name))]
    (cond-> {:id id
             :name (or name id)
             :description (or description (str "hive role " id))
             :tags (vec (distinct (cons "hive" (map str tags))))}
      (seq examples) (assoc :examples (vec examples)))))

(defn agent-card
  "CONFIG (validated hive-a2a config), BASE-URL, SOURCES (preset / role maps)
   -> AgentCard map."
  [config base-url sources]
  (let [token? (not (str/blank? (:a2a/bearer-token config)))
        skills (if (seq sources) (mapv source->skill sources) [default-skill])]
    (merge
     (cond-> {:name "hive"
              :description "hive agents (lings) over A2A v1, served by the official a2a-java SDK."
              :version "0.1.0"
              :provider {:organization "hive-agi" :url "https://github.com/hive-agi"}
              :supportedInterfaces [{:url base-url :protocolBinding "JSONRPC" :protocolVersion "1.0"}]
              :capabilities {:streaming true :pushNotifications true}
              :defaultInputModes ["text"]
              :defaultOutputModes ["text"]
              :skills skills
              :securitySchemes {bearer-scheme-name
                                {:httpAuthSecurityScheme
                                 {:scheme "Bearer"
                                  :description "Authorization: Bearer <token> from the hive-a2a config"}}}}
       token? (assoc :securityRequirements [{:schemes {bearer-scheme-name {:list []}}}]))
     (:a2a/card config))))
