(ns interop.conformance.a2a-test
  "Every golden vector must produce exactly its expected verdict and code."
  (:require [clojure.test :refer [deftest is testing]]
            [interop.conformance.a2a :as tck]))

(deftest vector-ids-are-unique
  (is (apply distinct? (map :id tck/vectors))))

(deftest vectors-cover-both-verdicts
  (let [by (group-by #(get-in % [:expect :valid?]) tck/vectors)]
    (is (<= 15 (count tck/vectors)))
    (is (seq (by true)))
    (is (seq (by false)))
    (is (every? #(int? (get-in % [:expect :code])) (by false))
        "every invalid vector names its expected error code")))

(deftest golden-vectors
  (doseq [v tck/vectors]
    (testing (str (:id v) " " (:doc v))
      (let [{:keys [pass? expected actual]} (tck/run-vector v)]
        (is pass? (str (:id v) " expected " expected " got " actual))))))
