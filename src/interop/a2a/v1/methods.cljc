(ns interop.a2a.v1.methods
  "The A2A 1.0 method table, derived from the generated service data (proto
  rpcs + google.api.http bindings). JSON-RPC method name = gRPC rpc name
  (spec 5.3, 9.1).

  `route` is a pure dispatch calculation: it decides which port method serves a
  JSON-RPC method, and returns a spec error map when none does. The adapter does
  the effect."
  (:refer-clojure :exclude [methods])
  (:require [clojure.string :as str]
            [interop.a2a.v1.schema :as schema]
            [interop.a2a.v1.errors :as errors]
            [interop.a2a.v1.validate :as v]))

(defn- kebab [s]
  (-> s
      (str/replace #"([a-z0-9])([A-Z])" "$1-$2")
      str/lower-case))

(defn- rest-route [{:keys [verb path]}]
  [verb (str/replace path #"\{([a-z_]+)=\*\}" "{$1}")])

(def port-of
  "op kw -> [port-protocol-name method-name]. Names, not vars: the protocols live
  in interop.a2a.v1.ports, resolved by the adapter."
  {:send-message                         [:IA2AMessageSender :send-message]
   :send-streaming-message               [:IA2AStreamer :send-streaming]
   :get-task                             [:IA2ATaskReader :get-task]
   :list-tasks                           [:IA2ATaskReader :list-tasks]
   :cancel-task                          [:IA2ATaskCanceller :cancel-task]
   :subscribe-to-task                    [:IA2AStreamer :subscribe-task]
   :create-task-push-notification-config [:IA2APushConfigs :create-push-config]
   :get-task-push-notification-config    [:IA2APushConfigs :get-push-config]
   :list-task-push-notification-configs  [:IA2APushConfigs :list-push-configs]
   :delete-task-push-notification-config [:IA2APushConfigs :delete-push-config]
   :get-extended-agent-card              [:IA2AExtendedCard :extended-card]})

(def methods
  "op kw -> {:jsonrpc :req :resp :streaming? :rest [[verb path] ..] :port}"
  (into {}
        (for [{:keys [name request response streaming? http]} (:rpcs schema/service)
              :let [op (keyword (kebab name))]]
          [op {:op         op
               :jsonrpc    name
               :req        request
               :resp       response
               :streaming? (boolean streaming?)
               :rest       (mapv rest-route http)
               :port       (port-of op)}])))

(def by-jsonrpc (into {} (map (fn [[op m]] [(:jsonrpc m) op])) methods))

(defn lookup [jsonrpc-method] (some-> (by-jsonrpc jsonrpc-method) methods))

(defn route
  "Pure. `available-ports` is the set of port names the implementation satisfies
  (e.g. from interop.a2a.v1.card/implemented-ports). Returns
    {:op :port :fn :method}                  when the call can be served,
    an errors/error map                       otherwise:
      MethodNotFound   for a name outside the table,
      InvalidParams    when params fail the request schema,
      PushNotificationNotSupported / UnsupportedOperation for a missing optional port."
  [available-ports jsonrpc-method params]
  (if-let [{:keys [op req port] :as m} (lookup jsonrpc-method)]
    (let [[port-name fn-name] port]
      (cond
        (not (v/valid? req (or params {})))
        (errors/error :jsonrpc/invalid-params {:data [{errors/type-key errors/bad-request-type
                                                       :fieldViolations (v/explain req (or params {}))}]})

        (not (contains? available-ports port-name))
        (errors/error (if (= port-name :IA2APushConfigs)
                        :a2a/push-notification-not-supported
                        :a2a/unsupported-operation))

        :else {:op op :port port-name :fn fn-name :method m}))
    (errors/error :jsonrpc/method-not-found {:message (str "Method not found: " jsonrpc-method)})))
