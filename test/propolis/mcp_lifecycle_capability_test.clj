(ns propolis.mcp-lifecycle-capability-test
  "Trifectas over the MCP rows of propolis.core.lifecycle (task status,
  outcome per revision) and the MCP capability derivation in
  propolis.capability (satisfies? on propolis.mcp.ports, honesty check)."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hive-test.trifecta :refer [deftrifecta]]
            [propolis.capability :as cap]
            [propolis.core.lifecycle :as life]
            [propolis.mcp.ports :as p]
            [propolis.mcp.revisions :as rev]))

;; ---------------------------------------------------------------------------
;; Lifecycle

(deftest task-status-tables
  (is (= ["working" "input_required" "completed" "failed" "cancelled"] life/mcp-task-statuses))
  (is (= (set life/work-states) (set (keys life/work-state->mcp-task-status))) "total over WorkState")
  (is (= (set life/mcp-task-statuses) (set (vals life/work-state->mcp-task-status))) "onto every status")
  (testing "the back table inverts the forward one on its image"
    (doseq [[st ws] life/mcp-task-status->work-state]
      (is (= st (life/work-state->mcp-task-status ws)))))
  (testing "terminal work maps to a terminal task status and back"
    (doseq [ws life/terminal-states]
      (is (life/terminal? (life/mcp-task-status->work-state (life/work-state->mcp-task-status ws)))))))

(def outcome-cases
  (into (sorted-map)
        (for [ws life/work-states v rev/ordered t [false true]]
          [(str (name ws) " " v (when t " tasks")) [ws v t]])))

(deftrifecta mcp-outcome life/work-state->mcp-outcome
  {:golden-path "test/golden/lifecycle/work-state-to-mcp-outcome.edn" :cases outcome-cases :apply? true
   :gen (gen/tuple (gen/elements life/work-states) (gen/elements rev/ordered) gen/boolean)
   :pred (set life/mcp-outcomes)
   :mutations [["running-always-task" (fn [ws v t] (if (life/active? ws) :task (life/work-state->mcp-outcome ws v t)))]
               ["failed-is-complete" (fn [ws v t] (if (= :failed ws) :complete (life/work-state->mcp-outcome ws v t)))]
               ["input-required-everywhere" (fn [ws v t] (if (= :input-required ws) :input-required (life/work-state->mcp-outcome ws v t)))]
               ["ignores-tasks" (fn [ws v _] (life/work-state->mcp-outcome ws v false))]]})

(defspec only-modern-says-input-required 200
  (prop/for-all [ws (gen/elements life/work-states) v (gen/elements rev/ordered) t gen/boolean]
    (let [o (life/work-state->mcp-outcome ws v t)]
      (and (or (not= :input-required o) (= :modern (rev/era v)))
           (or (not= :task o) (and t (rev/feature? "2025-11-25" :tasks) (>= (compare v "2025-11-25") 0)))))))

;; ---------------------------------------------------------------------------
;; Capability

(def tools (reify p/IMcpToolCatalog (list-tools [_ _] {:tools []}) p/IMcpToolCaller (call-tool [_ _] {:content []})))
(def catalog-only (reify p/IMcpToolCatalog (list-tools [_ _] {:tools []})))
(def full (reify
            p/IMcpToolCatalog (list-tools [_ _] {:tools []})
            p/IMcpToolCaller (call-tool [_ _] {:content []})
            p/IMcpResourceCatalog (list-resources [_ _] {:resources []}) (list-resource-templates [_ _] {:resourceTemplates []})
            p/IMcpResourceReader (read-resource [_ _] {:contents []})
            p/IMcpPromptCatalog (list-prompts [_ _] {:prompts []}) (get-prompt [_ _] {:messages []})
            p/IMcpCompleter (complete [_ _] {:completion {:values []}})))
(def client (reify p/IMcpSampler (create-message [_ _] {}) p/IMcpRootsProvider (list-roots [_ _] {:roots []})
              p/IMcpElicitor (elicit [_ _] {:action "decline"})))

(def server-impls {"none" (reify) "tools" tools "catalog only" catalog-only "full" full})

(deftrifecta mcp-server-capabilities cap/mcp-server-capabilities
  {:golden-path "test/golden/capability/mcp-server-capabilities.edn" :apply? true
   :cases (into (sorted-map) (for [[l i] server-impls v ["2024-11-05" "2025-06-18" "2026-07-28"]] [(str l " " v) [i v]]))
   :gen (gen/tuple (gen/elements (vals server-impls)) (gen/elements rev/ordered)) :pred map?
   :mutations [["tools-from-catalog" (fn [i v] (cond-> (cap/mcp-server-capabilities i v) (satisfies? p/IMcpToolCatalog i) (assoc :tools {})))]
               ["completions-always" (fn [i v] (cond-> (cap/mcp-server-capabilities i v) (satisfies? p/IMcpCompleter i) (assoc :completions {})))]
               ["nothing" (fn [_ _] {})]]})

(deftrifecta mcp-client-capabilities cap/mcp-client-capabilities
  {:golden-path "test/golden/capability/mcp-client-capabilities.edn" :apply? true
   :cases {"none 2025-06-18" [(reify) "2025-06-18"] "full 2025-03-26" [client "2025-03-26"]
           "full 2025-06-18" [client "2025-06-18"] "full 2026-07-28" [client "2026-07-28"]}
   :gen (gen/tuple (gen/elements [client (reify)]) (gen/elements rev/ordered)) :pred map?
   :mutations [["elicitation-always" (fn [i v] (cond-> (cap/mcp-client-capabilities i v) (satisfies? p/IMcpElicitor i) (assoc :elicitation {})))]
               ["nothing" (fn [_ _] {})]]})

(deftest honesty
  (is (cap/mcp-honest? full :server "2026-07-28" {:tools {:listChanged true} :resources {} :prompts {} :completions {} :logging {}}))
  (is (not (cap/mcp-honest? catalog-only :server "2026-07-28" {:tools {}})) "listing without calling is not the tools capability")
  (is (not (cap/mcp-honest? tools :server "2025-06-18" {:tools {} :resources {}})))
  (is (cap/mcp-honest? tools :server "2025-06-18" {:tools {} :logging {} :extensions {}}) "unjudged capabilities pass")
  (is (cap/mcp-honest? client :client "2025-06-18" {:sampling {} :roots {:listChanged true} :elicitation {}}))
  (is (not (cap/mcp-honest? (reify) :client "2025-06-18" {:roots {}}))))

(defspec derived-capabilities-are-honest 100
  (prop/for-all [i (gen/elements (vals server-impls)) v (gen/elements rev/ordered)]
    (cap/mcp-honest? i :server v (cap/mcp-server-capabilities i v))))
