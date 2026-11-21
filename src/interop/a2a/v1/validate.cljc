(ns interop.a2a.v1.validate
  "malli entry points over the generated registry. Schemas are referenced by
  their proto name, e.g. (validate :lf.a2a.v1/Task x) or (validate :Task x)."
  (:require [malli.core :as m]
            [malli.error :as me]
            [malli.registry :as mr]
            [interop.a2a.v1.schema :as schema]))

(def registry
  (mr/composite-registry (m/default-schemas) schema/registry))

(def options {:registry registry})

(defn qualify
  "Accept :Task or :lf.a2a.v1/Task."
  [k]
  (if (and (keyword? k) (nil? (namespace k))) (keyword "lf.a2a.v1" (name k)) k))

(defn schema [k] (m/schema (qualify k) options))

(def ^:private validators (atom {}))

(defn validator [k]
  (let [k (qualify k)]
    (or (get @validators k)
        (let [v (m/validator k options)] (swap! validators assoc k v) v))))

(defn valid? [k x] ((validator k) x))

(defn explain
  "nil when valid, else malli humanized errors."
  [k x]
  (some-> (m/explain (qualify k) x options) me/humanize))
