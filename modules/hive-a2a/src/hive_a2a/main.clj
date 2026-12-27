(ns hive-a2a.main
  "Standalone SUT for the a2a-tck: `clojure -M:sut [port]` starts the addon
   in stub mode on 127.0.0.1."
  (:require [hive-a2a.addon :as addon]
            [hive-addon.protocol :as proto]))

;; SPDX-License-Identifier: LicenseRef-MITNC-1.1

(defn -main [& [port]]
  (let [a (addon/addon-ctor)
        res (proto/initialize! a {:addon/id addon/addon-id
                                  :addon/config {:a2a/mode :stub
                                                 :a2a/port (Long/parseLong (or port "9999"))}})]
    (println "hive-a2a" (pr-str res))
    (if (:success? res)
      @(promise)
      (System/exit 1))))
