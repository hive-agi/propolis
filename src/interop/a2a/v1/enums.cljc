(ns interop.a2a.v1.enums
  "A2A 1.0 closed enums as data, read from the generated schema (the proto is the
  single source), plus the lifecycle classification the spec states in prose."
  (:require [interop.a2a.v1.schema :as schema]))

(def task-states
  "TaskState value names, proto order."
  (get schema/enums :lf.a2a.v1/TaskState))

(def roles
  "Role value names, proto order."
  (get schema/enums :lf.a2a.v1/Role))

(def terminal-task-states
  "Spec 1.0 section 3.1.2 / proto comments: \"This is a terminal state.\""
  #{"TASK_STATE_COMPLETED" "TASK_STATE_FAILED" "TASK_STATE_CANCELED" "TASK_STATE_REJECTED"})

(def interrupted-task-states
  "Proto comments: \"This is an interrupted state.\""
  #{"TASK_STATE_INPUT_REQUIRED" "TASK_STATE_AUTH_REQUIRED"})

(defn terminal? [state] (contains? terminal-task-states state))
(defn interrupted? [state] (contains? interrupted-task-states state))

(def task-state->work-state
  "TaskState -> interop.core.lifecycle WorkState. UNSPECIFIED has no neutral
  meaning and maps to nil."
  {"TASK_STATE_UNSPECIFIED"    nil
   "TASK_STATE_SUBMITTED"      :submitted
   "TASK_STATE_WORKING"        :working
   "TASK_STATE_COMPLETED"      :completed
   "TASK_STATE_FAILED"         :failed
   "TASK_STATE_CANCELED"       :canceled
   "TASK_STATE_INPUT_REQUIRED" :input-required
   "TASK_STATE_REJECTED"       :rejected
   "TASK_STATE_AUTH_REQUIRED"  :auth-required})

(def work-state->task-state
  (into {} (keep (fn [[k v]] (when v [v k]))) task-state->work-state))
