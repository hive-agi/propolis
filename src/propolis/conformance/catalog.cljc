(ns propolis.conformance.catalog
  "The official TCK requirement ids, as data, so our cases name the same
  requirement the official kits report.

  The rows live in resources/propolis/conformance/tck-requirements.edn, a
  snapshot of pinned clones (a2a-tck commit 5e6f37c; acp-tck v0.5.0). The kits
  are normative; the texts here are summaries. On a TCK bump, re-snapshot.

  This ns is clj-only at load (it reads a classpath resource); the data is
  plain EDN, so a cljs consumer can inline it."
  #?(:clj (:require [clojure.edn :as edn]
                    [clojure.java.io :as io])))

(def resource-path "propolis/conformance/tck-requirements.edn")

(def a2a-tck-source {:repo "https://github.com/a2aproject/a2a-tck"
                     :commit "5e6f37c2d38eb3d7684686243c34d365c83df49b"})
(def acp-tck-source {:repo "https://github.com/agentclientprotocol/acp-tck"
                     :tag "v0.5.0" :commit "7c71c4d" :protocol-version 1})

#?(:clj
   (def requirements
     "{:a2a [{:id :section :level :group :title}] :acp [{:id :tier :capability :text}]}"
     (edn/read-string (slurp (io/resource resource-path)))))

(def a2a-requirements (:a2a requirements))
(def acp-requirements (:acp requirements))

(def a2a-by-id (into {} (map (juxt :id identity)) a2a-requirements))
(def acp-by-id (into {} (map (juxt :id identity)) acp-requirements))

(defn requirement [id] (or (a2a-by-id id) (acp-by-id id)))
(defn known-id? [id] (some? (requirement id)))

(defn gating?
  "Does failing this requirement fail the official verdict?
  a2a-tck: level :must. acp-tck: tier :mandatory, or :capability when that
  capability name is in `advertised` (e.g. #{\"loadSession\"})."
  ([id] (gating? id #{}))
  ([id advertised]
   (if-let [r (a2a-by-id id)]
     (= :must (:level r))
     (when-let [r (acp-by-id id)]
       (or (= :mandatory (:tier r))
           (and (= :capability (:tier r)) (contains? advertised (:capability r))))))))
