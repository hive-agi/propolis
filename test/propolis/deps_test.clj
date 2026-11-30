(ns propolis.deps-test
  "Guard rails: the package depends on clojure + malli only, and no source ns
  requires hive-dsl, hive-spi or a JSON library."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]))

(deftest deps-are-clojure-and-malli-only
  (is (= #{'org.clojure/clojure 'metosin/malli}
         (set (keys (:deps (edn/read-string (slurp "deps.edn"))))))))

(deftest no-forbidden-requires
  (doseq [dir ["src" "src-sdk"]
          f (file-seq (io/file dir)) :when (.isFile f)]
    (let [ns-form (read-string {:read-cond :allow :features #{:clj :cljs}} (slurp f))
          required (->> (tree-seq coll? seq ns-form) (filter symbol?) (map str))]
      (is (not-any? #(re-find #"^(hive[-.]|cheshire|jsonista|clojure\.data\.json)" %) required)
          (str f " requires a forbidden ns"))
      (when (= "src" dir)
        (is (not-any? #(re-find #"^(org\.a2aproject|com\.agentclientprotocol)" %) required)
            (str f ": the cljc core must not name an SDK"))))))

(deftest sdk-lives-behind-the-sdk-alias
  (let [{:keys [paths aliases]} (edn/read-string (slurp "deps.edn"))]
    (is (not-any? #{"src-sdk"} paths))
    (is (= ["src-sdk"] (get-in aliases [:sdk :extra-paths])))
    (is (every? #(contains? #{"org.a2aproject.sdk" "com.agentclientprotocol"} (namespace %))
                (keys (get-in aliases [:sdk :extra-deps])))
        "the :sdk alias carries only the official A2A and ACP SDKs")))
