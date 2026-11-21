(ns interop.build.a2a-gen
  "Generator: resources/upstream/a2a/a2a.proto -> src/interop/a2a/v1/schema.cljc.

  Run:  clojure -M:gen          (writes the file)
        clojure -M:gen --check  (exit 1 when the committed file is stale)

  The mapping (A2A spec 1.0 sections in brackets):
  - field names: proto snake_case -> camelCase keyword, ProtoJSON lowerCamel [5.5]
  - enums: [:enum \"NAME\" ..] of the value names, never the numbers [5.5]
  - REQUIRED (google.api.field_behavior) -> required key; everything else optional [5.7]
  - REQUIRED repeated -> [:vector {:min 1} ..] (\"MUST contain at least one element\") [5.7]
    except the fields in `required-repeated-may-be-empty` (see its doc)
  - oneof -> [:orn] with one branch per member; a branch requires its member and
    forbids the others ([:not :any]), so exactly one member is present [A.2.1]
  - maps stay open: unrecognized fields SHOULD be ignored [5.7]
  - google.protobuf.Timestamp -> ISO 8601 UTC string with a Z suffix [5.6.1]
  - google.protobuf.Struct -> map; Value -> any JSON value (nil included); bytes -> base64 string

  Everything up to `render` is pure (string in, string out). File IO is the
  clj-only boundary at the bottom."
  (:require [clojure.string :as str]
            [interop.build.proto :as proto]
            #?(:clj [clojure.java.io :as io]))
  #?(:clj (:import (java.security MessageDigest))))

(def proto-path "resources/upstream/a2a/a2a.proto")
(def upstream-path "resources/upstream/a2a/UPSTREAM.edn")
(def out-path "src/interop/a2a/v1/schema.cljc")
(def out-ns 'interop.a2a.v1.schema)

(def required-repeated-may-be-empty
  "REQUIRED repeated fields where an empty array is a legitimate value, so the
  [5.7] at-least-one rule is NOT applied. Each entry is a documented deviation:
  - ListTasksResponse.tasks: a filter that matches nothing must still be a valid
    response (the spec's own nextPageToken note [3.1.4] describes the last page);
    rejecting [] would make every empty listing non-conformant."
  #{["ListTasksResponse" "tasks"]})

;; ---------------------------------------------------------------------------
;; Pure mapping

(defn camel [snake]
  (let [[h & t] (str/split snake #"_")]
    (apply str h (map str/capitalize t))))

(defn- qkw [package nm] (keyword package nm))

(def well-known
  {"google.protobuf.Struct"    :google.protobuf/Struct
   "google.protobuf.Value"     :google.protobuf/Value
   "google.protobuf.Timestamp" :google.protobuf/Timestamp
   "google.protobuf.Empty"     :google.protobuf/Empty})

(def well-known-schemas
  [[:google.protobuf/Struct [:map-of [:or :string :keyword] :any]]
   [:google.protobuf/Value :any]
   [:google.protobuf/Timestamp [:re "^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d{1,9})?Z$"]]
   [:google.protobuf/Empty [:map]]])

(def scalars
  {"string" :string
   "bool"   :boolean
   "bytes"  [:re "^[A-Za-z0-9+/_-]*={0,2}$"]
   "int32"  [:int {:min -2147483648 :max 2147483647}]})

(defn- type-schema [ctx t]
  (or (scalars t)
      (well-known t)
      (when (contains? (:local ctx) t) (qkw (:package ctx) t))
      (throw (ex-info (str "a2a-gen: unknown proto type " t) {:type t}))))

(defn- required? [field]
  (some (fn [[k v]] (and (= k "(google.api.field_behavior)") (= v "REQUIRED"))) (:options field)))

(defn- field-schema [ctx msg field]
  (let [t (:type field)]
    (cond
      (map? t)
      (let [[k v] (:map t)]
        (when-not (= k "string") (throw (ex-info "a2a-gen: only map<string,_> is supported" {:field field})))
        [:map-of [:or :string :keyword] (type-schema ctx v)])

      (= :repeated (:label field))
      (if (and (required? field)
               (not (required-repeated-may-be-empty [(:name msg) (:name field)])))
        [:vector {:min 1} (type-schema ctx t)]
        [:vector (type-schema ctx t)])

      :else (type-schema ctx t))))

(defn- entry [ctx msg field & {:keys [force-optional?]}]
  (let [k (keyword (camel (:name field)))
        s (field-schema ctx msg field)]
    (if (and (required? field) (not force-optional?))
      [k s]
      [k {:optional true} s])))

(defn- props [doc] (if doc {:description doc} {}))

(defn message-schema [ctx msg]
  (let [plain (remove :oneof (:fields msg))
        base  (mapv #(entry ctx msg %) plain)]
    (if (empty? (:oneofs msg))
      (into [:map (props (:doc msg))] base)
      (let [members (filter :oneof (:fields msg))]
        (when (> (count (:oneofs msg)) 1)
          (throw (ex-info "a2a-gen: more than one oneof per message is outside the subset" {:msg (:name msg)})))
        (into [:orn (props (:doc msg))]
              (for [m members]
                [(keyword (camel (:name m)))
                 (into [:map]
                       (concat
                        [[(keyword (camel (:name m))) (field-schema ctx msg m)]]
                        (for [o members :when (not= o m)]
                          [(keyword (camel (:name o))) {:optional true} [:not :any]])
                        base))]))))))

(defn enum-schema [e]
  (into [:enum (props (:doc e))] (map :name (:values e))))

(defn- http-binding [opts]
  (let [verb (some (fn [[k v]] (when (#{"get" "post" "put" "delete" "patch"} k) [k v])) opts)
        body (some (fn [[k v]] (when (= k "body") v)) opts)]
    (cond-> {:verb (keyword (first verb)) :path (second verb)}
      body (assoc :body body))))

(defn rpc-data [ctx rpc]
  (let [http   (some (fn [[k v]] (when (= k "(google.api.http)") v)) (:options rpc))
        sig    (some (fn [[k v]] (when (= k "(google.api.method_signature)") v)) (:options rpc))
        extra  (keep (fn [[k v]] (when (= k "additional_bindings") v)) http)]
    (cond-> {:name       (:name rpc)
             :request    (type-schema ctx (:request rpc))
             :response   (type-schema ctx (:response rpc))
             :streaming? (:server-streaming? rpc)
             :http       (into [(http-binding http)] (map http-binding extra))}
      (:client-streaming? rpc) (assoc :client-streaming? true)
      sig (assoc :method-signature sig)
      (:doc rpc) (assoc :doc (:doc rpc)))))

(defn model
  "proto AST -> {:registry [[k schema] ..] :enums [[name [values]] ..] :service {..}}"
  [ast]
  (let [pkg (:package ast)
        ctx {:package pkg
             :local (into #{} (map :name) (concat (:enums ast) (:messages ast)))}
        [svc & more] (:services ast)]
    (when more (throw (ex-info "a2a-gen: expected exactly one service" {})))
    {:package  pkg
     :registry (vec (concat well-known-schemas
                            (for [e (:enums ast)] [(qkw pkg (:name e)) (enum-schema e)])
                            (for [m (:messages ast)] [(qkw pkg (:name m)) (message-schema ctx m)])))
     :enums    (vec (for [e (:enums ast)] [(qkw pkg (:name e)) (mapv :name (:values e))]))
     :service  {:name (:name svc) :rpcs (mapv #(rpc-data ctx %) (:rpcs svc))}}))

;; ---------------------------------------------------------------------------
;; Pure rendering (stable text: the drift check compares it byte for byte)

(defn- indent [n] (apply str (repeat n " ")))

(defn- render-schema [s col]
  (if (and (vector? s) (#{:map :orn} (first s)) (> (count s) 2))
    (let [[tag & kids] s
          [p kids] (if (map? (first kids)) [(first kids) (rest kids)] [nil kids])
          inner (+ col 1)]
      (str "[" (pr-str tag)
           (when (seq p) (str " " (pr-str p)))
           (apply str
                  (for [k kids]
                    (str "\n" (indent inner)
                         (if (and (vector? k) (= :orn tag))
                           (let [[bk bs] k] (str "[" (pr-str bk) " " (render-schema bs (+ inner 1 (count (pr-str bk)) 1)) "]"))
                           (pr-str k)))))
           "]"))
    (pr-str s)))

(defn render
  "model + upstream metadata + proto sha256 -> generated source text."
  [{:keys [registry enums service package]} upstream proto-sha]
  (str
   ";; GENERATED by interop.build.a2a-gen from resources/upstream/a2a/a2a.proto. DO NOT EDIT.\n"
   ";; Regenerate: clojure -M:gen   Drift check: clojure -M:test (interop.a2a.v1.drift-test)\n"
   ";; Upstream: A2A " (:spec-version upstream) " tag " (:tag upstream) " commit " (:commit upstream) "\n"
   ";; Vendored proto sha256 (whole file): " proto-sha "\n"
   ";; Derived from a2a.proto, Copyright The A2A Project Authors, Apache-2.0. See NOTICE.\n"
   "(ns " out-ns "\n"
   "  \"A2A " (:spec-version upstream) " wire schemas as malli data, package " package ".\n"
   "  Pure data: no malli require. Use interop.a2a.v1.validate to build schemas.\")\n\n"
   "(def upstream\n  " (pr-str (assoc (select-keys upstream [:spec :spec-version :tag :commit :url :sha256])
                                    :package package :vendored-sha256 proto-sha)) ")\n\n"
   "(def registry\n  \"Malli registry: qualified proto name -> schema.\"\n  {"
   (str/join "\n   "
             (for [[k s] registry]
               (str (pr-str k) "\n   " (render-schema s 3))))
   "})\n\n"
   "(def enums\n  \"Closed enum sets, value names in proto declaration order.\"\n  {"
   (str/join "\n   " (for [[k vs] enums] (str (pr-str k) " " (pr-str vs))))
   "})\n\n"
   "(def service\n  \"The A2AService rpcs in proto order, with their google.api.http bindings.\"\n  {:name " (pr-str (:name service)) "\n   :rpcs ["
   (str/join "\n          " (map pr-str (:rpcs service)))
   "]})\n"))

(defn generate
  "Pure: proto text + upstream map + sha -> generated source text."
  [proto-text upstream proto-sha]
  (render (model (proto/parse proto-text)) upstream proto-sha))

;; ---------------------------------------------------------------------------
;; Boundary (clj only)

#?(:clj
   (defn sha256-hex [^String s]
     (let [d (.digest (MessageDigest/getInstance "SHA-256") (.getBytes s "UTF-8"))]
       (apply str (map #(format "%02x" (bit-and % 0xff)) d)))))

#?(:clj
   (defn generate-from-disk
     "Reads the vendored proto + UPSTREAM.edn from `root` and returns the text."
     ([] (generate-from-disk "."))
     ([root]
      (let [proto-text (slurp (io/file root proto-path))
            upstream   (read-string (slurp (io/file root upstream-path)))]
        (generate proto-text upstream (sha256-hex proto-text))))))

#?(:clj
   (defn -main [& args]
     (let [text (generate-from-disk)
           f    (io/file out-path)]
       (if (= "--check" (first args))
         (if (and (.exists f) (= text (slurp f)))
           (println "a2a-gen: up to date")
           (do (println "a2a-gen: DRIFT," out-path "differs from a regeneration") (System/exit 1)))
         (do (io/make-parents f)
             (spit f text)
             (println "a2a-gen: wrote" out-path (count text) "chars"))))))
