(ns propolis.acp.draft.v2-test
  "Version 2 against the published schema.json and meta.json
  (test/golden/acp-upstream/*-v2.edn, written by bin/acp-v2-upstream.sh).

  The oracle is `accepts?`, a small JSON Schema evaluator over the upstream
  definitions; it throws on a keyword it does not know. For every type it
  must agree with the malli schema on generated values and on each of their
  neighbours: a member removed, or set to every value of a pool and to every
  constant upstream names for the type."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.walk :as walk]
            [malli.core :as m]
            [malli.generator :as mg]
            [propolis.acp.draft.v2 :as v2]
            [propolis.acp.v1.methods :as v1-methods]
            [propolis.acp.versions :as versions]
            #?(:clj [clojure.edn :as edn] :cljs [cljs.reader :as edn])
            #?(:cljs ["fs" :as fs])))

(defn- golden [file]
  (let [path (str "test/golden/acp-upstream/" file)]
    (edn/read-string #?(:clj (slurp path) :cljs (.toString (fs/readFileSync path))))))

(def upstream (golden "schema-v2.edn"))
(def upstream-meta (golden "meta-v2.edn"))
(def defs (upstream "$defs"))

;; ---------------------------------------------------------------------------
;; JSON Schema

(defn- ref-name [r] (subs r (count "#/$defs/")))

(defn- has-type? [t x]
  (case t
    "object" (map? x) "array" (vector? x) "string" (string? x) "boolean" (boolean? x)
    "null" (nil? x) "integer" (int? x) "number" (number? x)))

(defn accepts?
  "Does the JSON Schema `s` accept `x`, a decoded value with string keys?"
  [s x]
  (every?
   (fn [[k v]]
     (case k
       "$ref" (accepts? (defs (ref-name v)) x)
       "type" (if (string? v) (has-type? v x) (boolean (some #(has-type? % x) v)))
       "const" (= v x)
       "enum" (boolean (some #{x} v))
       "anyOf" (boolean (some #(accepts? % x) v))
       "oneOf" (= 1 (count (filter #(accepts? % x) v)))
       "allOf" (every? #(accepts? % x) v)
       "not" (not (accepts? v x))
       "if" (or (not (accepts? v x)) (accepts? (s "then") x))
       "then" (contains? s "if")
       "properties" (or (not (map? x)) (every? (fn [[p ps]] (or (not (contains? x p)) (accepts? ps (x p)))) v))
       "required" (or (not (map? x)) (every? #(contains? x %) v))
       "additionalProperties" (or (true? v) (not (map? x))
                                  (every? (fn [[p pv]] (or (contains? (s "properties") p) (accepts? v pv))) x))
       "propertyNames" (or (not (map? x)) (every? #(accepts? v %) (keys x)))
       "items" (or (not (vector? x)) (every? #(accepts? v %) x))
       "minItems" (or (not (vector? x)) (<= v (count x)))
       "minLength" (or (not (string? x)) (<= v (count x)))
       "maxLength" (or (not (string? x)) (>= v (count x)))
       "minimum" (or (not (number? x)) (<= v x))
       "maximum" (or (not (number? x)) (>= v x))
       "unevaluatedProperties" (true? v)
       ("title" "format" "contentEncoding" "default") true
       (or (str/starts-with? k "x-")
           (throw (ex-info "JSON Schema keyword without a rule" {:keyword k})))))
   s))

(defn- shallow
  "The object schemas that describe the members of `s` itself."
  [s]
  (if-let [r (s "$ref")]
    (shallow (defs (ref-name r)))
    (cons s (mapcat shallow (concat (s "anyOf") (s "oneOf") (s "allOf"))))))

(defn members
  "member name -> the constants upstream names for it, for a type."
  [type-name]
  (apply merge-with into
         (for [s (shallow (defs type-name)) [p ps] (s "properties")]
           {p (into #{} (keep #(get % "const")) (shallow ps))})))

;; ---------------------------------------------------------------------------
;; Values

(defn wire
  "Every map key a string, as a JSON writer emits it."
  [x]
  (walk/postwalk (fn [v] (if (map? v) (into {} (map (fn [[k y]] [(if (keyword? k) (subs (str k) 1) k) y])) v) v)) x))

(def pool
  [nil "" "x" (apply str (repeat 256 "k")) 0 1 -1 -32022 65536 0.5 1.5 true false
   [] ["x"] [1] [nil] [{}] {} {:type "x"} {:sessionId "s"} {:requested 1 :supported [2]}
   {:type "text" :text "t"} [{:type "text" :text "t"}]])

(defn neighbours
  "x, and x with one member removed or replaced."
  [type-name x]
  (cons x
        (when (map? x)
          (for [[p consts] (assoc (members type-name) "unknownMember" #{})
                :let [k (keyword p)]
                y (cons (dissoc x k) (map #(assoc x k %) (concat pool consts)))]
            y))))

(def samples "Generated values per variant of a type." #?(:bb 2 :clj 8 :cljs 2))

(defn- variants
  "Every branch of a union, at any depth; a schema without branches is its own."
  [schema]
  (case (when (vector? schema) (first schema))
    :multi (mapcat (comp variants second) (drop 2 schema))
    :or (mapcat variants (rest schema))
    [schema]))

(defn- disagreements
  "Values on which `schema` and the upstream type differ."
  [type-name schema]
  (let [ours (m/validator schema)
        generated (mapcat #(mg/sample % {:size samples :seed 20261222}) (variants schema))]
    (concat (remove #(accepts? (defs type-name) (wire %)) generated)
            (for [x (concat pool (mapcat #(neighbours type-name %) (distinct generated)))
                  :when (not= (ours x) (accepts? (defs type-name) (wire x)))]
              x))))

;; ---------------------------------------------------------------------------

(deftest the-golden-is-the-release-this-namespace-names
  (is (= v2/schema-release (upstream "release")))
  (is (= 2 v2/protocol-version (upstream-meta "version")))
  (is (= 227 (count defs))))

(deftest every-type-is-upstreams
  (is (= (set (keys defs)) (set (keys (versions/type-schemas 2))))))

(deftest every-type-agrees-with-the-published-schema
  (doseq [[n schema] (versions/type-schemas 2)]
    (is (= [] (take 2 (disagreements n schema))) n)))

(defn- entries
  "member name -> the set of its schemas, over every branch of a schema."
  [schema]
  (case (when (vector? schema) (first schema))
    :map (into {} (for [e (rest schema) :when (vector? e)] [(name (first e)) #{(peek e)}]))
    :multi (apply merge-with into (map (comp entries second) (drop 2 schema)))
    :or (apply merge-with into (map entries (rest schema)))
    {}))

(defn- member-ref
  "The one type a member (or its elements) refers to, or nil."
  [ps]
  (let [refs (keep #(get % "$ref") (concat [ps] (ps "allOf") (ps "anyOf") (filter map? [(ps "items") (ps "additionalProperties")])))]
    (when (= 1 (count refs)) (ref-name (first refs)))))

(defn- element [schema]
  (if (#{:maybe :vector :map-of} (when (vector? schema) (first schema))) (element (peek schema)) schema))

(deftest every-member-has-the-type-upstream-gives-it
  (let [types (versions/type-schemas 2)
        checked (atom 0)]
    (doseq [n (keys (dissoc defs "ErrorData"))
            :let [ours (entries (types n))]
            s (shallow (defs n))
            [p ps] (s "properties")
            :let [target (member-ref ps)]
            :when target]
      (swap! checked inc)
      (is (contains? (set (map element (ours p))) (element (types target))) (str n "." p " is a " target)))
    (is (< 200 @checked))))

(deftest the-oracle-sees-a-wrong-schema
  (let [link (versions/type-schema 2 "ResourceLink")
        without (fn [k] (into [:map] (remove #(= k (first %))) (rest link)))]
    (is (= [] (take 1 (disagreements "ResourceLink" link))))
    (is (seq (disagreements "ResourceLink" (without :icons))) "a member left out")
    (is (seq (disagreements "ResourceLink" (without :uri))) "a required member left out")
    (is (seq (disagreements "ResourceLink" (conj (without :uri) [:uri {:optional true} :string]))) "required made optional")
    (is (seq (disagreements "ResourceLink" (conj (without :title) [:title {:optional true} :string]))) "null not accepted")
    (is (seq (disagreements "Role" [:enum "assistant" "user"])) "an open enum closed")))

(deftest every-method-is-upstreams
  (let [table (versions/method-table 2)
        side (fn [s] (into {} (for [[_ row] table :when (= s (:side row))] [(:method row) (:kind row)])))
        kinds (fn [k] (into {} (for [[n m] (get-in upstream ["x-methods" k])]
                                 [n (if (contains? m "notification") :notification :request)])))]
    (is (= (kinds "agent") (side :agent)))
    (is (= (kinds "client") (side :client)))
    (is (= (kinds "protocol") (side :both)))
    (is (= (set (mapcat #(vals (upstream-meta %)) ["agentMethods" "clientMethods" "protocolMethods"]))
           (set (map :method (vals table)))
           (set (keys (versions/method-schemas 2)))))
    (doseq [[_ methods] (upstream "x-methods") [n m] methods]
      (is (= (cond-> {:params (versions/type-schema 2 (ref-name (or (m "request") (m "notification"))))}
               (m "result") (assoc :result (versions/type-schema 2 (ref-name (m "result")))))
             (versions/method-schema 2 n))
          n))
    (testing "a wire name both versions have keeps its keyword"
      (doseq [[n _] (versions/method-schemas 2) :when (v1-methods/by-name n)]
        (is (= (v1-methods/by-name n) (versions/by-name 2 n)) n)))))

(deftest documented-frames
  (is (m/validate (:params (versions/method-schema 2 "initialize"))
                  {:protocolVersion 2 :capabilities {:auth {:terminal {}}}
                   :info {:name "my-client" :title "My Client" :version "1.0.0"}}))
  (is (m/validate (:result (versions/method-schema 2 "initialize"))
                  {:protocolVersion 2
                   :capabilities {:session {:prompt {:image {} :audio {} :embeddedContext {}} :mcp {:stdio {} :http {}}}}
                   :info {:name "my-agent" :title "My Agent" :version "1.0.0"} :authMethods []}))
  (testing "a version 1 initialize is not a version 2 one"
    (is (not (m/validate (:params (versions/method-schema 2 "initialize"))
                         {:protocolVersion 1 :clientCapabilities {} :clientInfo {:name "c" :version "1"}}))))
  (testing "an update of a kind this beta does not name passes through"
    (is (m/validate (:params (versions/method-schema 2 "session/update"))
                    {:sessionId "s" :update {:sessionUpdate "_vendor" :anything 1}}))))

(deftest agent-capabilities-follow-the-handlers
  (let [caps #(versions/agent-capabilities 2 %)
        with (fn [& names] (zipmap names (repeat identity)))
        base (with "session/new" "session/list" "session/resume" "session/close" "session/prompt" "session/cancel")]
    (is (= {} (caps {})))
    (is (= {} (caps nil)))
    (is (= {:session {}} (caps base)))
    (testing "no session capability without the whole baseline"
      (doseq [n (keys base)]
        (is (= {} (caps (merge (dissoc base n) (with "session/delete")))) n)
        (is (= {} (caps (assoc base n nil))) n)))
    (doseq [[n k] {"session/delete" :delete "session/options" :options "session/set_title" :title}]
      (is (= {:session {k {}}} (caps (merge base (with n)))) n)
      (is (= {:session {}} (caps (assoc base n nil))) n))
    (is (= {:auth {:status {}}} (caps (with "auth/status"))))
    (testing "every method the table has: a valid advertisement"
      (let [all (caps (apply with (keys (versions/method-schemas 2))))]
        (is (= {:session {:delete {} :options {} :title {}} :auth {:status {}}} all))
        (is (m/validate (versions/type-schema 2 "AgentCapabilities") all))))))

(deftest client-capabilities-follow-the-handlers
  (is (= {} (versions/client-capabilities 2 {})))
  (is (= {} (versions/client-capabilities 2 {"elicitation/create" nil})))
  (is (= {} (versions/client-capabilities 2 {"session/request_permission" identity})))
  (let [caps (versions/client-capabilities 2 {"elicitation/create" identity})]
    (is (= {:elicitation {:form {}}} caps))
    (is (m/validate (versions/type-schema 2 "ClientCapabilities") caps))))
