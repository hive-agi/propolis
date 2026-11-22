(ns propolis.examples.run-outcome
  "Example (c): one run outcome, read by both protocols. An A2A server answers
  a TaskState and an ACP agent answers a PromptResponse stopReason, from the
  same run state; an ACP client reads a stopReason back as a run state.

    clojure -M:examples -m propolis.examples.run-outcome"
  (:require [propolis.core.lifecycle :as lifecycle]))

(defn run
  "Every run state with its A2A TaskState, ACP stopReason and terminal?, plus
  every ACP stopReason read back as a run state."
  []
  {:by-run-state
   (vec (for [rs lifecycle/run-states]
          {:run-state   rs
           :task-state  (lifecycle/run-state->task-state rs)
           :stop-reason (lifecycle/run-state->stop-reason rs)
           :work-state  (lifecycle/run-state->work-state rs)
           :terminal?   (lifecycle/terminal? (lifecycle/run-state->work-state rs))}))
   :by-stop-reason
   (into (sorted-map)
         (for [sr lifecycle/acp-stop-reasons]
           [sr (lifecycle/stop-reason->run-state sr)]))})

#?(:clj
   (defn -main [& _]
     (let [{:keys [by-run-state by-stop-reason]} (run)]
       (doseq [row by-run-state] (prn row))
       (prn by-stop-reason))))
