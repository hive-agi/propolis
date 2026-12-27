(ns hive-a2a.store
  "The A2A task store: IA2ATaskReader + IA2ATaskWriter over an atom of Task
   maps (propolis wire shape), wrapped by propolis.a2a.sdk.adapter/task-store
   for the SDK.

   The SDK's event processor is the only writer: every event the executor
   emits from run-control is folded into the Task by the SDK and saved here,
   so the store holds the run-control state as A2A sees it. In-memory is what
   the TCK and s3 need; a durable store behind the same two ports is s6 work.

   ListTasks follows the a2a-java InMemoryTaskStore semantics exactly (the
   TCK was written against them): filter by contextId / status /
   statusTimestampAfter, sort by status timestamp (ms) descending then id,
   keyset page tokens \"<epoch-ms>:<id>\", default page size 50, history
   trimmed to historyLength (absent = 0), artifacts only when asked."
  (:require [clojure.string :as str]
            [propolis.a2a.v1.ports :as ports]
            [propolis.core.errors :as errors])
  (:import (java.time Instant)))

;; SPDX-License-Identifier: LicenseRef-MITNC-1.1

(def default-page-size 50)

(defn- ts-ms [task]
  (some-> (get-in task [:status :timestamp]) Instant/parse .toEpochMilli))

(defn- order
  "timestamp desc (absent last), then id asc."
  [a b]
  (let [ta (ts-ms a) tb (ts-ms b)]
    (cond
      (and ta tb (not= ta tb)) (compare tb ta)
      (and ta (nil? tb)) -1
      (and tb (nil? ta)) 1
      :else (compare (:id a) (:id b)))))

(defn- after-token? [[tok-ms tok-id] task]
  (let [t (ts-ms task)]
    (and t (or (< t tok-ms) (and (= t tok-ms) (pos? (compare (:id task) tok-id)))))))

(defn parse-token
  "\"<ms>:<id>\" -> [ms id], nil for blank, or an invalid-params error value."
  [s]
  (when-not (str/blank? s)
    (let [[ms id] (str/split s #":" 2)]
      (if-let [n (and (seq id) (parse-long (str ms)))]
        [n id]
        (errors/error :jsonrpc/invalid-params {:message "Invalid pageToken format"})))))

(defn- shape [task history-length include-artifacts?]
  (let [h (vec (:history task))
        h (if (> (count h) history-length) (subvec h (- (count h) history-length)) h)]
    (cond-> (dissoc task :history)
      (seq h) (assoc :history h)
      (not include-artifacts?) (dissoc :artifacts))))

(defn list-page
  "Pure: the ListTasksResponse for REQ over TASKS (a seq of Task maps)."
  [tasks {:keys [contextId status statusTimestampAfter pageSize pageToken historyLength includeArtifacts]}]
  (let [token (parse-token pageToken)]
    (if (errors/error? token)
      token
      (let [after-ms (some-> statusTimestampAfter Instant/parse .toEpochMilli)
            matched (->> tasks
                         (filter #(or (nil? contextId) (= contextId (:contextId %))))
                         (filter #(or (nil? status) (= status (get-in % [:status :state]))))
                         (filter #(or (nil? after-ms) (some-> (ts-ms %) (> after-ms))))
                         (sort order)
                         vec)
            start (if token (count (take-while #(not (after-token? token %)) matched)) 0)
            size (or pageSize default-page-size)
            end (min (+ start size) (count matched))
            page (subvec matched start end)
            next-token (when (< end (count matched))
                         (let [last-task (nth matched (dec end))]
                           (str (ts-ms last-task) ":" (:id last-task))))]
        {:tasks (mapv #(shape % (or historyLength 0) (boolean includeArtifacts)) page)
         :totalSize (count matched)
         :pageSize (count page)
         :nextPageToken (or next-token "")}))))

(defrecord AtomTaskStore [tasks]
  ports/IA2ATaskReader
  (get-task [_ {:keys [id]}]
    (or (get @tasks id) (errors/error :a2a/task-not-found)))
  (list-tasks [_ req] (list-page (vals @tasks) req))

  ports/IA2ATaskWriter
  (save-task [_ task] (swap! tasks assoc (:id task) task) nil)
  (delete-task [_ {:keys [id]}] (swap! tasks dissoc id) nil))

(defn atom-store [] (->AtomTaskStore (atom {})))
