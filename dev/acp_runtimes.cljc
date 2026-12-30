(ns acp-runtimes
  "Runs the ACP version tests on the runtime that loads this file, for the
  runtimes `clojure -M:test` does not cover:

    bb -Sdeps '{:paths [\"src\" \"test\" \"dev\"] :deps {metosin/malli {:mvn/version \"0.20.3\"}}}' \\
       -m acp-runtimes
    clojure -Sdeps '{:aliases {:cljs {:extra-paths [\"test\" \"dev\"]
                                      :extra-deps {org.clojure/clojurescript {:mvn/version \"1.12.145\"}
                                                   org.clojure/test.check {:mvn/version \"1.1.3\"}}}}}' \\
            -M:cljs -m cljs.main -t node -d target/cljs -o target/cljs/main.js -c acp-runtimes
    node target/cljs/main.js

  Exits non-zero on any failure or error."
  (:require [clojure.test :as t]
            [propolis.acp.draft.v2-test]
            [propolis.acp.versions-test]))

#?(:cljs (defmethod t/report [::t/default :end-run-tests] [m]
           (println (select-keys m [:test :pass :fail :error]))
           (set! (.-exitCode js/process) (if (t/successful? m) 0 1))))

(defn -main [& _]
  #?(:clj (let [{:keys [fail error] :as r} (t/run-tests 'propolis.acp.versions-test 'propolis.acp.draft.v2-test)]
            (println (select-keys r [:test :pass :fail :error]))
            (System/exit (if (zero? (+ fail error)) 0 1)))
     :cljs (t/run-tests 'propolis.acp.versions-test 'propolis.acp.draft.v2-test)))

#?(:cljs (set! *main-cli-fn* -main))
