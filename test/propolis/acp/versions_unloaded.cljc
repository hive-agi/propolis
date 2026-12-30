(ns propolis.acp.versions-unloaded
  "What a process that never loads propolis.acp.draft.v2 sees. Not a *-test ns:
  the suite loads every namespace into one JVM, so versions_test runs this
  file in a JVM of its own. It also runs directly:

    bb -Sdeps '{:paths [\"src\" \"test\"] :deps {metosin/malli {:mvn/version \"0.20.3\"}}}' \\
       -m propolis.acp.versions-unloaded

  Exits non-zero on any failure."
  (:require [clojure.test :as t :refer [deftest is]]
            [propolis.acp.versions :as versions]
            [propolis.core.errors :as errors]))

(def refusal
  {:propolis/error :acp/unsupported-protocol-version
   :code -32022
   :message "ACP protocol version 2 is not registered; known versions: [1]"
   :data {:requested 2 :supported [1]}})

(deftest version-2-is-unknown-until-its-namespace-is-loaded
  (is (= [1] (versions/known-versions)))
  (doseq [[label answer] {"method-table" (versions/method-table 2)
                          "method-schemas" (versions/method-schemas 2)
                          "type-schemas" (versions/type-schemas 2)
                          "by-name" (versions/by-name 2 "initialize")
                          "method-schema" (versions/method-schema 2 "initialize")
                          "type-schema" (versions/type-schema 2 "SessionId")
                          "agent-capabilities" (versions/agent-capabilities 2 {})
                          "client-capabilities" (versions/client-capabilities 2 {})}]
    (is (= refusal answer) label)
    (is (errors/error? answer) label)))

(deftest a-peer-that-asks-for-2-gets-the-stable-version
  (is (= 1 (versions/negotiate 2)))
  (is (= 1 (versions/negotiate [1] 2))))

(deftest a-set-that-names-version-2-is-a-fault-of-the-setup
  (is (= 1 (versions/negotiate [1 2] 1)) "both texts select a requested version that is supported")
  (doseq [[supported requested] [[[1 2] 0] [[1 2] 2] [[1 2] 65535] [[2] 1] [[2] 2]]]
    (is (= {:propolis/error :jsonrpc/internal-error :code -32603
            :message "ACP protocol version 2 is in `supported`, but not loaded: require propolis.acp.draft.v2"}
           (versions/negotiate supported requested))
        (pr-str supported requested)))
  (is (= -32602 (:code (versions/negotiate [1 2] "1"))) "a malformed request comes first"))

#?(:cljs (defmethod t/report [::t/default :end-run-tests] [m]
           (println (select-keys m [:test :pass :fail :error]))
           (set! (.-exitCode js/process) (if (t/successful? m) 0 1))))

(defn -main [& _]
  #?(:clj (let [{:keys [fail error] :as r} (t/run-tests 'propolis.acp.versions-unloaded)]
            (println (select-keys r [:test :pass :fail :error]))
            (System/exit (if (zero? (+ fail error)) 0 1)))
     :cljs (t/run-tests 'propolis.acp.versions-unloaded)))

#?(:cljs (set! *main-cli-fn* -main))
