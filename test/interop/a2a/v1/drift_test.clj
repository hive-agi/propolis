(ns interop.a2a.v1.drift-test
  "Drift check: regenerating from the vendored proto must reproduce the
  committed src/interop/a2a/v1/schema.cljc byte for byte, and the vendored proto
  body must still hash to the pinned upstream sha256."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [interop.build.a2a-gen :as gen]))

(deftest generated-schema-matches-committed
  (let [regenerated (gen/generate-from-disk)
        committed   (slurp gen/out-path)]
    (is (= committed regenerated)
        "schema.cljc differs from a regeneration of resources/upstream/a2a/a2a.proto: run `clojure -M:gen` (spec bump) or restore the proto")))

(deftest vendored-proto-is-the-pinned-upstream
  (let [{:keys [sha256 header-lines]} (read-string (slurp gen/upstream-path))
        lines (str/split-lines (slurp gen/proto-path))
        body  (str (str/join "\n" (drop header-lines lines)) "\n")]
    (testing "the body below the licence header is the upstream file"
      (is (= sha256 (gen/sha256-hex body))
          "the vendored a2a.proto no longer matches UPSTREAM.edn :sha256"))))
