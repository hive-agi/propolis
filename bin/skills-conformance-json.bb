#!/usr/bin/env bb
;; Regenerates resources/propolis/skills/conformance.json from
;; conformance.edn (the source of truth), for runtimes without an EDN reader
;; (the Go CLI). Keywords become strings: :name/too-long -> "name/too-long".
;; propolis.skills-json-test fails when the two differ.
;;
;;   bb bin/skills-conformance-json.bb
(require '[cheshire.core :as json]
         '[clojure.edn :as edn]
         '[clojure.walk :as walk])

(let [data (edn/read-string (slurp "resources/propolis/skills/conformance.edn"))
      jsonable (walk/postwalk #(if (keyword? %) (subs (str %) 1) %) data)]
  (spit "resources/propolis/skills/conformance.json"
        (str (json/generate-string jsonable {:pretty true}) "\n"))
  (println "wrote resources/propolis/skills/conformance.json," (count (:cases data)) "cases"))
