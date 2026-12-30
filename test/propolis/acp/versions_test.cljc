(ns propolis.acp.versions-test
  "The dispatch on the protocol version: no version is version 1 and the same
  values as propolis.acp.v1.*; a version that is not registered is refused by
  every function; the agreement of initialize. versions_unloaded.cljc holds
  what a process without the version-2 namespace sees."
  (:require #?(:clj [clojure.java.shell :as shell])
            [clojure.test :refer [deftest is testing]]
            [propolis.acp.draft.v2]
            [propolis.acp.v1.methods :as v1-methods]
            [propolis.acp.v1.ports :as acp]
            [propolis.acp.v1.schema :as v1]
            [propolis.acp.versions :as versions]
            [propolis.capability :as capability]
            [propolis.core.errors :as errors]))

(def agent-impls
  [{} nil
   (reify acp/IAcpSessionCatalog)
   (reify acp/IAcpSessionRestore)
   (reify acp/IAcpSessionCatalog acp/IAcpSessionRestore)
   (reify acp/IAcpSessionOptions acp/IAcpSessionTitler)
   (reify acp/IAcpAuthStatus)])

(def client-impls
  [{} nil
   (reify acp/IAcpFileSystem)
   (reify acp/IAcpTerminals)
   (reify acp/IAcpElicitor)
   (reify acp/IAcpFileSystem acp/IAcpTerminals)
   (reify acp/IAcpFileSystem acp/IAcpElicitor)
   (reify acp/IAcpTerminals acp/IAcpElicitor)
   (reify acp/IAcpFileSystem acp/IAcpTerminals acp/IAcpElicitor)])

(def wire-names
  (concat (map :method (vals v1-methods/methods))
          (keys (versions/method-schemas 2))
          ["no/such_method" "" nil]))

(deftest no-version-is-version-1
  (is (= 1 versions/stable-version v1-methods/protocol-version))
  (doseq [table [(versions/method-table) (versions/method-table 1)]]
    (is (identical? v1-methods/methods table)))
  (doseq [table [(versions/method-schemas) (versions/method-schemas 1)]]
    (is (identical? v1/method-schemas table)))
  (is (= (versions/type-schemas) (versions/type-schemas 1)))
  (doseq [n wire-names]
    (is (= (v1-methods/by-name n) (versions/by-name n) (versions/by-name 1 n)) (pr-str n))
    (is (= (v1/method-schemas n) (versions/method-schema n) (versions/method-schema 1 n)) (pr-str n)))
  (doseq [n (concat (keys (versions/type-schemas)) ["NoSuchType" nil])]
    (is (= (get (versions/type-schemas) n) (versions/type-schema n) (versions/type-schema 1 n)) (pr-str n)))
  (doseq [impl agent-impls]
    (is (= (capability/acp-agent-capabilities impl)
           (versions/agent-capabilities impl) (versions/agent-capabilities 1 impl))))
  (doseq [impl client-impls]
    (is (= (capability/acp-client-capabilities impl)
           (versions/client-capabilities impl) (versions/client-capabilities 1 impl))))
  (doseq [requested [0 1 2 3 65535 -1 nil "1"]]
    (is (= (versions/negotiate requested) (versions/negotiate [1] requested)) (pr-str requested))))

#?(:clj
   (deftest version-1-lists-every-type-of-the-v1-namespace
     (let [helpers #{"JsonKey" "Json" "Meta" "JsonObject" "Present" "EmptyResponse" "NameValue"
                     "OpenSessionUpdate" "OpenSessionNotification"}
           ours (into {} (for [[s v] (ns-publics 'propolis.acp.v1.schema)
                               :let [n (str s)]
                               :when (and (re-find #"^[A-Z]" n) (not (helpers n)))]
                           [(if (= "ErrorObject" n) "Error" n) @v]))]
       (is (= (sort (keys ours)) (sort (keys (versions/type-schemas)))))
       (doseq [[n schema] ours]
         (is (identical? schema (versions/type-schema n)) n)))))

(deftest an-unregistered-version-is-refused
  (is (= [1 2] (versions/known-versions)))
  (doseq [version [0 3 65535 -1 "1" :default nil 1.5]
          [label answer] {"method-table" (versions/method-table version)
                          "method-schemas" (versions/method-schemas version)
                          "type-schemas" (versions/type-schemas version)
                          "by-name" (versions/by-name version "initialize")
                          "method-schema" (versions/method-schema version "initialize")
                          "type-schema" (versions/type-schema version "ContentBlock")
                          "agent-capabilities" (versions/agent-capabilities version {})
                          "client-capabilities" (versions/client-capabilities version {})
                          "negotiate" (versions/negotiate [1 version] 1)}]
    (is (errors/error? answer) (str label " " (pr-str version)))
    (is (= {:requested version :supported [1 2]} (:data answer)) (str label " " (pr-str version)))
    (is (= -32022 (:code answer)))))

(deftest version-1-agreement
  (testing "the requested version when supported, otherwise the latest"
    (is (= 1 (versions/negotiate 1)))
    (is (= 1 (versions/negotiate 2)))
    (is (= 1 (versions/negotiate 0)))))

(deftest version-2-agreement
  (testing "the highest supported version at or below the requested one"
    (doseq [supported [[1 2] [2 1] '(2 1 2) #{1 2}]]
      (is (= 1 (versions/negotiate supported 1)))
      (is (= 2 (versions/negotiate supported 2)))
      (is (= 2 (versions/negotiate supported 65535)))))
  (testing "none at or below it: -32022, and never a higher version"
    (is (= {:propolis/error :acp/unsupported-protocol-version :code -32022
            :message "Unsupported protocol version" :data {:requested 1 :supported [2]}}
           (versions/negotiate [2] 1)))
    (is (= {:requested 0 :supported [1 2]} (:data (versions/negotiate [2 1] 0))))
    (is (= {:requested 2 :supported []} (:data (versions/negotiate [] 2))))))

(deftest a-malformed-version-is-invalid-params
  (doseq [supported [[1] [2] [1 2]]
          requested [nil "2" -1 65536 1.5 :two]]
    (is (= -32602 (:code (versions/negotiate supported requested))) (pr-str supported requested))))

#?(:bb nil
   :clj
   (deftest without-the-draft-namespace
     (let [{:keys [exit out err]} (shell/sh (str (System/getProperty "java.home") "/bin/java") "-Xmx512m" "-cp" (System/getProperty "java.class.path")
                                            "clojure.main" "-m" "propolis.acp.versions-unloaded")]
       (is (zero? exit) (str out err))
       (is (re-find #"\{:test 2, :pass 21, :fail 0, :error 0\}" out) out))))
