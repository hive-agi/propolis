(ns hive-a2a.tck
  "Stub mode for the a2a-tck: an IA2AExecutor that answers the TCK's
   `tck-*` messageId prefixes with the scripted behaviour the a2a-java TCK
   SUT has (a2a-java tck/ TckAgentExecutorProducer, ported in the sp1 spike),
   and sends every other message to the hive run-control executor.

   In stub mode that run-control is `auto-stub`: hive-spi's in-memory
   StubRunControl reached only through the run-control ports, with a driver
   that moves each submitted run one turn and then to :succeeded. So the
   default path of the TCK exercises the real executor, task mapping and
   lifecycle tables; only the run itself is fake.

   Everything goes out through `emit!` as propolis StreamResponse maps; no SDK
   type appears here."
  (:require [clojure.string :as str]
            [hive-a2a.events :as ev]
            [hive-dsl.result :as r]
            [hive-spi.agent.run-control :as rc]
            [hive-spi.agent.stub :as stub]
            [hive-spi.agent.transcript :as tx]
            [propolis.a2a.v1.ports :as ports])
  (:import (java.util UUID)))

;; SPDX-License-Identifier: LicenseRef-MITNC-1.1

(defn- mid [] (str (UUID/randomUUID)))
(defn- status [state & [message]]
  {:statusUpdate {:status (cond-> {:state state} message (assoc :message message))}})
(defn- working [] (status "TASK_STATE_WORKING"))
(defn- completed [& [message]] (status "TASK_STATE_COMPLETED" message))
(defn- artifact [parts & {:keys [id append last-chunk]}]
  {:artifactUpdate (cond-> {:artifact {:artifactId (or id (mid)) :parts parts}}
                     (some? append) (assoc :append append)
                     (some? last-chunk) (assoc :lastChunk last-chunk))})
(defn- text [t] [{:text t}])
(def ^:private file-bytes [{:raw "dGNr" :mediaType "text/plain" :filename "output.txt"}])

(def scripts
  "messageId prefix -> the events it emits, in TCK order. Longer prefixes
   first: lookup takes the first prefix that matches."
  [["tck-stream-artifact-chunked"
    [(working)
     (artifact (text "chunk-1 ") :id "chunked" :append true :last-chunk false)
     (artifact (text "chunk-2") :id "chunked" :append true :last-chunk true)
     (completed)]]
   ["test-resubscribe-message-id" [(working) ::sleep (completed)]]
   ["tck-stream-artifact-text" [(working) (artifact (text "Streamed text content")) (completed)]]
   ["tck-stream-artifact-file" [(working) (artifact file-bytes) (completed)]]
   ["tck-stream-ordering-001" [(working) (artifact (text "Ordered output")) (completed)]]
   ["tck-artifact-file-url"
    [(artifact [{:url "https://example.com/output.txt" :mediaType "text/plain" :filename "output.txt"}])
     (completed)]]
   ["tck-message-response" [{:message (ev/agent-message "tck-direct" "Direct message response")}]]
   ["tck-input-required" [(status "TASK_STATE_INPUT_REQUIRED")]]
   ["tck-complete-task" [(completed (ev/agent-message "tck-complete" "Hello from TCK"))]]
   ["tck-artifact-text" [(artifact (text "Generated text content")) (completed)]]
   ["tck-artifact-file" [(artifact file-bytes) (completed)]]
   ["tck-artifact-data" [(artifact [{:data {"key" "value" "count" 42}}]) (completed)]]
   ["tck-reject-task" ::reject]
   ["tck-stream-001" [(working) (artifact (text "Stream hello from TCK")) (completed)]]
   ["tck-stream-002" [(completed)]]
   ["tck-stream-003" [(working) (artifact (text "Stream task lifecycle")) (completed)]]])

(defn script-for
  "The script for MESSAGE-ID, or nil when no TCK prefix matches."
  [message-id]
  (some (fn [[prefix s]] (when (str/starts-with? (str message-id) prefix) s)) scripts))

(def rejected
  "The error the TCK SUT raises for tck-reject-task (A2AError code -1)."
  {:propolis/error :tck/rejected :code -1 :message "rejected"})

(defrecord TckExecutor [fallback sleep-ms]
  ports/IA2AExecutor
  (execute [_ ctx emit!]
    (let [s (script-for (get-in ctx [:message :messageId]))]
      (cond
        (= ::reject s) rejected
        s (do (doseq [e s]
                (if (= ::sleep e)
                  (try (Thread/sleep (long sleep-ms))
                       (catch InterruptedException _ (.interrupt (Thread/currentThread))))
                  (emit! e)))
              nil)
        :else (ports/execute fallback ctx emit!))))

  ports/IA2ATaskCanceller
  (cancel-task [_ req]
    (if (satisfies? ports/IA2ATaskCanceller fallback)
      (ports/cancel-task fallback req)
      nil)))

(defn tck-executor
  "Scripted TCK prefixes in front of FALLBACK (an IA2AExecutor)."
  ([fallback] (tck-executor fallback 4000))
  ([fallback sleep-ms] (->TckExecutor fallback sleep-ms)))

;; ---------------------------------------------------------------------------
;; auto-stub: StubRunControl that drives itself

(defrecord AutoStub [inner reply-fn]
  rc/IRunSubmit
  (submit! [_ spec]
    (let [res (rc/submit! inner spec)]
      (when (r/ok? res)
        (let [h (:ok res)]
          (future
            (Thread/sleep 5)
            (stub/advance! inner h)
            (reply-fn inner h spec)
            (stub/finish! inner h :succeeded))))
      res))
  rc/IRunObserve
  (observe-run [_ h] (rc/observe-run inner h))
  rc/IRunAwait
  (await-run [_ h t] (rc/await-run inner h t))
  rc/IRunCancel
  (cancel! [_ h] (rc/cancel! inner h))
  rc/IRunCleanup
  (cleanup! [_ h] (rc/cleanup! inner h))
  tx/ITranscriptQuery
  (transcript-since [_ ref] (tx/transcript-since inner ref))
  (query-by-agent [_ a] (tx/query-by-agent inner a)))

(defn auto-stub
  "A run-control that finishes every run by itself: one turn, then
   :succeeded. REPLY-FN (inner handle spec) may drive extra turns; default
   none."
  ([] (auto-stub (fn [_ _ _] nil)))
  ([reply-fn] (->AutoStub (stub/create) reply-fn)))
