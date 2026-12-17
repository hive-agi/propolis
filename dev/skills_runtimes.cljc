(ns skills-runtimes
  "Runs propolis.skills-test on the runtime that loads this file, so the
  skills namespaces are checked where bb-mcp runs them:

    bb -Sdeps '{:deps {metosin/malli {:mvn/version \"0.20.3\"}}}' \\
       -cp src:resources:test dev/skills_runtimes.cljc
    cljw -cp src:resources:test:<malli src> dev/skills_runtimes.cljc

  Exits non-zero on any failure or error."
  (:require [clojure.test :as t]
            [propolis.skills-test]))

(let [{:keys [fail error] :as r} (t/run-tests 'propolis.skills-test)]
  (println (select-keys r [:test :pass :fail :error]))
  (System/exit (if (zero? (+ fail error)) 0 1)))
