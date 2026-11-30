(ns propolis.examples-sdk-test
  "The SDK examples run against the real a2a-java SDK. (examples-sdk/ is on
  the :sdk-test classpath.)"
  (:require [clojure.test :refer [deftest is]]
            [propolis.examples.codec-round-trip :as rt]
            [propolis.examples.sdk-handler :as handler]))

(deftest codec-round-trip-example
  (let [rows (rt/run)]
    (is (= ["org.a2aproject.sdk.spec.Message" "org.a2aproject.sdk.spec.Task"] (mapv :record rows)))
    (is (every? :round-trip? rows))))

(deftest sdk-handler-example
  (let [{:keys [task]} (handler/run "hi")]
    (is (= "TASK_STATE_COMPLETED" (get-in task [:status :state])))
    (is (= [{:text "echo hi"}] (get-in task [:artifacts 0 :parts])))))
