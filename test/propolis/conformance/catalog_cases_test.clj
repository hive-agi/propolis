(ns propolis.conformance.catalog-cases-test
  "Trifectas over propolis.conformance.catalog and .cases. Goldens are the
  official TCK requirement ids (the resource snapshot) and the full result of
  every conformance case; properties run over every catalog row and every case;
  mutants are the ways the verdict could silently weaken."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hive-test.golden :as golden]
            [hive-test.trifecta :refer [deftrifecta]]
            [propolis.conformance.cases :as cases]
            [propolis.conformance.catalog :as catalog]))

(def all-ids (vec (sort (map :id (concat catalog/a2a-requirements catalog/acp-requirements)))))
(def gen-id (gen/elements all-ids))

(deftest sources-are-pinned
  (is (= "propolis/conformance/tck-requirements.edn" catalog/resource-path))
  (is (= {:repo "https://github.com/a2aproject/a2a-tck" :commit "5e6f37c2d38eb3d7684686243c34d365c83df49b"}
         catalog/a2a-tck-source))
  (is (= {:repo "https://github.com/agentclientprotocol/acp-tck" :tag "v0.5.0" :commit "7c71c4d" :protocol-version 1}
         catalog/acp-tck-source))
  (is (= (:a2a catalog/requirements) catalog/a2a-requirements))
  (is (= (:acp catalog/requirements) catalog/acp-requirements))
  (is (= (count catalog/a2a-requirements) (count catalog/a2a-by-id)))
  (is (= (count catalog/acp-requirements) (count catalog/acp-by-id))))

(golden/deftest-golden official-ids-golden "test/golden/conformance/official-ids.edn" all-ids)

