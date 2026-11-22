(ns propolis.a2a.sdk.adapter-test
  "The adapters driven by the REAL a2a-java DefaultRequestHandler (CDI-free
  wiring as in the sp1 spike): port impls in, SDK behaviour out."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [propolis.a2a.sdk.adapter :as ad]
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
           (org.a2aproject.sdk.spec A2AError ListTasksParams MessageSendParams TaskQueryParams)))

(defrecord AtomTasks [a]
  ports/IA2ATaskReader
  (get-task [_ {:keys [id]}] (or (get @a id) (errors/error :a2a/task-not-found)))
  (list-tasks [_ _] {:tasks (vec (vals @a)) :nextPageToken ""})
  ports/IA2ATaskWriter
  (save-task [_ t] (swap! a assoc (:id t) t) nil)
  (delete-task [_ {:keys [id]}] (swap! a dissoc id) nil))

(def echo
  (reify ports/IA2AExecutor
    (execute [_ ctx emit!]
      (let [text (get-in ctx [:message :parts 0 :text])]
        (case text
          "direct" (emit! {:message {:messageId "r1" :role "ROLE_AGENT" :parts [{:text "hello"}]}})
          "refuse" (errors/error :a2a/content-type-not-supported)
          (do (emit! {:statusUpdate {:status {:state "TASK_STATE_WORKING"}}})
              (emit! {:artifactUpdate {:artifact {:artifactId "a1" :parts [{:text (str "echo " text)}]}}})
              (emit! {:statusUpdate {:status {:state "TASK_STATE_COMPLETED"}}})))
        nil))))

(def ^:dynamic *sys* nil)

(defn- build [executor store]
  (let [bus (MainEventBus.)
        queues (InMemoryQueueManager. store bus)
        proc (MainEventBusProcessor. bus store PushNotificationSender/NOOP queues)
        pool (Executors/newCachedThreadPool)]
    (.start proc)
    {:pool pool
     :h (-> (DefaultRequestHandler/builder) (.agentExecutor executor) (.taskStore store)
            (.queueManager queues) (.pushConfigStore (InMemoryPushNotificationConfigStore.))
            (.mainEventBusProcessor proc) (.executor pool) (.eventConsumerExecutor pool)
            (.authorizationRequired false) (.build))}))

(use-fixtures :each
  (fn [t]
    (let [tasks (->AtomTasks (atom {}))
          sys (assoc (build (ad/agent-executor echo) (ad/task-store tasks)) :tasks tasks)]
      (try (binding [*sys* sys] (t))
           (finally (.shutdownNow ^ExecutorService (:pool sys)))))))

(defn- ctx [] (ServerCallContext. UnauthenticatedUser/INSTANCE (HashMap.) #{} "1.0"))

(defn- send! [text]
  (c/stream-event->map
   (.onMessageSend ^DefaultRequestHandler (:h *sys*)
                   (MessageSendParams. (c/->message {:messageId (str "m-" text) :role "ROLE_USER" :parts [{:text text}]}) nil nil)
                   (ctx))))

(deftest executor-task-flow
  (let [{:keys [task]} (send! "hi")]
    (is (= "TASK_STATE_COMPLETED" (get-in task [:status :state])))
    (is (= [{:text "echo hi"}] (get-in task [:artifacts 0 :parts])))
    (testing "the SDK persisted through IA2ATaskWriter, and reads back through IA2ATaskReader"
      (is (contains? @(:a (:tasks *sys*)) (:id task)))
      (is (= task (c/task->map (.onGetTask ^DefaultRequestHandler (:h *sys*) (TaskQueryParams. (:id task)) (ctx)))))
      (is (= 1 (count (.tasks (.onListTasks ^DefaultRequestHandler (:h *sys*) (ListTasksParams.) (ctx)))))))))

(deftest executor-direct-message
  (is (= {:message {:messageId "r1" :role "ROLE_AGENT" :parts [{:text "hello"}]}}
         (update (send! "direct") :message dissoc :contextId :taskId))))

(deftest error-values-become-sdk-errors
  (is (= -32005 (.getCode (ad/->a2a-error (errors/error :a2a/content-type-not-supported)))))
  (is (= -32001 (.getCode (ad/->a2a-error (errors/error :a2a/task-not-found)))))
  (testing "unknown task id: reader TaskNotFound -> TaskStore.get nil -> SDK TaskNotFoundError"
    (is (= -32001 (try (.onGetTask ^DefaultRequestHandler (:h *sys*) (TaskQueryParams. "nope") (ctx)) nil
                       (catch A2AError e (.getCode e)))))))
