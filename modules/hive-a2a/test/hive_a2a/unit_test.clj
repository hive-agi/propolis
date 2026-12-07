(ns hive-a2a.unit-test
  "Pure units: the card, the run-event mapping, the config gates, the store's
   list paging. No server, no SDK."
  (:require [clojure.test :refer [deftest is testing]]
            [hive-a2a.card :as card]
            [hive-a2a.config :as cfg]
            [hive-a2a.events :as ev]
            [hive-a2a.executor :as exec]
            [hive-a2a.store :as store]
            [hive-dsl.result :as r]
            [propolis.core.errors :as errors]))

;; ---------------------------------------------------------------------------
;; Card

(deftest card-defaults
  (let [c (card/agent-card (:ok (cfg/validate {})) "http://127.0.0.1:1" nil)]
    (is (= [{:url "http://127.0.0.1:1" :protocolBinding "JSONRPC" :protocolVersion "1.0"}]
           (:supportedInterfaces c)))
    (is (= [card/default-skill] (:skills c)))
    (testing "the bearer scheme is always declared, required only with a token"
      (is (= "Bearer" (get-in c [:securitySchemes "bearer" :httpAuthSecurityScheme :scheme])))
      (is (nil? (:securityRequirements c))))))

(deftest card-with-token-and-roles
  (let [c (card/agent-card {:a2a/bearer-token "s3cret"} "http://x"
                           [{:id "reviewer" :name "Reviewer" :tags ["review"]}
                            {:name "Clojure Coder"}])]
    (is (= [{:schemes {"bearer" {:list []}}}] (:securityRequirements c)))
    (is (= ["reviewer" "clojure-coder"] (mapv :id (:skills c))))
    (is (= ["hive" "review"] (:tags (first (:skills c)))))
    (is (= "hive role clojure-coder" (:description (second (:skills c)))))))

;; ---------------------------------------------------------------------------
;; Event mapping (run-control -> A2A, through propolis.core.lifecycle)

(deftest run-states-map-through-the-lifecycle-table
  (is (= {:queued "TASK_STATE_SUBMITTED" :running "TASK_STATE_WORKING"
          :succeeded "TASK_STATE_COMPLETED" :failed "TASK_STATE_FAILED"
          :cancelled "TASK_STATE_CANCELED"}
         (into {} (map (juxt identity ev/task-state)) [:queued :running :succeeded :failed :cancelled]))))

(deftest step-events
  (let [entries [{:transcript/turn 1 :transcript/role :assistant :transcript/content "hello"}
                 {:transcript/turn 2 :transcript/role :tool :transcript/content "ignored"}]]
    (testing "artifacts for assistant turns, then a status change"
      (is (= [{:artifactUpdate {:artifact {:artifactId "turn-1" :name "turn 1" :parts [{:text "hello"}]}}}
              {:statusUpdate {:status {:state "TASK_STATE_WORKING"}}}]
             (ev/step-events :queued {:run/state :running} entries))))
    (testing "no repeated status, and no terminal status from a step"
      (is (= [] (ev/step-events :running {:run/state :running} [])))
      (is (= [] (ev/step-events :running {:run/state :succeeded} []))))))

(deftest outcome-events
  (is (= {:statusUpdate {:status {:state "TASK_STATE_COMPLETED"}}}
         (ev/outcome-event "m" {:run/state :succeeded})))
  (is (= {:statusUpdate {:status {:state "TASK_STATE_FAILED"
                                  :message {:messageId "m" :role "ROLE_AGENT"
                                            :parts [{:text "run failed: boom"}]}}}}
         (ev/outcome-event "m" {:run/state :failed :run/error {:error/type :boom}}))))

(deftest run-spec-from-a2a-ctx
  (let [spec (exec/run-spec {:taskId "t1" :contextId "c1"
                             :message {:messageId "m1" :parts [{:text "a"} {:data {}} {:text "b"}]}}
                            {:conversation [{:m "earlier"}] :max-turns 3})]
    (is (= "a2a:c1:m1" (:run/agent-id spec)))
    (is (= "a\nb" (:run/task spec)))
    (is (= "t1" (:run/task-id spec)) "the A2A task id is the run's correlation id")
    (is (= [{:m "earlier"}] (get-in spec [:run/opts :a2a/conversation])))
    (is (= {:max-turns 3} (:run/limits spec)))))

;; ---------------------------------------------------------------------------
;; Config gates

(deftest config-validation
  (is (r/ok? (cfg/validate {})))
  (is (= :a2a/insecure-bind (:error (cfg/validate {:a2a/host "100.64.0.7"}))))
  (is (r/ok? (cfg/validate {:a2a/host "100.64.0.7" :a2a/bearer-token "t"})))
  (is (= :a2a/invalid-config (:error (cfg/validate {:a2a/port 70000}))))
  (is (= :a2a/invalid-config (:error (cfg/validate {:a2a/allow []})))))

(deftest allow-list-and-bearer
  (is (cfg/allowed-client? ["127.0.0.1"] "127.0.0.1"))
  (is (not (cfg/allowed-client? ["127.0.0.1"] "100.64.0.9")))
  (is (cfg/allowed-client? ["*"] "100.64.0.9"))
  (is (cfg/bearer-ok? nil nil) "no token configured: open")
  (is (cfg/bearer-ok? "abc" "Bearer abc"))
  (is (not (cfg/bearer-ok? "abc" "Bearer abd")))
  (is (not (cfg/bearer-ok? "abc" nil))))

;; ---------------------------------------------------------------------------
;; Store paging

(defn- task [id ts] {:id id :contextId "c" :status {:state "TASK_STATE_COMPLETED" :timestamp ts}
                     :history [{:messageId "h1"} {:messageId "h2"}] :artifacts [{:artifactId "a"}]})

(deftest list-page
  (let [ts [(task "a" "2026-01-01T00:00:01Z") (task "b" "2026-01-01T00:00:03Z") (task "c" "2026-01-01T00:00:02Z")]
        p1 (store/list-page ts {:pageSize 2})
        p2 (store/list-page ts {:pageSize 2 :pageToken (:nextPageToken p1)})]
    (is (= ["b" "c"] (mapv :id (:tasks p1))) "newest first")
    (is (= 3 (:totalSize p1)))
    (is (= ["a"] (mapv :id (:tasks p2))))
    (is (= "" (:nextPageToken p2)) "the last page has an empty token")
    (is (every? #(and (nil? (:history %)) (nil? (:artifacts %))) (:tasks p1))
        "history and artifacts are opt-in")
    (is (= [{:messageId "h2"}] (:history (first (:tasks (store/list-page ts {:historyLength 1}))))))
    (is (errors/error? (store/list-page ts {:pageToken "garbage"})))))