(deftest mcp-rows
  (is (= {:repo "https://github.com/modelcontextprotocol/conformance" :npm "@modelcontextprotocol/conformance"
          :version "0.2.0-alpha.12" :commit "f44482ba17df816d3176962a11cdf36aec9bda00"
          :requirement-sets #{"2026-07-28" "2025-11-25"}}
         catalog/mcp-conformance-source))
  (is (= (:mcp catalog/requirements) catalog/mcp-requirements))
  (is (= 104 (count catalog/mcp-requirements) (count catalog/mcp-by-id)))
  (testing "the frozen sets, counted per leg as the kit's YAML lists them"
    (let [n (fn [rv leg st] (count (filter #(and (= leg (:leg %)) (= st (get-in % [:sets rv]))) catalog/mcp-requirements)))]
      (is (= [37 32 13 7] [(n "2026-07-28" :server :required) (n "2026-07-28" :client :required)
                           (n "2026-07-28" :server :not-scored) (n "2026-07-28" :client :not-scored)]))
      (is (= [30 18 3 7] [(n "2025-11-25" :server :required) (n "2025-11-25" :client :required)
                          (n "2025-11-25" :server :not-scored) (n "2025-11-25" :client :not-scored)]))))
  (is (catalog/mcp-required? "server-stateless" "2026-07-28"))
  (is (not (catalog/mcp-required? "server-stateless" "2025-11-25")))
  (is (not (catalog/mcp-required? "tasks-lifecycle" "2026-07-28")) "the Tasks extension is not scored")
  (is (nil? (catalog/gating? "tools-list")) "MCP is scored per revision, not by gating?")
  (testing "no MCP id collides with an A2A or ACP id"
    (is (empty? (filter (some-fn catalog/a2a-by-id catalog/acp-by-id) (keys catalog/mcp-by-id))))))

(deftest every-pinned-id-is-in-the-catalog
  (is (every? #(catalog/known-id? (:pins %)) cases/cases))
  (is (= 10 (count (filter #(catalog/mcp-by-id (:pins %)) cases/cases)))))

;; ---------------------------------------------------------------------------
;; requirement / known-id?

(def id-cases
  {"a2a" "CORE-SEND-001" "a2a should" "CORE-HIST-001" "acp mandatory" "ACP-CANCEL-001"
   "acp capability" "ACP-LOAD-001" "unknown" "CORE-NOPE-999" "nil" nil "lowercase" "core-send-001"})

(deftrifecta requirement catalog/requirement
  {:golden-path "test/golden/conformance/requirement.edn" :cases id-cases
   :gen gen-id :pred #(contains? % :id)
   :mutations [["a2a-only" catalog/a2a-by-id] ["acp-only" catalog/acp-by-id] ["always-nil" (constantly nil)]]})

(defspec requirement-returns-its-row 200
  (prop/for-all [id gen-id] (= id (:id (catalog/requirement id)))))

(deftrifecta known-id catalog/known-id?
  {:golden-path "test/golden/conformance/known-id.edn" :cases id-cases
   :gen gen-id :pred true?
   :mutations [["always-true" (constantly true)] ["a2a-only" #(some? (catalog/a2a-by-id %))]]})

;; ---------------------------------------------------------------------------
;; gating?

(def gating-cases
  (into (sorted-map)
        (for [[l id] id-cases [al adv] {"none" #{} "loadSession" #{"loadSession"}}]
          [(str l " / " al) [id adv]])))

(defn- gating-oracle [id adv]
  (if-let [r (catalog/a2a-by-id id)]
    (= :must (:level r))
    (when-let [r (catalog/acp-by-id id)]
      (or (= :mandatory (:tier r)) (and (= :capability (:tier r)) (contains? adv (:capability r)))))))

(deftrifecta gating catalog/gating?
  {:golden-path "test/golden/conformance/gating.edn" :cases gating-cases :apply? true
   :gen (gen/tuple gen-id (gen/elements [#{} #{"loadSession"} (set (keep :capability catalog/acp-requirements))]))
   :property-type :oracle :oracle gating-oracle
   :mutations [["always-true" (constantly true)]
               ["should-gates" (fn [id & _] (some? (catalog/requirement id)))]
               ["capability-always" (fn [id & _] (catalog/gating? id (set (keep :capability catalog/acp-requirements))))]
               ["ignores-advertised" (fn [id & _] (catalog/gating? id))]]})

(deftest gating-one-arity-is-nothing-advertised
  (doseq [id all-ids] (is (= (catalog/gating? id #{}) (catalog/gating? id)) id)))

;; ---------------------------------------------------------------------------
;; cases: check, run-case, run-all

(def case-cases (into (sorted-map) (map (juxt :id identity)) cases/cases))

(deftrifecta check cases/check
  {:golden-path "test/golden/conformance/check.edn" :cases case-cases
   :gen (gen/elements cases/cases) :property-type :oracle :oracle :expect
   :mutations [["always-ok" (constantly :ok)]
               ["send-ignores-state" #(if (= :a2a-send-to-state (:check %)) :ok (cases/check %))]
               ["stream-closes-on-input" #(if (= :a2a-stream-closes (:check %)) (conj (cases/check %) "TASK_STATE_INPUT_REQUIRED") (cases/check %))]]})

(deftrifecta run-case cases/run-case
  {:golden-path "test/golden/conformance/run-case.edn" :cases case-cases
   :gen (gen/elements cases/cases) :pred :pass?
   :mutations [["always-pass" #(assoc (cases/run-case %) :pass? true)]
               ["drops-pins" #(dissoc (cases/run-case %) :pins)]]})

(deftest run-case-reports-a-failure
  (let [bad (assoc (first cases/cases) :expect :not-this)
        r (cases/run-case bad)]
    (is (false? (:pass? r)))
    (is (= :not-this (:expected r)))
    (is (= (cases/check bad) (:actual r)))))

(deftrifecta run-all cases/run-all
  {:golden-path "test/golden/conformance/run-all.edn"
   :cases {"official" cases/cases "empty" [] "one broken" [(assoc (first cases/cases) :expect :no)]}
   :gen (gen/vector (gen/elements cases/cases) 0 5) :pred #(and (zero? (:fail %)) (empty? (:failures %)))
   :mutations [["never-fails" (fn [cs] {:pass (count cs) :fail 0 :failures []})]
               ["no-failures-listed" #(assoc (cases/run-all %) :failures [])]]})

(deftest run-all-zero-arity-is-every-case
  (is (= (cases/run-all cases/cases) (cases/run-all)))
  (is (= {:pass (count cases/cases) :fail 0 :failures []} (cases/run-all))))

(deftest every-check-kind-has-a-method
  (is (every? #(get-method cases/check (:check %)) cases/cases))
  (is (nil? (get-method cases/check :default)) "an unknown check kind is an error, not a silent pass"))
