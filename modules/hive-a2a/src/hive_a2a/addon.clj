(ns hive-a2a.addon
  "hive.a2a as an IAddon: on initialize! it serves hive agents over A2A v1
   JSON-RPC (hive-a2a.server); shutdown! closes the listener.

   Facet wiring. The addon takes its collaborators as PORT VALUES in the
   initialize! config, never by resolving a host namespace:
     :runtime/run-control    a value satisfying the hive-spi run-control
                             ports (IRunSubmit, IRunObserve, IRunAwait,
                             IRunCancel) and ITranscriptQuery; hive-agent's
                             run-control is the real one
     :runtime/conversations  an IConversationStore (optional; else the
                             installed hive-spi messaging port is used)
     :runtime/skills         preset / RoleCard maps for the card (optional)
   With no run-control, or :a2a/mode :stub in :addon/config, the addon runs in
   STUB mode: the a2a-tck scripted prefixes in front of a self-driving
   StubRunControl. That is the mode the TCK gate runs.

   The `a2a` tool answers status (url, mode, health)."
  (:require [hive-a2a.executor :as exec]
            [hive-a2a.server :as server]
            [hive-a2a.store :as store]
            [hive-a2a.tck :as tck]
            [hive-addon.protocol :as proto]
            [hive-dsl.result :as r]
            [hive-spi.agent.run-control :as rc]
            [hive-spi.swarm.ports.messaging :as msg]))

;; SPDX-License-Identifier: LicenseRef-MITNC-1.1

(def addon-id "hive.a2a")

(defn- run-control? [x]
  (and (satisfies? rc/IRunSubmit x) (satisfies? rc/IRunObserve x)))

(defn components
  "Pick the executor and store from CONFIG. Pure apart from building values."
  [config]
  (let [addon-cfg (:addon/config config {})
        ctl (:runtime/run-control config)
        stub? (or (= :stub (:a2a/mode addon-cfg)) (not (run-control? ctl)))
        convs (or (:runtime/conversations config)
                  (when (msg/messaging-set?) (msg/get-messaging)))]
    (if stub?
      {:mode :stub
       :executor (tck/tck-executor (exec/run-executor (tck/auto-stub) nil {}))
       :store (store/atom-store)}
      {:mode :run-control
       :executor (exec/run-executor ctl convs (select-keys addon-cfg [:poll-ms :timeout-ms :adapter :max-turns]))
       :store (store/atom-store)})))

(defn- start [config]
  (let [{:keys [mode executor store]} (components config)
        res (server/start! (merge (:addon/config config {})
                                  {:executor executor :store store
                                   :skills (:runtime/skills config)}))]
    (r/map-ok res #(assoc % :mode mode))))

(defn- status [state]
  (if-let [{:keys [url mode port]} (:running @state)]
    {:running? true :url url :port port :mode mode
     :card (str url server/card-path)}
    {:running? false :last-error (:last-error @state)}))

(defn tool [state]
  {:name "a2a"
   :description "hive-a2a: hive agents served over A2A v1 JSON-RPC (a2a-java SDK). status: url, mode, card url."
   :inputSchema {:type "object"
                 :properties {"command" {:type "string" :enum ["status"]}}
                 :required ["command"]}
   :handler (fn [_params] {:content [{:type "text" :text (pr-str (status state))}]})})

(defrecord A2AAddon [state]
  proto/IAddon
  (addon-id [_] addon-id)
  (addon-type [_] :native)
  (capabilities [_] #{:tools :health-reporting})
  (initialize! [_ config]
    (if (:running @state)
      {:success? true :already-initialized? true :errors [] :metadata (status state)}
      (let [res (start config)]
        (if (r/ok? res)
          (do (swap! state assoc :running (:ok res) :last-error nil)
              {:success? true :errors [] :metadata (status state)})
          (do (swap! state assoc :last-error (dissoc res :error) :last-error-kind (:error res))
              {:success? false :errors [(str "hive-a2a: " (:error res))] :metadata {}})))))
  (shutdown! [_]
    (when-let [running (:running @state)]
      (server/stop! running)
      (swap! state dissoc :running))
    nil)
  (tools [_] [(tool state)])
  (schema-extensions [_] {})
  (health [_]
    {:status (if (:running @state) :ok :down)
     :details (status state)})
  (excluded-tools [_] #{})
  (hooks [_] {}))

(defn addon-ctor
  ([] (addon-ctor {}))
  ([_config] (->A2AAddon (atom {}))))

(defn running
  "The running server value of ADDON (for tests and the REPL), or nil."
  [addon]
  (:running @(:state addon)))
