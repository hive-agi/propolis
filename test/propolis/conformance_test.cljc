(ns propolis.conformance-test
  (:require [clojure.test :refer [deftest is testing]]
            [propolis.conformance.catalog :as catalog]
            [propolis.conformance.cases :as cases]))

(deftest catalog-snapshot
  (is (= 133 (count catalog/a2a-requirements)))
  (is (= 134 (count catalog/acp-requirements)))
  (is (apply distinct? (map :id (concat catalog/a2a-requirements catalog/acp-requirements))))
  (is (every? #{:must :should :may} (map :level catalog/a2a-requirements)))
  (is (every? #{:mandatory :capability :advisory :informational} (map :tier catalog/acp-requirements)))
  (is (every? :capability (filter #(= :capability (:tier %)) catalog/acp-requirements))
      "a CAPABILITY row names its capability")
  (is (catalog/gating? "CORE-SEND-001"))
  (is (not (catalog/gating? "CORE-HIST-001")) "SHOULD is not gating")
  (is (not (catalog/gating? "ACP-LOAD-001")) "capability not advertised")
  (is (catalog/gating? "ACP-LOAD-001" #{"loadSession"})))

(deftest cases-pin-official-ids
  (is (apply distinct? (map :id cases/cases)))
  (is (<= 15 (count cases/cases)))
  (doseq [c cases/cases]
    (is (catalog/known-id? (:pins c)) (str (:id c) " pins unknown id " (:pins c)))))

(deftest conformance-cases
  (doseq [c cases/cases]
    (testing (str (:id c) " [" (:pins c) "] " (:doc c))
      (let [{:keys [pass? expected actual]} (cases/run-case c)]
        (is pass? (str (:id c) " expected " (pr-str expected) " got " (pr-str actual)))))))
