(ns propolis.examples.a2a-data
  "Example (a): A2A and ACP data with the cljc core only, no SDK.
  One neutral content block, projected onto both wires and read back.
  ACP has no structured-data block, so a data block projects to
  {:propolis/unsupported :data} there: the gap is a value, not an exception.

    clojure -M:examples -m propolis.examples.a2a-data"
  (:require [propolis.core.content :as content]))

(def blocks
  [(content/text "hello")
   (content/file-uri "file:///tmp/notes.md" "text/markdown")
   (content/data {"answer" 42})])

(defn run
  "Each block as an A2A Part and as an ACP ContentBlock, with the A2A round
  trip back to the neutral block."
  []
  (vec (for [b blocks
             :let [part (content/->a2a-part b)]]
         {:block           b
          :a2a-part        part
          :acp-block       (content/->acp-block b)
          :a2a-round-trip? (= b (content/a2a-part->block part))
          :text            (content/block->text b)})))

#?(:clj
   (defn -main [& _]
     (doseq [row (run)] (prn row))))
