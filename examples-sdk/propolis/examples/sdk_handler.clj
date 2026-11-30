(ns propolis.examples.sdk-handler
  "Example (d): an in-process a2a-java DefaultRequestHandler, wired without CDI,
  whose agent and task store are plain propolis port values. One message in,
  one completed task with an artifact out. Needs the :sdk alias.

    clojure -M:sdk:examples-sdk -m propolis.examples.sdk-handler"
  (:require [propolis.a2a.sdk.adapter :as ad]
            [propolis.a2a.sdk.codec :as c]
            [propolis.a2a.v1.ports :as ports]
            [propolis.core.errors :as errors])
  (:import (java.util HashMap)
           (java.util.concurrent ExecutorService Executors)
           (org.a2aproject.sdk.server ServerCallContext)
           (org.a2aproject.sdk.server.auth UnauthenticatedUser)
           (org.a2aproject.sdk.server.events InMemoryQueueManager MainEventBus MainEventBusProcessor)
           (org.a2aproject.sdk.server.requesthandlers DefaultRequestHandler)
           (org.a2aproject.sdk.server.tasks InMemoryPushNotificationConfigStore PushNotificationSender)
           (org.a2aproject.sdk.spec MessageSendParams)))

(defrecord AtomTasks [a]
  ports/IA2ATaskReader
  (get-task [_ {:keys [id]}] (or (get @a id) (errors/error :a2a/task-not-found)))
  (list-tasks [_ _] {:tasks (vec (vals @a)) :nextPageToken ""})
  ports/IA2ATaskWriter
  (save-task [_ t] (swap! a assoc (:id t) t) nil)
  (delete-task [_ {:keys [id]}] (swap! a dissoc id) nil))

(def echo
  "The agent: an IA2AExecutor that streams working -> artifact -> completed."
  (reify ports/IA2AExecutor
    (execute [_ ctx emit!]
      (let [text (get-in ctx [:message :parts 0 :text])]
        (emit! {:statusUpdate {:status {:state "TASK_STATE_WORKING"}}})
        (emit! {:artifactUpdate {:artifact {:artifactId "a1" :parts [{:text (str "echo " text)}]}}})
        (emit! {:statusUpdate {:status {:state "TASK_STATE_COMPLETED"}}})
        nil))))

(defn build
  "A DefaultRequestHandler over the given propolis executor and task-store ports.
  Returns {:handler h :pool executor-service}; shut the pool down when done."
  [executor tasks]
  (let [store (ad/task-store tasks)
        bus (MainEventBus.)
        queues (InMemoryQueueManager. store bus)
        proc (MainEventBusProcessor. bus store PushNotificationSender/NOOP queues)
        pool (Executors/newCachedThreadPool)]
    (.start proc)
    {:pool pool
     :handler (-> (DefaultRequestHandler/builder)
                  (.agentExecutor (ad/agent-executor executor)) (.taskStore store)
                  (.queueManager queues) (.pushConfigStore (InMemoryPushNotificationConfigStore.))
                  (.mainEventBusProcessor proc) (.executor pool) (.eventConsumerExecutor pool)
                  (.authorizationRequired false) (.build))}))

(defn run
  "Send one message through the handler; answer the resulting stream event as data."
  ([] (run "hello"))
  ([text]
   (let [{:keys [handler pool]} (build echo (->AtomTasks (atom {})))]
     (try
       (c/stream-event->map
        (.onMessageSend ^DefaultRequestHandler handler
                        (MessageSendParams. (c/->message {:messageId "m-1" :role "ROLE_USER" :parts [{:text text}]}) nil nil)
                        (ServerCallContext. UnauthenticatedUser/INSTANCE (HashMap.) #{} "1.0")))
       (finally (.shutdownNow ^ExecutorService pool))))))

(defn -main [& _]
  (prn (run))
  (shutdown-agents)
  (System/exit 0))
