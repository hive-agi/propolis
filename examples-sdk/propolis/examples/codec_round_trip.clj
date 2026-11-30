(ns propolis.examples.codec-round-trip
  "Example (b): data map -> a2a-java record -> ProtoJSON wire -> map. Needs the
  :sdk alias (a2a-java 1.5.1.Final).

    clojure -M:sdk:examples-sdk -m propolis.examples.codec-round-trip"
  (:require [propolis.a2a.sdk.codec :as c]))

(def message
  {:messageId "m-1" :contextId "ctx-1" :role "ROLE_USER"
   :parts [{:text "hello"} {:data {"answer" 42}}]})

(def task
  {:id "t-1" :contextId "ctx-1"
   ;; the SDK stamps a timestamp when absent, so a round trip carries one
   :status {:state "TASK_STATE_COMPLETED" :timestamp "2026-11-22T00:00:00Z"}
   :artifacts [{:artifactId "a-1" :parts [{:text "echo hello"}]}]})

(defn run
  "Each map, its SDK record class, and whether record->map gives the map back."
  []
  (vec (for [[label to-record to-map m] [["message" c/->message c/message->map message]
                                         ["task" c/->task c/task->map task]]
             :let [rec (to-record m)]]
         {:label       label
          :record      (.getName (class rec))
          :round-trip? (= m (to-map rec))
          :back        (to-map rec)})))

(defn -main [& _]
  (doseq [row (run)] (prn row)))
