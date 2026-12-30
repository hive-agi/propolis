(ns propolis.authorization-test
  "MCP authorization: the metadata location, the Bearer challenge round trip
  and the claims decision. The property at the centre: a token is accepted
  only when every demand of the policy holds, so breaking any one refuses it."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [malli.core :as m]
            [propolis.mcp.authorization :as a]))

(def resource "https://mcp.example.com/mcp")
(def issuer "https://auth.example.com/realms/hive")
(def now 1000000)

(def policy {:issuer issuer :resource resource :scopes ["hive:mcp"]
             :roles ["operator"] :roles-path [:realm_access :roles]
             :claims {:typ "Bearer"}})

(def good {:iss issuer :aud ["account" resource] :exp (+ now 60) :sub "user-1" :typ "Bearer"
           :scope "openid hive:mcp" :realm_access {:roles ["customer" "operator"]}})

;; ---------------------------------------------------------------------------
;; Metadata

(deftest metadata-location
  (doseq [[in out] {"https://h/mcp"         "https://h/.well-known/oauth-protected-resource/mcp"
                    "https://h"             "https://h/.well-known/oauth-protected-resource"
                    "https://h/"            "https://h/.well-known/oauth-protected-resource"
                    "https://h:8443/a/mcp"  "https://h:8443/.well-known/oauth-protected-resource/a/mcp"
                    "https://h/mcp?x=1"     "https://h/.well-known/oauth-protected-resource/mcp?x=1"
                    "h/mcp"                 nil
                    "https://h/mcp#frag"    nil
                    nil                     nil}]
    (is (= out (a/metadata-url in)) (str in)))
  (is (= "/.well-known/oauth-protected-resource/mcp" (a/metadata-path resource)))
  (is (= "/.well-known/oauth-protected-resource/mcp" (a/metadata-path "https://h/mcp?x=1"))))

(deftest a-resource-without-a-path-has-a-metadata-path
  (is (= [a/well-known-segment a/well-known-segment a/well-known-segment]
         (map a/metadata-path ["https://h" "https://h/" "https://h:8443"]))))

(deftest metadata-document
  (let [doc (a/protected-resource-metadata {:resource resource :authorization-servers [issuer] :scopes ["hive:mcp"]})]
    (is (m/validate a/ProtectedResourceMetadata doc))
    (is (= {:resource resource :authorization_servers [issuer]
            :bearer_methods_supported ["header"] :scopes_supported ["hive:mcp"]} doc))
    (is (a/metadata-for? resource doc))
    (is (not (a/metadata-for? "https://mcp.example.com/mcp/" doc)) "exact comparison, no normalisation")
    (is (not (a/metadata-for? nil {})))
    (is (not (m/validate a/ProtectedResourceMetadata (assoc doc :authorization_servers []))))))

(deftest a-resource-uri-is-judged-in-linear-time
  (testing "the language"
    (is (every? (partial m/validate a/ResourceUri)
                ["https://h" "https://h/" "http://h?x=1" "https://h:8443/a/mcp" "https://h/mcp?x=1" resource]))
    (is (not-any? (partial m/validate a/ResourceUri)
                  ["https://h/a b" "https://h/#f" "ftp://h" "https://" "https:///x" "//h/x" nil])))
  (testing "200,000 characters of host and a fragment: hours when quadratic"
    (let [hostile (str "https://" (str/join (repeat 200000 "a")) "#")
          answer  (future [(m/validate a/ResourceUri hostile) (a/metadata-url hostile) (a/metadata-path hostile)])]
      (is (= [false nil nil] (deref answer 10000 :too-slow)))
      (future-cancel answer))))

;; ---------------------------------------------------------------------------
;; Challenge

(deftest the-specification-example-parses
  (is (= {:resource-metadata "https://mcp.example.com/.well-known/oauth-protected-resource" :scope ["files:read"]}
         (a/parse-challenge "Bearer resource_metadata=\"https://mcp.example.com/.well-known/oauth-protected-resource\",\n                         scope=\"files:read\"")))
  (is (= {:error "insufficient_scope" :scope ["files:write"]
          :resource-metadata "https://mcp.example.com/.well-known/oauth-protected-resource"
          :error-description "File write permission required for this operation"}
         (a/parse-challenge "Bearer error=\"insufficient_scope\", scope=\"files:write\", resource_metadata=\"https://mcp.example.com/.well-known/oauth-protected-resource\", error_description=\"File write permission required for this operation\""))))

