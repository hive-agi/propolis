(ns hive-a2a.executor
  "The A2A executor over hive-spi run-control: one A2A message becomes one
   hive run.

   Identity:
   - The SDK request handler assigns the A2A taskId before `execute`. It goes
     into the RunSpec as the :run/task-id correlation, which run-control
     echoes on the handle, and the executor keeps taskId -> RunHandle, so the
     task id IS the run's coordinate (the run id is the provider's).
   - contextId names the conversation. The run's transcript agent-id is
     \"a2a:<contextId>:<messageId>\", and when an IConversationStore is wired,
     the earlier rows of that conversation ride in :run/opts.
   - Cancel goes through IRunCancel.

   This namespace is the edge where hive-dsl Results end: run-control answers
   {:ok v} / {:error kw}, and what leaves here is a propolis error value or a
   StreamResponse map handed to `emit!`. Nothing throws out of it."
  (:require [clojure.string :as str]
            [hive-a2a.events :as ev]
            [hive-dsl.result :as r]
            [hive-spi.agent.run-control :as rc]
            [hive-spi.agent.transcript :as tx]
            [hive-spi.swarm.ports.messaging :as msg]
            [propolis.a2a.v1.ports :as ports]
            [propolis.core.errors :as errors])
  (:import (java.util UUID)))

;; SPDX-License-Identifier: LicenseRef-MITNC-1.1

(defn- uuid [] (str (UUID/randomUUID)))

(defn message-text
  "The text a ling is asked to work on: the message's text parts, joined."
  [message]
  (->> (:parts message) (keep :text) (str/join "\n")))

(defn run-spec
  "ctx (the IA2AExecutor ctx map) -> RunSpec. Pure."
  [{:keys [taskId contextId message]} {:keys [adapter conversation max-turns]}]
  (cond-> {:run/agent-id (str "a2a:" contextId ":" (:messageId message))
           :run/task (message-text message)
           :run/task-id taskId
           :run/opts (cond-> {:a2a/task-id taskId :a2a/context-id contextId}
                       (seq conversation) (assoc :a2a/conversation (vec conversation)))}
    adapter (assoc :run/adapter adapter)
    max-turns (assoc :run/limits {:max-turns max-turns})))

(defn- conversation-of [conversations context-id]
  (when (and conversations context-id)
    (r/rescue [] (vec (msg/fetch-conversation conversations context-id {:limit 100})))))

(defn- tail!
  "Drive the A2A task from the run until it is terminal. Emits through EMIT!.
   Returns nil, or an error value when the run could not be followed."
  [{:keys [ctl runs poll-ms timeout-ms]} task-id handle emit!]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)
        ref0     (:run/transcript-ref handle)]
    (loop [prev nil cursor (:cursor ref0)]
      (let [status (rc/observe-run ctl handle)]
        (if (r/err? status)
          (do (emit! (ev/failure-event (uuid) (:error status))) nil)
          (let [{:run/keys [state] :as st} (:ok status)
                since   (tx/transcript-since ctl (assoc ref0 :cursor cursor))
                entries (if (r/ok? since) (:ok since) [])
                cursor' (if-let [t (some :transcript/turn (rseq (vec entries)))] {:turn t} cursor)]
            (run! emit! (ev/step-events prev st entries))
            (cond
              (rc/terminal? st)
              (let [out (rc/await-run ctl handle 1000)
                    outcome (if (r/ok? out) (:ok out) st)
                    rest-entries (let [s (tx/transcript-since ctl (assoc ref0 :cursor cursor'))]
                                   (if (r/ok? s) (:ok s) []))]
                (run! emit! (mapv ev/entry->artifact-event (ev/artifact-entries rest-entries)))
                ;; A cancel that came in over A2A: the canceller already moved
                ;; the task to CANCELED, so emitting again would be refused.
                (when-not (and (= :cancelled (:run/state outcome))
                               (get-in @runs [task-id :a2a-cancelled?]))
                  (emit! (ev/outcome-event (uuid) outcome)))
                nil)

              (> (System/currentTimeMillis) deadline)
              (do (rc/cancel! ctl handle)
                  (emit! (ev/failure-event (uuid) :run/timeout))
                  nil)

              :else
              (do (Thread/sleep (long poll-ms))
                  (recur state cursor')))))))))

(defrecord RunControlExecutor [ctl conversations runs opts]
  ports/IA2AExecutor
  (execute [this ctx emit!]
    (let [spec (run-spec ctx (assoc opts :conversation (conversation-of conversations (:contextId ctx))))
          sub  (rc/submit! ctl spec)]
      (if (r/err? sub)
        (errors/error :jsonrpc/internal-error
                      {:message (str "hive run refused: " (symbol (:error sub)))})
        (let [handle (:ok sub)
              task-id (:taskId ctx)]
          (swap! runs assoc task-id {:handle handle})
          (tail! (merge {:poll-ms 25 :timeout-ms (* 30 60 1000)} opts
                        {:ctl ctl :runs runs})
                 task-id handle emit!)))))

  ports/IA2ATaskCanceller
  (cancel-task [_ {:keys [id]}]
    (if-let [{:keys [handle]} (get @runs id)]
      (do (swap! runs assoc-in [id :a2a-cancelled?] true)
          (let [c (rc/cancel! ctl handle)]
            (if (r/err? c)
              (errors/error :a2a/task-not-cancelable
                            {:message (str "hive run: " (symbol (:error c)))})
              nil)))
      ;; No hive run behind this task (it never reached run-control): the
      ;; request handler owns its state and may cancel it.
      nil)))

(defn run-executor
  "An IA2AExecutor + IA2ATaskCanceller over CTL, a value satisfying
   IRunSubmit, IRunObserve, IRunAwait, IRunCancel and ITranscriptQuery.
   CONVERSATIONS is an IConversationStore or nil. OPTS:
   {:poll-ms :timeout-ms :adapter :max-turns}."
  ([ctl] (run-executor ctl nil {}))
  ([ctl conversations opts]
   (->RunControlExecutor ctl conversations (atom {}) opts)))

(defn task-handle
  "The RunHandle behind A2A task TASK-ID, or nil."
  [executor task-id]
  (get-in @(:runs executor) [task-id :handle]))
