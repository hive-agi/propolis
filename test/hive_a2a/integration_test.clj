(ns hive-a2a.integration-test
  "The addon over real HTTP on a random 127.0.0.1 port: card, SendMessage
   into a run-control stub injected as a port value (no with-redefs),
   GetTask back, CancelTask through IRunCancel, and the bearer / allow-list
   gates."
  (:require [clojure.data.json :as json]
            [clojure.test :refer [deftest is testing]]
            [hive-a2a.addon :as addon]
            [hive-a2a.tck :as tck]
            [hive-addon.protocol :as proto]
            [hive-spi.agent.run-control :as rc]
            [hive-spi.agent.stub :as stub])
  (:import (java.net URI)
           (java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers)))

(def ^HttpClient client (HttpClient/newHttpClient))

(defn- http
  ([url] (http url nil {}))
  ([url body headers]
   (let [b (cond-> (HttpRequest/newBuilder (URI/create url))
             body (.POST (HttpRequest$BodyPublishers/ofString (json/write-str body)))
             body (.header "content-type" "application/json")
             true (.header "A2A-Version" "1.0"))
         b (reduce (fn [b [k v]] (.header b k v)) b headers)
         resp (.send client (.build b) (HttpResponse$BodyHandlers/ofString))]
     {:status (.statusCode resp)
      :body (let [s (.body resp)] (try (json/read-str s :key-fn keyword) (catch Exception _ s)))})))

(defn- rpc [url method params & [headers]]
  (http (str url "/") {:jsonrpc "2.0" :id 1 :method method :params params} (or headers {})))

(defn- with-addon [config f]
  (let [a (addon/addon-ctor)
        res (proto/initialize! a config)]
    (try
      (is (:success? res) (pr-str res))
      (f a (:url (addon/running a)))
      (finally (proto/shutdown! a)))))

(defn- two-turns
  "A run-control port value that answers every run with two assistant turns
   and :succeeded. The hive-spi stub, reached only through the ports."
  []
  (tck/auto-stub (fn [inner h _spec] (stub/advance! inner h))))

(deftest card-send-get
  (let [ctl (two-turns)]
    (with-addon {:addon/config {:a2a/port 0} :runtime/run-control ctl
                 :runtime/skills [{:id "coder" :name "Coder"}]}
      (fn [_ url]
        (testing "the card"
          (let [{:keys [status body]} (http (str url "/.well-known/agent-card.json"))]
            (is (= 200 status))
            (is (= "hive" (:name body)))
            (is (= ["coder"] (mapv :id (:skills body))))
            (is (= url (get-in body [:supportedInterfaces 0 :url])))))
        (testing "SendMessage becomes a hive run; turns come back as artifacts"
          (let [{:keys [body]} (rpc url "SendMessage"
                                    {:message {:messageId "m-1" :role "ROLE_USER" :parts [{:text "do it"}]}})
                t (get-in body [:result :task])]
            (is (= "TASK_STATE_COMPLETED" (get-in t [:status :state])) (pr-str body))
            (is (= ["turn-1" "turn-2"] (mapv :artifactId (:artifacts t))))
            (testing "GetTask reads the same task back"
              (let [g (get-in (rpc url "GetTask" {:id (:id t)}) [:body :result])]
                (is (= (:id t) (:id g)))
                (is (= "TASK_STATE_COMPLETED" (get-in g [:status :state])))))
            (testing "an unknown task is -32001"
              (is (= -32001 (get-in (rpc url "GetTask" {:id "nope"}) [:body :error :code]))))))))))

(deftest cancel-goes-through-run-cancel
  (let [inner (stub/create)]                     ; never finishes by itself
    (with-addon {:addon/config {:a2a/port 0} :runtime/run-control inner}
      (fn [_ url]
        (let [t (get-in (rpc url "SendMessage"
                             {:message {:messageId "m-c" :role "ROLE_USER" :parts [{:text "long"}]}
                              :configuration {:returnImmediately true}})
                        [:body :result :task])
              _ (Thread/sleep 300)
              c (rpc url "CancelTask" {:id (:id t)})]
          (is (= "TASK_STATE_CANCELED" (get-in c [:body :result :status :state])) (pr-str c))
          (testing "the hive run behind the task is cancelled too"
            (let [run (first (vals (:runs @(:state inner))))]
              (is (= :cancelled (:state run)))
              (is (= (:id t) (get-in run [:handle :run/task-id]))))))))))

(deftest gates
  (with-addon {:addon/config {:a2a/port 0 :a2a/bearer-token "tok" :a2a/mode :stub}}
    (fn [_ url]
      (let [params {:message {:messageId "tck-complete-task-g" :role "ROLE_USER" :parts [{:text "x"}]}}]
        (is (= 401 (:status (rpc url "SendMessage" params))))
        (is (= 401 (:status (rpc url "SendMessage" params {"Authorization" "Bearer nope"}))))
        (is (= "TASK_STATE_COMPLETED"
               (get-in (rpc url "SendMessage" params {"Authorization" "Bearer tok"})
                       [:body :result :task :status :state])))
        (is (= 200 (:status (http (str url "/.well-known/agent-card.json")))) "the card stays public")
        (is (some? (get-in (http (str url "/.well-known/agent-card.json")) [:body :securityRequirements]))))))
  (with-addon {:addon/config {:a2a/port 0 :a2a/allow ["10.9.9.9"]}}
    (fn [_ url]
      (is (= 403 (:status (http (str url "/.well-known/agent-card.json")))))))
  (testing "an open tailnet bind is refused"
    (let [res (proto/initialize! (addon/addon-ctor) {:addon/config {:a2a/host "100.64.0.1"}})]
      (is (false? (:success? res))))))

(deftest run-control-port-shape
  (is (satisfies? rc/IRunCancel (two-turns))))
