(ns propolis.test-runner
  "clojure -M:test : finds every *-test ns under test/ and runs it. Exit code
  is the failure + error count, so CI goes red on any failure."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :as t]))

(defn- test-roots
  "test/ always; test-sdk/ only when it is on the classpath (the :sdk-test
  alias), so the core suite never needs the SDK jars."
  []
  (let [cp (set (str/split (System/getProperty "java.class.path") #":"))]
    (filterv #(or (= "test" %) (contains? cp %)) ["test" "test-sdk"])))

(defn- test-nses []
  (->> (test-roots)
       (mapcat (fn [root]
                 (->> (file-seq (io/file root))
                      (map str)
                      (filter #(re-find #"_test\.clj[c]?$" %))
                      (map #(-> %
                                (str/replace (re-pattern (str "^" root "/")) "")
                                (str/replace #"\.clj[c]?$" "")
                                (str/replace "/" ".")
                                (str/replace "_" "-")
                                symbol)))))
       sort))

(defn -main [& _]
  (let [nses (test-nses)]
    (apply require nses)
    (let [{:keys [fail error] :as r} (apply t/run-tests nses)]
      (println (select-keys r [:test :pass :fail :error]))
      (shutdown-agents)
      (System/exit (+ fail error)))))
