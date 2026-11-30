(ns propolis.conformance.catalog
  "The official TCK requirement ids, as data, so our cases name the same
  requirement the official kits report.

  The rows live in resources/propolis/conformance/tck-requirements.edn, a
  snapshot of pinned clones (a2a-tck commit 5e6f37c; acp-tck v0.5.0; MCP
  conformance kit 0.2.0-alpha.12, its 2026-07-28 and 2025-11-25 sets). The kits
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

(def mcp-conformance-source
  "The MCP conformance kit the :mcp rows come from. Its requirement ids are
  scenario names; each row says per revision whether the scenario is
  :required or :not-scored."
  {:repo "https://github.com/modelcontextprotocol/conformance"
   :npm "@modelcontextprotocol/conformance" :version "0.2.0-alpha.12"
   :commit "f44482ba17df816d3176962a11cdf36aec9bda00"
   :requirement-sets #{"2026-07-28" "2025-11-25"}})

(def mcp-requirements
  "[{:id :leg :server|:client :sets {revision :required|:not-scored} :reasons?}]"
  (:mcp requirements))

(def mcp-by-id (into {} (map (juxt :id identity)) mcp-requirements))

(defn requirement [id] (or (a2a-by-id id) (acp-by-id id) (mcp-by-id id)))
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

(defn mcp-required?
  "(scenario id, revision) -> true when the MCP conformance kit's frozen
  requirement set for `revision` lists the scenario as required (not
  :not-scored), false otherwise. gating? answers nil for an MCP id: MCP
  scores per revision, not per level."
  [id revision]
  (= :required (get-in mcp-by-id [id :sets revision])))
