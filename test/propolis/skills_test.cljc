(ns propolis.skills-test
  "propolis.skills.spec, propolis.skills.frontmatter and propolis.mcp.skills
  over the shared conformance cases (resources/propolis/skills/conformance.edn).
  clojure.test and malli only, so the same file runs on the JVM, on babashka
  and on ClojureWasm (dev/skills_runtimes.cljc)."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [malli.core :as m]
            [propolis.mcp.methods :as mm]
            [propolis.mcp.revisions :as rev]
            [propolis.mcp.schema :as s]
            [propolis.mcp.skills :as ms]
            [propolis.skills.frontmatter :as fm]
            [propolis.skills.spec :as spec]))

(def conformance
  (edn/read-string (slurp "resources/propolis/skills/conformance.edn")))

(defn- runnable? [{:keys [requires]}]
  (every? {"nfkc" (not= :none spec/nfkc-strategy)} requires))

;; ---------------------------------------------------------------------------
;; The conformance cases

(deftest every-case-is-well-formed
  (is (= 1 (:version conformance)))
  (is (= (count (:cases conformance)) (count (set (map :id (:cases conformance))))) "ids are unique")
  (doseq [{:keys [id codes problems messages]} (:cases conformance)]
    (is (every? spec/codes codes) id)
    (is (= (count problems) (count (filter #(= :error (spec/codes %)) codes))) id)
    (is (#{:exact :codes-only} messages) id)))

(deftest the-conformance-cases-hold
  (doseq [{:keys [id dir skill-md codes problems messages] :as c} (:cases conformance)
          :when (runnable? c)]
    (let [found (spec/text-findings skill-md dir)]
      (is (= codes (mapv :code found)) id)
      (when (= :exact messages)
        (is (= problems (spec/text-problems skill-md dir)) id))
      (is (m/validate spec/Findings found) id))))

(deftest a-runtime-without-nfkc-refuses-what-only-nfkc-accepts
  (when (= :none spec/nfkc-strategy)
    ;; U+FB01 is a lowercase letter, so only the directory check and the
    ;; non-ASCII warning catch it un-normalized.
    (is (= [:name/directory-mismatch :name/non-ascii]
           (mapv :code (spec/findings {"name" "ﬁle" "description" "d"} "file"))))))

;; propolis has no JSON library (deps-test); babashka carries cheshire.
#?(:bb
   (deftest the-json-mirror-equals-the-edn
     (let [read-json (requiring-resolve 'cheshire.core/parse-string)
           stringify (fn stringify [x]
                       (cond (keyword? x) (subs (str x) 1)
                             (map? x) (into {} (map (fn [[k v]] [(stringify k) (stringify v)])) x)
                             (sequential? x) (mapv stringify x)
                             :else x))]
       (is (= (stringify conformance)
              (read-json (slurp "resources/propolis/skills/conformance.json")))
           "regenerate with: bb bin/skills-conformance-json.bb"))))

(deftest the-sample-lengths-are-what-the-cases-say
  (let [by-id (into {} (map (juxt :id identity)) (:cases conformance))
        field (fn [id k] (get (:frontmatter (fm/read-skill-md (:skill-md (by-id id)))) k))]
    (is (= 65 (spec/char-count (field "name-too-long" "name"))))
    (is (= 1025 (spec/char-count (field "description-too-long" "description"))))
    (is (= 501 (spec/char-count (field "compatibility-too-long" "compatibility"))))))

;; ---------------------------------------------------------------------------
;; spec

(deftest problems-and-the-frontmatter-schema-agree-on-ascii-names
  (doseq [{:keys [id dir skill-md] :as c} (:cases conformance)
          :when (runnable? c)
          :let [parsed (try (fm/read-skill-md skill-md) (catch #?(:clj Exception :cljs :default) _ nil))]
          :when parsed
          :let [f (:frontmatter parsed)]
          :when (and (string? (get f "name")) (re-matches #"[a-z0-9-]*" (get f "name")) (= dir (get f "name")))]
    (is (= (spec/valid? f dir) (m/validate spec/Frontmatter f)) id)))

(deftest limits-and-vocabulary
  (is (= [64 1024 500 500] [spec/max-name spec/max-description spec/max-compatibility spec/max-body-lines]))
  (is (= #{"name" "description" "license" "compatibility" "metadata" "allowed-tools"} spec/allowed-fields))
  (is (= ["primer" "x-a"] (spec/extra-fields {"name" "a" "description" "b" "x-a" 1 "primer" "p"})))
  (is (#{:java.text.Normalizer :String.normalize :none} spec/nfkc-strategy))
  (is (= 2 (spec/char-count "a😀")) "code points, not UTF-16 units"))

(deftest problems-is-findings-errors-only
  (let [fm {"name" "café" "description" "d" "license" ["MIT"]}]
    (is (= [:name/non-ascii :license/not-a-string] (mapv :code (spec/findings fm "café"))))
    (is (= [] (spec/problems fm "café")))
    (is (spec/valid? fm "café")))
  (is (= ["Missing required field in frontmatter: name" "Missing required field in frontmatter: description"]
         (spec/problems {})))
  (is (= [] (spec/problems {"name" "a" "description" "b"} nil)) "nil skips the directory check"))

(deftest a-long-body-warns
  (let [md (str "---\nname: a\ndescription: b\n---\n" (str/join "\n" (repeat 501 "line")))]
    (is (= [:body/too-long] (mapv :code (spec/text-findings md "a"))))
    (is (= [] (spec/text-problems md "a")))))

;; ---------------------------------------------------------------------------
;; frontmatter (moved from bb-mcp with its tests)

(deftest frontmatter-is-read-verbatim
  (is (= {"name" "alpha" "description" "Alpha does a thing. Use when testing." "license" "MIT"
          "metadata" {"author" "hive" "version" "1.0"}}
         (:frontmatter (fm/read-skill-md "---\nname: alpha\ndescription: Alpha does a thing. Use when testing.\nlicense: MIT\nmetadata:\n  author: hive\n  version: \"1.0\"\n---\n\n# Alpha\n"))))
  (is (= {"a" ["x" "y"] "b" "folded text" "c" "kept\nlines\n" "d" nil "e" 3 "f" true}
         (fm/parse-yaml "a: [x, y]\nb: >-\n  folded\n  text\nc: |\n  kept\n  lines\nd:\ne: 3\nf: true")))
  (is (= {:yaml "name: x" :body "body"} (fm/split "---\r\nname: x\r\n---\r\nbody"))))

(deftest yaml-outside-the-subset-is-refused-not-guessed
  (doseq [y ["description: broken: yaml" "a: &anchor 1" "a: *alias" "a: !tag 1"
             "a: {b: 1}" "a: 1\na: 2" "a: [[1]]" "- a" "a:\n\tb: 1"]]
    (is (thrown? #?(:clj Exception :cljs :default) (fm/parse-yaml y)) y))
  (is (= 3 (try (fm/parse-yaml "a: 1\nb: x: y") (catch #?(:clj Exception :cljs :default) e (:line (ex-data e)))))
      "errors carry the line, counting the opening --- as line 1")
  (is (thrown? #?(:clj Exception :cljs :default) (fm/read-skill-md "no frontmatter")))
  (is (thrown? #?(:clj Exception :cljs :default) (fm/read-skill-md "---\nname: x\n"))))

(deftest block-scalar-chomping-matches-yaml
  (is (= "x\n\n" (get (fm/parse-yaml "a: |+\n  x\n\n") "a")) "keep at the end of the document")
  (is (= "x\n\n\n" (get (fm/parse-yaml "a: |+\n  x\n\n\nb: 1") "a")) "keep before a key")
  (is (= "x\n" (get (fm/parse-yaml "a: |\n  x\n\n") "a")) "clip")
  (is (= "x" (get (fm/parse-yaml "a: |-\n  x\n\n") "a")) "strip")
  (is (= "x y\n\n" (get (fm/parse-yaml "a: >+\n  x\n  y\n\nb: 1") "a")) "folded keep"))

(deftest plain-scalars-resolve-by-the-core-schema
  (is (= {"a" nil "b" false "c" 16 "d" 8 "e" 1.5 "f" "1.0" "g" "Café ☕"}
         (fm/parse-yaml "a: ~\nb: False\nc: 0x10\nd: 0o10\ne: 1.5\nf: \"1.0\"\ng: Café ☕"))))

(deftest an-integer-out-of-range-is-refused-with-its-line
  (doseq [text ["99999999999999999999" "0xffffffffffffffffffff" "0o7777777777777777777777777"]]
    (let [e (try (fm/parse-yaml (str "a: " text))
                 nil
                 (catch #?(:clj Exception :cljs :default) e e))]
      (is (= {:line 2} (ex-data e)) text)
      (is (= (str "frontmatter line 2: integer out of range: " text) (ex-message e))))))

;; ---------------------------------------------------------------------------
;; SEP-2640

(def hex0 (apply str (repeat 64 "0")))

(defn- entry [name]
  {:uri (ms/skill-uri name) :frontmatter {"name" name "description" "d"}
   :resources [{:uri (ms/skill-uri name) :digest (ms/digest hex0) :size 10}]})

(deftest sep-2640-constants
  (is (= "io.modelcontextprotocol/skills" ms/extension-id))
  (is (= [512 16777216] [ms/max-files ms/max-bytes]))
  (is (= {:invalid-params -32602 :internal-error -32603} ms/error-codes))
  (is (= {"io.modelcontextprotocol/skills" {}} (ms/capability)))
  (is (= {"io.modelcontextprotocol/skills" {:directoryRead true}} (ms/capability {:directory-read? true}))))

(deftest skill-uris
  (is (= "skill://pdf/SKILL.md" (ms/skill-uri "pdf")))
  (is (= "skill://team/pdf/references/A.md" (ms/file-uri "team/pdf" "references/A.md")))
  (is (= {:path "team/pdf" :name "pdf"} (ms/parse-skill-uri "skill://team/pdf/SKILL.md")))
  (doseq [bad ["skill://SKILL.md" "skill://a//SKILL.md" "skill://a/README.md" "file:///a/SKILL.md" nil 7]]
    (is (nil? (ms/parse-skill-uri bad)) (pr-str bad)))
  (is (ms/name-matches-uri? (entry "pdf")))
  (is (not (ms/name-matches-uri? (assoc (entry "pdf") :uri "skill://other/SKILL.md")))))

(deftest digests-and-limits
  (is (= (str "sha256:" hex0) (ms/digest hex0)))
  (is (= (str "sha256:" (apply str (repeat 64 "a"))) (ms/digest (apply str (repeat 64 "A")))))
  (is (ms/digest? "sha256:61f4ea6d2c75fde1b4977219e7e3107d491c3c26aefb6686e84d6281c088d9ee"))
  (doseq [bad ["sha256:ABC" (str "sha1:" hex0) (str "sha256:" hex0 "0") nil]]
    (is (not (ms/digest? bad)) (pr-str bad)))
  (is (ms/within-limits? 512 16777216))
  (is (not (ms/within-limits? 513 1)))
  (is (not (ms/within-limits? 1 16777217))))

(deftest cursors
  (is (= 0 (ms/cursor-offset nil 3)))
  (is (= 2 (ms/cursor-offset (ms/cursor 2) 3)))
  (doseq [bad ["bogus" "skills:-1" "skills:9" 7 "skills:1234567890"]]
    (is (= :invalid (ms/cursor-offset bad 3)) (pr-str bad))))

(deftest list-and-get-results
  (let [skills (mapv entry ["alpha" "beta" "gamma"])
        p1 (ms/list-result skills {} {:page-size 2})
        p2 (ms/list-result skills {:cursor (:nextCursor p1)} {:page-size 2})]
    (is (m/validate s/ListSkillsResult p1))
    (is (= ["alpha" "beta"] (map #(get-in % [:frontmatter "name"]) (:skills p1))))
    (is (= {:resultType "complete" :ttlMs 0 :cacheScope "private"} (select-keys p1 [:resultType :ttlMs :cacheScope])))
    (is (= ["gamma"] (map #(get-in % [:frontmatter "name"]) (:skills p2))))
    (is (nil? (:nextCursor p2)))
    (is (= {:skills [] :resultType "complete" :ttlMs 0 :cacheScope "private"} (ms/list-result [] {})))
    (let [e (ms/list-result skills {:cursor "bogus"})]
      (is (= [-32602 {:cursor "bogus"}] [(:code e) (:data e)])))
    (let [by-uri (into {} (map (juxt :uri identity)) skills)
          ok (ms/get-result by-uri {:uri "skill://beta/SKILL.md"} {:ttl-ms 1000 :cache-scope "public"})]
      (is (m/validate s/GetSkillResult ok))
      (is (= [1000 "public"] [(:ttlMs ok) (:cacheScope ok)]))
      (doseq [uri ["skill://missing/SKILL.md" nil ""]]
        (is (= -32602 (:code (ms/get-result by-uri {:uri uri}))) (pr-str uri))))
    (is (= -32603 (:code (ms/unavailable "disk gone"))))
    (is (= {:uri "skill://alpha/SKILL.md" :name "alpha" :description "d" :mimeType "text/markdown"}
           (ms/resource-descriptor (first skills))))))

(deftest skills-methods-are-servable-in-every-revision
  ;; Here too, so bb and cljw (where bb-mcp runs) check it, not only the JVM.
  (doseq [r rev/ordered m ["skills/list" "skills/get"]]
    (is (false? (mm/dropped-in? r m)) [r m])
    (is (not (contains? (mm/methods-in r) m)) [r m])
    (is (not (and (contains? mm/by-name m) (not (contains? (mm/methods-in r) m)))) [r m])
    (is (= (s/schema-for :list-skills-result "2026-07-28") (s/schema-for :list-skills-result r)) r))
  (is (true? (mm/dropped-in? "2026-07-28" "initialize"))))

(deftest a-dynamic-skill-is-a-skill
  (is (m/validate s/Skill (assoc (entry "gen") :resources ms/dynamic)))
  (is (not (m/validate s/Skill (assoc (entry "gen") :resources "static")))))
