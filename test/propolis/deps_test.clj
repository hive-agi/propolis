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

(deftest modules-stay-out-of-the-core
  ;; modules/* (hive-a2a) carry their own deps.edn with hive deps; no core
  ;; path, alias or published src-dir may reach into them.
  (let [{:keys [paths aliases deps]} (edn/read-string (slurp "deps.edn"))
        all-paths (concat paths (mapcat :extra-paths (vals aliases))
                          (:src-dirs (edn/read-string (slurp "version.edn"))))
        all-deps  (concat (keys deps) (mapcat (comp keys :extra-deps) (vals aliases)))]
    (is (not-any? #(re-find #"^(\./)?modules" %) all-paths))
    (is (not-any? #{'io.github.hive-agi/hive-addon 'io.github.hive-agi/hive-spi
                    'io.github.hive-agi/hive-dsl 'io.github.hive-agi/hive-a2a 'aleph/aleph}
                  all-deps)
        "hive runtime deps belong to modules/hive-a2a/deps.edn only")))

(deftest sdk-lives-behind-the-sdk-alias
  (let [{:keys [paths aliases]} (edn/read-string (slurp "deps.edn"))]
    (is (not-any? #{"src-sdk"} paths))
    (is (= ["src-sdk"] (get-in aliases [:sdk :extra-paths])))
    (is (every? #(contains? #{"org.a2aproject.sdk" "com.agentclientprotocol"} (namespace %))
                (keys (get-in aliases [:sdk :extra-deps])))
        "the :sdk alias carries only the official A2A and ACP SDKs")))
