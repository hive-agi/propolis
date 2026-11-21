(ns interop.core.lifecycle
  "Protocol-neutral work lifecycle. WorkState is a closed set, so it is data:
  an enum plus predicate sets, never a protocol.

  Each protocol context projects its own states onto these keywords (see
  interop.a2a.v1.enums/task-state->work-state).")

(def work-states
  "Every neutral state, in lifecycle order."
  [:submitted :working :input-required :auth-required
   :completed :failed :canceled :rejected])

(def WorkState (into [:enum] work-states))

(def terminal-states
  "Work is finished and accepts no further input."
  #{:completed :failed :canceled :rejected})

(def interrupted-states
  "Work is paused until the counterpart supplies something."
  #{:input-required :auth-required})

(def active-states #{:submitted :working})

(defn terminal? [s] (contains? terminal-states s))
(defn interrupted? [s] (contains? interrupted-states s))
(defn active? [s] (contains? active-states s))

(defn accepts-input?
  "A message may continue work that is not terminal."
  [s]
  (and (some? s) (not (terminal? s))))

(defn cancelable?
  "Only non-terminal work can be canceled."
  [s]
  (accepts-input? s))
