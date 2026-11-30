(ns propolis.examples-test
  "Every core example runs and says what its docstring promises. (examples/ is
  on the :test classpath.)"
  (:require [clojure.test :refer [deftest is testing]]
            [propolis.examples.a2a-data :as a2a-data]
            [propolis.examples.run-outcome :as run-outcome]))

(deftest a2a-data-example
  (let [rows (a2a-data/run)]
    (is (= 3 (count rows)))
    (is (every? :a2a-round-trip? rows) "every block survives the A2A round trip")
    (is (= [{:text "hello"} {:url "file:///tmp/notes.md" :mediaType "text/markdown"} {:data {"answer" 42}}]
           (mapv :a2a-part rows)))
    (testing "ACP has no data block: the gap is a value"
      (is (= {:propolis/unsupported :data} (:acp-block (peek rows)))))
    (is (= "hello" (:text (first rows))))))

(deftest run-outcome-example
  (let [{:keys [by-run-state by-stop-reason]} (run-outcome/run)
        by (into {} (map (juxt :run-state identity)) by-run-state)]
    (is (= "TASK_STATE_COMPLETED" (get-in by [:succeeded :task-state])))
    (is (= "end_turn" (get-in by [:succeeded :stop-reason])))
    (is (= "cancelled" (get-in by [:cancelled :stop-reason])))
    (is (= #{:succeeded :failed :cancelled} (set (keep #(when (:terminal? %) (:run-state %)) by-run-state))))
    (is (= {"cancelled" :cancelled "end_turn" :succeeded "max_tokens" :failed "max_turn_requests" :failed "refusal" :failed}
           by-stop-reason))))
