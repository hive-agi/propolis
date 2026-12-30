(ns propolis.capability-test
  "Trifectas over propolis.capability. The input space is finite: every subset
  of the ports that drive a flag, as a value built by extend. Goldens cover the
  whole lattice; properties assert the single-source rule (a flag iff its port)
  and honesty over generated claims."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hive-test.trifecta :refer [deftrifecta]]
            [malli.core :as m]
            [propolis.a2a.v1.ports :as a2a]
            [propolis.acp.v1.ports :as acp]
            [propolis.acp.v1.schema :as schema]
            [propolis.capability :as cap]))

(defn- subsets [xs]
  (reduce (fn [acc x] (into acc (map #(conj % x)) acc)) [#{}] xs))

;; One record type per subset, extended to exactly those protocols; the
;; satisfies? check is all the subjects ask, so empty method maps are enough.
(defn- impl-of [protos]
  (let [t (eval `(defrecord ~(gensym "Impl") []))]
    (doseq [p protos] (extend t p {}))
    (clojure.lang.Reflector/invokeStaticMethod ^Class t "create" (object-array [{}]))))

(def a2a-ports {:streamer a2a/IA2AStreamer :push a2a/IA2APushConfigs :card a2a/IA2AExtendedCard
                :reader a2a/IA2ATaskReader})
(def acp-agent-ports {:catalog acp/IAcpSessionCatalog :restore acp/IAcpSessionRestore :prompter acp/IAcpPrompter})
(def acp-client-ports {:fs acp/IAcpFileSystem :terminals acp/IAcpTerminals :elicitor acp/IAcpElicitor
                       :permission acp/IAcpPermissionGate})

(defn- lattice [ports]
  (into (sorted-map)
        (for [ks (subsets (sort (keys ports)))]
          [(pr-str (vec (sort ks))) (impl-of (map ports ks))])))

(def a2a-impls (lattice a2a-ports))
(def acp-agent-impls (lattice acp-agent-ports))
(def acp-client-impls (lattice acp-client-ports))

;; ---------------------------------------------------------------------------
;; a2a-capabilities

(deftrifecta a2a-capabilities cap/a2a-capabilities
  {:golden-path "test/golden/capability/a2a-capabilities.edn" :cases a2a-impls
   :gen (gen/elements (vals a2a-impls)) :pred #(= #{:streaming :pushNotifications :extendedAgentCard} (set (keys %)))
   :mutations [["all-false" (constantly {:streaming false :pushNotifications false :extendedAgentCard false})]
               ["streaming-always" #(assoc (cap/a2a-capabilities %) :streaming true)]
               ["push-from-card" #(assoc (cap/a2a-capabilities %) :pushNotifications (satisfies? a2a/IA2AExtendedCard %))]]})

(defspec a2a-flag-iff-port 100
  (prop/for-all [i (gen/elements (vals a2a-impls))]
    (= (cap/a2a-capabilities i)
       {:streaming (satisfies? a2a/IA2AStreamer i)
        :pushNotifications (satisfies? a2a/IA2APushConfigs i)
        :extendedAgentCard (satisfies? a2a/IA2AExtendedCard i)})))

;; ---------------------------------------------------------------------------
;; a2a-honest?

(def a2a-claims
  (gen/map (gen/elements [:streaming :pushNotifications :extendedAgentCard :other]) gen/boolean {:max-elements 4}))

(deftrifecta a2a-honest cap/a2a-honest?
  {:golden-path "test/golden/capability/a2a-honest.edn" :apply? true
   :cases (into (sorted-map)
                (for [[label i] a2a-impls
                      [cl claim] {"none" {} "streaming" {:streaming true} "false flags" {:streaming false :pushNotifications false}
                                  "all" {:streaming true :pushNotifications true :extendedAgentCard true}
                                  "unknown flag" {:other true}}]
                  [(str label " / " cl) [i claim]]))
   :gen (gen/tuple (gen/elements (vals a2a-impls)) a2a-claims)
   :pred boolean?
   :mutations [["always-true" (constantly true)]
               ["false-is-a-claim" (fn [i c] (every? (fn [[k _]] (get (cap/a2a-capabilities i) k true)) c))]
               ["ignores-push" (fn [i c] (cap/a2a-honest? i (dissoc c :pushNotifications)))]]})

(defspec a2a-honest-oracle 300
  (prop/for-all [i (gen/elements (vals a2a-impls)) c a2a-claims]
    (= (cap/a2a-honest? i c)
       (every? (fn [[k v]] (or (not v) (not (contains? #{:streaming :pushNotifications :extendedAgentCard} k))
                               (get (cap/a2a-capabilities i) k)))
               c))))

(defspec a2a-own-capabilities-are-honest 100
  (prop/for-all [i (gen/elements (vals a2a-impls))]
    (cap/a2a-honest? i (cap/a2a-capabilities i))))

;; ---------------------------------------------------------------------------
;; acp-agent-capabilities

(deftrifecta acp-agent-capabilities cap/acp-agent-capabilities
  {:golden-path "test/golden/capability/acp-agent-capabilities.edn" :cases acp-agent-impls
   :gen (gen/elements (vals acp-agent-impls)) :pred #(boolean? (:loadSession %))
   :mutations [["load-always" #(assoc (cap/acp-agent-capabilities %) :loadSession true)]
               ["no-session-caps" #(assoc (cap/acp-agent-capabilities %) :sessionCapabilities {})]
               ["resume-from-catalog" #(let [c (cap/acp-agent-capabilities %)]
                                         (cond-> c (satisfies? acp/IAcpSessionCatalog %) (assoc-in [:sessionCapabilities :resume] {})))]]})

(defspec acp-agent-flag-iff-port 100
  (prop/for-all [i (gen/elements (vals acp-agent-impls))]
    (let [{:keys [loadSession sessionCapabilities]} (cap/acp-agent-capabilities i)]
      (and (= loadSession (satisfies? acp/IAcpSessionRestore i))
           (= (contains? sessionCapabilities :resume) (satisfies? acp/IAcpSessionRestore i))
           (= (every? #(contains? sessionCapabilities %) [:list :delete :close]) (satisfies? acp/IAcpSessionCatalog i))))))

(def acp-agent-optional-impls
  "Every subset of the ports behind options, title and auth status, with and
  without the catalog."
  (lattice {:options acp/IAcpSessionOptions :titler acp/IAcpSessionTitler
            :auth-status acp/IAcpAuthStatus :catalog acp/IAcpSessionCatalog}))

(deftest acp-agent-optional-flags-iff-port
  (doseq [[label i] acp-agent-optional-impls]
    (is (= (cond-> {:loadSession false
                    :sessionCapabilities (cond-> {}
                                           (satisfies? acp/IAcpSessionCatalog i) (assoc :list {} :delete {} :close {})
                                           (satisfies? acp/IAcpSessionOptions i) (assoc :options {})
                                           (satisfies? acp/IAcpSessionTitler i) (assoc :title {}))}
             (satisfies? acp/IAcpAuthStatus i) (assoc :auth {:status {}}))
           (cap/acp-agent-capabilities i))
        label)
    (is (m/validate schema/AgentCapabilities (cap/acp-agent-capabilities i)) label)))

;; ---------------------------------------------------------------------------
;; acp-client-capabilities and acp-client-honest?

(deftrifecta acp-client-capabilities cap/acp-client-capabilities
  {:golden-path "test/golden/capability/acp-client-capabilities.edn" :cases acp-client-impls
   :gen (gen/elements (vals acp-client-impls)) :pred map?
   :mutations [["empty" (constantly {})]
               ["fs-read-only" #(let [c (cap/acp-client-capabilities %)] (cond-> c (:fs c) (assoc :fs {:readTextFile true})))]
               ["terminal-false-kept" #(merge {:terminal false} (cap/acp-client-capabilities %))]
               ["elicitation-url" #(let [c (cap/acp-client-capabilities %)] (cond-> c (:elicitation c) (assoc :elicitation {:url {}})))]]})

(defspec acp-client-flag-iff-port 100
  (prop/for-all [i (gen/elements (vals acp-client-impls))]
    (= (cap/acp-client-capabilities i)
       (cond-> {}
         (satisfies? acp/IAcpFileSystem i) (assoc :fs {:readTextFile true :writeTextFile true})
         (satisfies? acp/IAcpTerminals i) (assoc :terminal true)
         (satisfies? acp/IAcpElicitor i) (assoc :elicitation {:form {}})))))

(def client-claims
  (gen/hash-map :fs (gen/hash-map :readTextFile gen/boolean :writeTextFile gen/boolean)
                :terminal gen/boolean
                :elicitation (gen/elements [nil {} {:form {}} {:url {}} {:form nil :url nil} {:form {} :url {}}])
                :session (gen/return {:promptSuggestions {}})))

(deftrifecta acp-client-honest cap/acp-client-honest?
  {:golden-path "test/golden/capability/acp-client-honest.edn" :apply? true
   :cases (into (sorted-map)
                (for [[label i] acp-client-impls
                      [cl claim] {"none" {} "fs read" {:fs {:readTextFile true}} "fs false" {:fs {:readTextFile false :writeTextFile false}}
                                  "terminal" {:terminal true} "terminal false" {:terminal false}
                                  "elicit form" {:elicitation {:form {}}} "elicit url" {:elicitation {:url {}}}
                                  "elicit empty" {:elicitation {}} "session only" {:session {:cursors {}}}}]
                  [(str label " / " cl) [i claim]]))
   :gen (gen/tuple (gen/elements (vals acp-client-impls)) client-claims)
   :pred boolean?
   :mutations [["always-true" (constantly true)]
               ["ignores-write" (fn [i c] (cap/acp-client-honest? i (update c :fs dissoc :writeTextFile)))]
               ["ignores-url" (fn [i c] (cap/acp-client-honest? i (update c :elicitation dissoc :url)))]
               ["empty-elicitation-claims" (fn [i c] (and (cap/acp-client-honest? i c)
                                                          (or (not (contains? c :elicitation)) (nil? (:elicitation c))
                                                              (satisfies? acp/IAcpElicitor i))))]]})

(defspec acp-client-honest-oracle 300
  (prop/for-all [i (gen/elements (vals acp-client-impls)) c client-claims]
    (= (cap/acp-client-honest? i c)
       (and (or (not (or (true? (get-in c [:fs :readTextFile])) (true? (get-in c [:fs :writeTextFile]))))
                (satisfies? acp/IAcpFileSystem i))
            (or (not (true? (:terminal c))) (satisfies? acp/IAcpTerminals i))
            (or (not (or (some? (get-in c [:elicitation :form])) (some? (get-in c [:elicitation :url]))))
                (satisfies? acp/IAcpElicitor i))))))

(defspec acp-client-own-capabilities-are-honest 100
  (prop/for-all [i (gen/elements (vals acp-client-impls))]
    (cap/acp-client-honest? i (cap/acp-client-capabilities i))))

(deftest clientcap-pins
  (testing "ACP-CLIENTCAP-001..003: an editor without the port never advertises it"
    (let [bare (acp-client-impls "[]")]
      (is (= {} (cap/acp-client-capabilities bare)))
      (is (not (cap/acp-client-honest? bare {:fs {:writeTextFile true}})))
      (is (not (cap/acp-client-honest? bare {:terminal true})))
      (is (not (cap/acp-client-honest? bare {:elicitation {:form {}}})))
      (is (cap/acp-client-honest? bare {:fs {:readTextFile false} :terminal false :elicitation {}})))))
