(ns propolis.portable-gate
  "The checks that must also hold on ClojureScript (Node): golden files written
  by the JVM suite, the conformance cases, the ACP v1 methods and the MCP
  status and cursor rules. bin/cljs-gate.sh compiles and runs it."
  (:require #?(:cljs [cljs.reader :as reader] :clj [clojure.edn :as reader])
            #?(:cljs [cljs.test :refer [deftest is run-tests]]
               :clj [clojure.test :refer [deftest is]])
            [malli.core :as m]
            [propolis.acp.v1.methods :as methods]
            [propolis.acp.v1.ports :as acp]
            [propolis.acp.v1.schema :as as]
            [propolis.capability :as cap]
            [propolis.conformance.cases :as cases]
            [propolis.core.errors :as errors]
            [propolis.core.jsonrpc :as rpc]
            [propolis.mcp.http :as http]
            [propolis.mcp.requests :as q]
            [propolis.mcp.results :as r]
            [propolis.mcp.revisions :as rev]
            [propolis.mcp.schema :as s]
            [propolis.skills.frontmatter :as fm]))

#?(:cljs (def fs (js/require "fs")))

(defn golden [n]
  (let [p (str "test/golden/mcp/" n ".edn")]
    (reader/read-string #?(:cljs (.readFileSync fs p "utf8") :clj (slurp p)))))

(def info {:name "ExampleClient" :version "1.0.0"})
(def caps {:roots {:listChanged true}})
(def resource {:uri "file:///a.txt" :name "a.txt" :mimeType "text/plain"})

(deftest conformance-cases
  (is (pos? (count cases/cases)))
  (is (= {:pass (count cases/cases) :fail 0 :failures []} (cases/run-all))))

(deftest list-resources-result
  (let [g (golden "list-resources-result")]
    (is (= (* 3 (count rev/ordered)) (count g)))
    (doseq [v rev/ordered
            [l o] {"plain" {}
                   "cursor" {:next-cursor "c2"}
                   "cached" {:ttl-ms 60000 :cache-scope "public"}}]
      (let [out (r/list-resources-result v [resource] o)]
        (is (= (g (str v " " l)) out))
        (is (m/validate (s/schema-for :list-resources-result v) out))))))

(deftest call-tool-request
  (let [g (golden "requests")]
    (is (= (* 4 (count rev/ordered)) (count g)))
    (doseq [v rev/ordered
            [l [a o]] {"args" [{:a 1} {}]
                       "no args" [nil {}]
                       "info+caps" [{:a 1} {:client-info info :capabilities caps}]
                       "retry" [{:a 1} {:input-responses {:r1 {:action "accept"}}
                                        :request-state "s1"}]}]
      (let [out (q/call-tool-request 7 v "t" a o)]
        (is (= (g (str v " " l)) out))
        (is (m/validate rpc/Request out))
        (is (m/validate (s/schema-for :call-tool-request-params v) (:params out)))))))

(deftest header-rules
  (let [g (golden "http")]
    (is (= (* 3 (count rev/ordered)) (count g)))
    (doseq [v rev/ordered
            [l h] {"absent" nil "match" v "other" "1900-01-01"}]
      (is (= (g (str v " " l)) (http/protocol-header-problem v h))))))

(deftest error-status
  (let [v "2026-07-28"
        ok (q/list-tools-request 1 v)
        st #(http/error-status v %1 (errors/error %2))]
    (is (= [404 400 400 400 nil 400]
           [(st ok :jsonrpc/method-not-found)
            (st ok :mcp/header-mismatch)
            (st ok :mcp/missing-required-client-capability)
            (st ok :mcp/unsupported-protocol-version)
            (st ok :jsonrpc/invalid-params)
            (st (dissoc ok :params) :jsonrpc/invalid-params)]))
    (is (nil? (http/error-status "2025-11-25" ok (errors/error :jsonrpc/method-not-found))))))

(deftest an-empty-cursor-is-a-cursor
  (doseq [v rev/ordered]
    (is (= "" (get-in (q/list-tools-request 1 v {:cursor ""}) [:params :cursor])))
    (is (= "" (:nextCursor (r/list-tools-result v [] {:next-cursor ""}))))))

(deftest acp-session-options-title-and-auth-status
  (doseq [method ["session/options" "session/set_title" "auth/status" "auth/status_update"]]
    (is (contains? methods/by-name method) method)
    (is (contains? as/method-schemas method) method))
  (is (m/validate as/AuthStatusResponse
                  {:state "authenticated" :accounts [{:label "a" :active true}]}))
  (is (not (m/validate as/AuthStatusResponse {})))
  (is (m/validate as/SetSessionTitleResponse {:title "t"}))
  (is (not (m/validate as/SetSessionTitleRequest {:sessionId "s"})))
  (is (m/validate as/SessionOptionsRequest {:cwd "/"}))
  (let [i (reify
            acp/IAcpSessionOptions (session-options [_ _] {})
            acp/IAcpSessionTitler (set-title [_ _] {})
            acp/IAcpAuthStatus (auth-status [_ _] {}))]
    (is (= {:loadSession false
            :sessionCapabilities {:options {} :title {}}
            :auth {:status {}}}
           (cap/acp-agent-capabilities i)))))

(deftest skill-frontmatter-numbers-and-escapes
  (is (= {"a" 16 "b" 8 "c" -7 "d" 1.5 "e" "\u00e9"}
         (fm/parse-yaml "a: 0x10\nb: 0o10\nc: -7\nd: 1.5\ne: \"\\u00e9\"")))
  ;; 2^53 - 1 is the last integer ClojureScript holds exactly.
  (is (= {"a" 9007199254740991 "b" 9007199254740991}
         (fm/parse-yaml "a: 0x1fffffffffffff\nb: 0o377777777777777777")))
  (doseq [text (into ["99999999999999999999" "0xffffffffffffffffffff"
                      "0o7777777777777777777777777" "\"\\ud800\"" "\"\\udfff\""]
                     #?(:cljs ["9007199254740992" "0x20000000000000" "0o400000000000000000"]
                        :clj []))]
    (let [e (try (fm/parse-yaml (str "a: " text))
                 nil
                 (catch #?(:clj Exception :cljs :default) e e))]
      (is (= {:line 2} (ex-data e)) text))))

#?(:cljs
   (defmethod cljs.test/report [:cljs.test/default :end-run-tests] [r]
     (when-not (cljs.test/successful? r) (set! (.-exitCode js/process) 1))))

#?(:cljs (run-tests))