(deftest parsing-edges
  (is (= {} (a/parse-challenge "Bearer")))
  (is (nil? (a/parse-challenge "Basic realm=\"x\"")))
  (is (nil? (a/parse-challenge nil)))
  (is (nil? (a/parse-challenge "Basic realm=\"a, bearer realm=x\"")) "inside a quoted string is not a challenge")
  (is (nil? (a/parse-challenge "Forbearer realm=x")))
  (testing "a very long value parses and does not exhaust the stack"
    (let [long-text (str/join (repeat 20000 "a\\\" "))]
      (is (= long-text (:realm (a/parse-challenge (a/challenge {:realm long-text})))))
      (is (nil? (a/parse-challenge (str "Basic realm=\"" (str/join (repeat 20000 "ab,")) "\""))))))
  (is (= {:realm "a, b"} (a/parse-challenge "Basic realm=\"x\", bearer realm=\"a, b\"")))
  (is (= {:realm "x"} (a/parse-challenge "Bearer realm=x, error=\"made_up\", vendor=\"1\""))))

(def gen-text
  "Printable ASCII, quotes and backslashes included; never empty."
  (gen/fmap str/join (gen/vector (gen/fmap char (gen/choose 0x20 0x7E)) 1 20)))

(def gen-challenge
  (gen/let [full (gen/hash-map :realm gen-text
                               :error (gen/elements ["invalid_request" "invalid_token" "insufficient_scope"])
                               :error-description gen-text
                               :scope (gen/vector (gen/elements ["hive:mcp" "files:read" "a" "x.y-z/1"]) 1 4)
                               :resource-metadata gen-text)
            ks   (gen/set (gen/elements [:realm :error :error-description :scope :resource-metadata]))]
    (select-keys full ks)))

(defspec challenge-round-trips 200
  (prop/for-all [c gen-challenge]
    (= c (a/parse-challenge (a/challenge c)))))

