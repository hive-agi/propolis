(ns hive-a2a.events
  "Pure mapping from hive run events to A2A StreamResponse maps.

   A hive run is tailed the way hive-spi.agent.run-control prescribes: a loop
   over observe-run (a RunStatus) and transcript-since (new transcript
   entries). Each step of that loop is turned into A2A events here:
   - a RunState change becomes a statusUpdate whose TaskState comes from the
     propolis.core.lifecycle tables (run-state -> work-state -> task-state);
   - each new assistant transcript entry becomes an artifactUpdate;
   - a terminal RunOutcome becomes the final statusUpdate, carrying the
     failure reason as an agent message when the run failed.

   No I/O, no SDK types: plain maps in the propolis.a2a.v1 port shape, which
   propolis.a2a.sdk.adapter turns into AgentEmitter calls."
  (:require [propolis.core.lifecycle :as life]))

;; SPDX-License-Identifier: LicenseRef-MITNC-1.1

(defn task-state
  "RunState keyword -> A2A TaskState string, through the lifecycle tables."
  [run-state]
  (life/run-state->task-state run-state))

(defn agent-message
  "An agent Message map with one text part."
  [message-id text]
  {:messageId message-id :role "ROLE_AGENT" :parts [{:text text}]})

(defn status-event
  "A statusUpdate StreamResponse for RUN-STATE, with an optional agent message."
  ([run-state] (status-event run-state nil))
  ([run-state message]
   {:statusUpdate {:status (cond-> {:state (task-state run-state)}
                             message (assoc :message message))}}))

(defn- entry-text [content]
  (if (string? content) content (pr-str content)))

(defn entry->artifact-event
  "One transcript entry -> an artifactUpdate. The artifact id is stable per
   turn, so a replayed step never mints a second artifact for the same turn."
  [{:transcript/keys [turn content]}]
  {:artifactUpdate {:artifact {:artifactId (str "turn-" turn)
                               :name (str "turn " turn)
                               :parts [{:text (entry-text content)}]}}})

(defn artifact-entries
  "The entries a client sees as output: assistant turns only."
  [entries]
  (filter #(= :assistant (:transcript/role %)) entries))

(defn step-events
  "Events for one tail step: artifacts for the new assistant ENTRIES, then a
   statusUpdate when the run moved from PREV-STATE to a new non-terminal
   state. Terminal states are not emitted here; see `outcome-event`.
   Returns a vector of StreamResponse maps."
  [prev-state {:run/keys [state]} entries]
  (cond-> (mapv entry->artifact-event (artifact-entries entries))
    (and (not= prev-state state)
         (not (life/terminal? (life/run-state->work-state state))))
    (conj (status-event state))))

(defn outcome-event
  "The final statusUpdate for a terminal RunOutcome. A failed run carries its
   error type as an agent message, so the client sees why."
  [message-id {:run/keys [state error]}]
  (status-event state
                (when (= :failed state)
                  (agent-message message-id
                                 (str "run failed: " (some-> error :error/type symbol str))))))

(defn failure-event
  "The final statusUpdate when the run could not be driven at all (submit
   refused, observe lost the run, deadline passed). REASON is a keyword."
  [message-id reason]
  (status-event :failed (agent-message message-id (str "hive-a2a: " (symbol reason)))))
