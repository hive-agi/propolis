(ns interop.deps-test
  "Guard rails: the package depends on clojure + malli only, and no source ns
  requires hive-dsl, hive-spi or a JSON library."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]))

(deftest deps-are-clojure-and-malli-only
  (is (= #{'org.clojure/clojure 'metosin/malli}
         (set (keys (:deps (edn/read-string (slurp "deps.edn"))))))))

(deftest no-forbidden-requires
  (doseq [f (file-seq (io/file "src")) :when (.isFile f)]
    (let [ns-form (read-string {:read-cond :allow :features #{:clj :cljs}} (slurp f))
          required (->> (tree-seq coll? seq ns-form) (filter symbol?) (map str))]
      (is (not-any? #(re-find #"^(hive[-.]|cheshire|jsonista|clojure\.data\.json)" %) required)
          (str f " requires a forbidden ns")))))