(defspec a-challenge-is-always-one-header-line 200
  (prop/for-all [s gen/string]
    (not (re-find #"[\r\n]" (a/challenge {:realm s :error-description s})))))

(deftest bearer-tokens
  (is (= "abc.def-_~+/==" (a/bearer-token "Bearer abc.def-_~+/==")))
  (is (= ["abc" "abc" "abc"] (map a/bearer-token ["bearer abc" "BEARER abc" "bEaReR   abc"])))
  (is (every? nil? (map a/bearer-token [nil "" "Bearer" "Bearer " "Basic abc" "Token a" "Bearer a b" "Bearer a,b"
                                        "Bearer a, Bearer b" "Bearer a;b" " Bearer a" "Bearer\ta" "Bearer a\nb"
                                        "Bearer a\n" "xBearer a"]))))

(deftest every-regex-loads-in-javascript
  (testing "ClojureScript emits a literal unchanged, and Node 22 refuses an inline flag group"
    (is (not (re-find #"\(\?[a-zA-Z]" (slurp "src/propolis/mcp/authorization.cljc"))))))

;; ---------------------------------------------------------------------------
;; Decision

(deftest a-good-token-is-allowed
  (is (= {:allowed? true :subject "user-1" :scopes #{"openid" "hive:mcp"}} (a/decide policy good now)))
  (is (:allowed? (a/decide policy (assoc good :aud resource) now)) "aud may be one string"))

(def breakages
  "Each one breaks exactly one demand of `policy`."
  {:wrong-issuer   [401 #(assoc % :iss (str issuer "/"))]
   :wrong-audience [401 #(assoc % :aud ["account"])]
   :no-expiry      [401 #(dissoc % :exp)]
   :expired        [401 #(assoc % :exp now)]
   :not-yet-valid  [401 #(assoc % :nbf (inc now))]
   :no-subject     [401 #(assoc % :sub " ")]
   :wrong-claim    [401 #(assoc % :typ "ID")]
   :missing-scope  [403 #(assoc % :scope "openid hive:mcp2")]
   :missing-role   [403 #(assoc % :realm_access {:roles ["customer"]})]})

(deftest every-single-breakage-refuses
  (doseq [[reason [status break]] breakages
          :let [d (a/decide policy (break good) now)]]
    (is (= [false status reason] ((juxt :allowed? :status :reason) d)))
    (is (m/validate a/Decision d))))

(deftest no-token-names-no-error-code
  (is (= a/no-token (a/decide policy nil now)))
  (is (= (str "Bearer scope=\"hive:mcp\", resource_metadata=\"" (a/metadata-url resource) "\"")
         (a/refusal-challenge resource ["hive:mcp"] a/no-token))))

(deftest a-missing-role-is-not-disclosed
  (let [h (a/refusal-challenge resource ["hive:mcp"] (a/decide policy (assoc good :realm_access {}) now))]
    (is (str/includes? h "insufficient_scope"))
    (is (not (str/includes? h "operator")))))

(deftest leeway-covers-clock-skew-both-ways
  (let [p (assoc policy :leeway-s 30)]
    (is (:allowed? (a/decide p (assoc good :exp (- now 29)) now)))
    (is (= :expired (:reason (a/decide p (assoc good :exp (- now 30)) now))))
    (is (:allowed? (a/decide p (assoc good :nbf (+ now 30)) now)))
    (is (= :not-yet-valid (:reason (a/decide p (assoc good :nbf (+ now 31)) now))))))

(deftest a-time-that-is-no-instant-refuses-and-never-throws
  (doseq [p [policy (assoc policy :leeway-s 30)]]
    (doseq [exp [Long/MAX_VALUE 99999999999999999999999999 1e26 ##Inf ##NaN "1000060" nil]]
      (is (= [401 :no-expiry] ((juxt :status :reason) (a/decide p (assoc good :exp exp) now))) (pr-str exp)))
    (doseq [exp [Long/MIN_VALUE ##-Inf]]
      (is (= 401 (:status (a/decide p (assoc good :exp exp) now))) (pr-str exp)))
    (doseq [nbf ["0" Long/MIN_VALUE Long/MAX_VALUE ##Inf ##-Inf ##NaN]]
      (is (= [401 :not-yet-valid] ((juxt :status :reason) (a/decide p (assoc good :nbf nbf) now))) (pr-str nbf))))
  (testing "a fraction of a second is an instant"
    (is (:allowed? (a/decide policy (assoc good :exp (+ now 0.5) :nbf (- now 0.5)) now)))
    (is (= :expired (:reason (a/decide policy (assoc good :exp (- now 0.5)) now)))))
  (testing "claims that are no map"
    (is (= [401 :malformed-claims] ((juxt :status :reason) (a/decide policy [1 2 3] now))))))

(deftest every-scope-and-every-role-is-demanded
  (let [p    (assoc policy :scopes ["a" "b"] :roles ["operator" "admin"])
        both (assoc good :scope "a b" :realm_access {:roles ["admin" "operator"]})]
    (is (:allowed? (a/decide p both now)))
    (is (= [:missing-scope :missing-scope] (map #(:reason (a/decide p (assoc both :scope %) now)) ["a" "b"])))
    (is (= [:missing-role :missing-role]
           (map #(:reason (a/decide p (assoc both :realm_access {:roles [%]}) now)) ["admin" "operator"])))))

(deftest a-policy-that-is-not-valid-lets-nobody-in
  (is (m/validate a/Policy policy))
  (doseq [[what p claims]
          [["demands nothing"        {:issuer issuer :resource resource} good]
           ["demands empty lists"    {:issuer issuer :resource resource :scopes [] :roles []} good]
           ["a misspelled key"       {:issuer issuer :resource resource :scope ["hive:mcp"]} (dissoc good :scope)]
           ["no issuer"              (dissoc policy :issuer) (dissoc good :iss)]
           ["no resource"            (dissoc policy :resource) good]
           ["roles without a path"   (dissoc policy :roles-path) good]
           ["no number as leeway"    (assoc policy :leeway-s nil) good]
           ["no policy"              nil good]
           ["not a map"              [1 2 3] good]
           ["no policy and no token" nil nil]]
          :let [d (a/decide p claims now)]]
    (testing what
      (is (not (m/validate a/Policy p)))
      (is (= {:allowed? false :status 403 :reason :invalid-policy} d))
      (is (m/validate a/Decision d))))
  (testing "one demand is enough"
    (is (:allowed? (a/decide (dissoc policy :scopes) good now)))
    (is (:allowed? (a/decide (dissoc policy :roles :roles-path) good now)))))

(defspec any-set-of-breakages-refuses 200
  (prop/for-all [ks (gen/not-empty (gen/set (gen/elements (vec (keys breakages)))))]
    (false? (:allowed? (a/decide policy (reduce (fn [c k] ((second (breakages k)) c)) good ks) now)))))

(defspec junk-claims-never-throw-and-never-pass 300
  (prop/for-all [claims (gen/map (gen/elements [:iss :aud :exp :nbf :sub :scope :realm_access]) gen/any-equatable)]
    (let [d (a/decide policy claims now)]
      (and (false? (:allowed? d)) (m/validate a/Decision d)))))
