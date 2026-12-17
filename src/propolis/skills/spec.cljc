(ns propolis.skills.spec
  "The Agent Skills frontmatter rules (agentskills.io/specification) as
  data, malli schemas and one pure validator.

  Source of the rules: the reference validator skills-ref
  (github.com/agentskills/agentskills, skills-ref/src/skills_ref/validator.py
  and parser.py), reconciled with the two hive copies it replaces
  (hive-mcp.memory.seed.spec and bb-mcp.skills). Where they differ:
  - name: skills-ref's rules (trimmed, NFKC, lowercase, letters, digits and
    hyphens, no leading, trailing or double hyphen, at most 64 characters,
    equal to the NFKC of its directory name). Letters and digits are Unicode
    ones, as skills-ref's str.isalnum; a name outside [a-z0-9-] also gets
    the warning :name/non-ascii, since the spec page lists a-z and 0-9 and a
    skill:// path segment is ASCII.
  - unexpected fields are an error, as in skills-ref and hive-mcp (bb-mcp
    only warned). `extra-fields` names them for a server that serves the
    frontmatter verbatim and chooses to tolerate them.
  - metadata must be a map of string keys to string values (the spec's
    words; hive-mcp refused other values, skills-ref coerces them).
  - compatibility, when present, must be 1-500 characters (the spec's
    words; skills-ref checks only the upper bound).
  - a body over 500 lines is a warning (the spec's advice).
  Lengths count Unicode code points, as Python's len does.

  A finding is {:code kw :level :error|:warning :message string}. The codes
  are the cross-runtime contract (the conformance cases in
  resources/propolis/skills/conformance.edn name them); the messages follow
  skills-ref's text. `problems` answers the messages of the errors only.

  NFKC per runtime (`nfkc-strategy`): the JVM and babashka use
  java.text.Normalizer, ClojureScript String.prototype.normalize.
  ClojureWasm (checked on 1.15.9) has neither, so there `nfkc` is the
  identity: a name that only matches its directory after NFKC is refused on
  cljw. A conformance case that needs NFKC says so in :requires.

  Pure: no I/O. Reading the directory is the caller's (see
  propolis.skills.ports)."
  (:require [clojure.string :as str]
            [malli.core :as m]
            [propolis.skills.frontmatter :as fm]))

;; ---------------------------------------------------------------------------
;; Limits and vocabulary

(def allowed-fields
  "The frontmatter fields the Agent Skills specification defines."
  #{"name" "description" "license" "compatibility" "metadata" "allowed-tools"})

(def required-fields ["name" "description"])

(def max-name 64)
(def max-description 1024)
(def max-compatibility 500)
(def max-body-lines
  "The spec's advice: keep the SKILL.md body under 500 lines."
  500)

(def skill-file
  "The file a skill directory must hold. skills-ref also accepts skill.md."
  "SKILL.md")

(def codes
  "Every finding code, with its level."
  {:frontmatter/missing :error
   :frontmatter/unclosed :error
   :frontmatter/invalid-yaml :error
   :frontmatter/not-a-mapping :error
   :frontmatter/unexpected-fields :error
   :name/missing :error
   :name/not-a-string :error
   :name/empty :error
   :name/too-long :error
   :name/uppercase :error
   :name/edge-hyphen :error
   :name/double-hyphen :error
   :name/invalid-chars :error
   :name/directory-mismatch :error
   :name/non-ascii :warning
   :description/missing :error
   :description/not-a-string :error
   :description/empty :error
   :description/too-long :error
   :compatibility/not-a-string :error
   :compatibility/empty :error
   :compatibility/too-long :error
   :metadata/not-a-map :error
   :metadata/non-string-key :error
   :metadata/non-string-value :error
   :license/not-a-string :warning
   :allowed-tools/not-a-string :warning
   :body/too-long :warning})

;; ---------------------------------------------------------------------------
;; Schemas

(def Code (into [:enum] (sort (keys codes))))

(def Finding
  [:map [:code Code] [:level [:enum :error :warning]] [:message :string]])

(def Findings [:vector Finding])
(def Problems "Readable problems; empty means valid." [:vector :string])

(def NameRegex
  "The portable name: lowercase ASCII letters and digits in hyphen-separated
  runs (no leading, trailing or double hyphen)."
  #"^[a-z0-9]+(-[a-z0-9]+)*$")

(def SkillName
  "A portable skill name, as the spec page states it."
  [:and [:string {:min 1 :max max-name}] [:re NameRegex]])

(def Frontmatter
  "A valid frontmatter: string keys, allowed fields only. Matches
  (empty? (problems fm)) for every name in [a-z0-9-]; `problems` also
  accepts the Unicode names skills-ref accepts."
  [:map {:closed true}
   ["name" SkillName]
   ["description" [:and [:string {:min 1 :max max-description}] [:fn {:error/message "blank"} (complement str/blank?)]]]
   ;; license and allowed-tools are strings by the spec, but a non-string
   ;; one is only a warning: skills-ref and the hive copies accept it.
   ["license" {:optional true} :any]
   ["compatibility" {:optional true} [:string {:min 1 :max max-compatibility}]]
   ["metadata" {:optional true} [:map-of :string :string]]
   ["allowed-tools" {:optional true} :any]])

;; ---------------------------------------------------------------------------
;; Runtime seams: NFKC and code point length

(def nfkc-strategy
  "How this runtime normalizes names to NFKC: :java.text.Normalizer,
  :String.normalize or :none (ClojureWasm)."
  #?(:cljw :none :clj :java.text.Normalizer :cljs :String.normalize :default :none))

(defn nfkc
  "`s` in Unicode NFKC form; `s` unchanged on a runtime without a
  normalizer (see `nfkc-strategy`)."
  [s]
  #?(:cljw s
     :clj (java.text.Normalizer/normalize ^String s java.text.Normalizer$Form/NFKC)
     :cljs (.normalize s "NFKC")
     :default s))

(m/=> nfkc [:=> [:cat :string] :string])

(defn char-count
  "Unicode code points in `s`, as Python's len counts them."
  [s]
  #?(:cljw (count s)
     :clj (.codePointCount ^String s 0 (count s))
     :cljs (count (js/Array.from s))
     :default (count s)))

(m/=> char-count [:=> [:cat :string] nat-int?])

(def ^:private letter-or-digit
  #?(:cljs (js/RegExp. "^[\\p{L}\\p{N}-]+$" "u")
     :default #"[\p{L}\p{N}-]+"))

(defn- name-chars-ok? [s]
  #?(:cljs (.test letter-or-digit s)
     :default (boolean (re-matches letter-or-digit s))))

;; ---------------------------------------------------------------------------
;; Findings

(defn- finding [code message] {:code code :level (codes code) :message message})

(defn- py-list
  "A sorted string seq printed as Python prints a list, the way skills-ref
  words its unexpected-fields error."
  [xs]
  (str "[" (str/join ", " (map #(str "'" % "'") xs)) "]"))

(defn extra-fields
  "Frontmatter keys of `fm` the specification does not define, sorted."
  [fm]
  (vec (sort (remove allowed-fields (map str (keys fm))))))

(m/=> extra-fields [:=> [:cat :map] [:vector :string]])

(defn name-findings
  "What `name` (the frontmatter value, any type) breaks of the name rules;
  `dir-name` is its directory's name, or nil to skip that check."
  [name dir-name]
  (if (or (not (string? name)) (str/blank? name))
    [(finding (if (string? name) :name/empty :name/not-a-string)
              "Field 'name' must be a non-empty string")]
    (let [nm (nfkc (str/trim name))
          n (char-count nm)]
      (cond-> []
        (> n max-name)
        (conj (finding :name/too-long (str "Skill name '" nm "' exceeds " max-name
                                           " character limit (" n " chars)")))
        (not= nm (str/lower-case nm))
        (conj (finding :name/uppercase (str "Skill name '" nm "' must be lowercase")))
        (or (str/starts-with? nm "-") (str/ends-with? nm "-"))
        (conj (finding :name/edge-hyphen "Skill name cannot start or end with a hyphen"))
        (str/includes? nm "--")
        (conj (finding :name/double-hyphen "Skill name cannot contain consecutive hyphens"))
        (not (name-chars-ok? nm))
        (conj (finding :name/invalid-chars
                       (str "Skill name '" nm "' contains invalid characters. "
                            "Only letters, digits, and hyphens are allowed.")))
        (and (some? dir-name) (not= (nfkc (str dir-name)) nm))
        (conj (finding :name/directory-mismatch
                       (str "Directory name '" dir-name "' must match skill name '" nm "'")))
        (and (name-chars-ok? nm) (= nm (str/lower-case nm)) (not (re-matches #"[a-z0-9-]*" nm)))
        (conj (finding :name/non-ascii
                       (str "Skill name '" nm "' is outside [a-z0-9-]; the spec lists a-z and 0-9, "
                            "and a skill:// path segment is ASCII")))))))

(m/=> name-findings [:=> [:cat :any [:maybe :string]] Findings])

(defn- description-findings [d]
  (cond
    (or (not (string? d)) (str/blank? d))
    [(finding (if (string? d) :description/empty :description/not-a-string)
              "Field 'description' must be a non-empty string")]
    (> (char-count d) max-description)
    [(finding :description/too-long (str "Description exceeds " max-description
                                         " character limit (" (char-count d) " chars)"))]
    :else []))

(defn- compatibility-findings [c]
  (cond
    (not (string? c)) [(finding :compatibility/not-a-string "Field 'compatibility' must be a string")]
    (str/blank? c) [(finding :compatibility/empty "Field 'compatibility' must not be empty when present")]
    (> (char-count c) max-compatibility)
    [(finding :compatibility/too-long (str "Compatibility exceeds " max-compatibility
                                           " character limit (" (char-count c) " chars)"))]
    :else []))

(defn- metadata-findings [md]
  (if-not (map? md)
    [(finding :metadata/not-a-map "Field 'metadata' must be a mapping of string keys to string values")]
    (into (vec (for [k (keys md) :when (not (string? k))]
                 (finding :metadata/non-string-key (str "metadata key " (pr-str k) " must be a string"))))
          (for [[k v] md :when (not (string? v))]
            (finding :metadata/non-string-value
                     (str "metadata value for " (pr-str k) " must be a string, got " (pr-str v)))))))

(defn findings
  "Every finding of frontmatter map `fm` (string keys) of the skill in
  directory `dir-name` (nil skips the name/directory check), in skills-ref
  order: unexpected fields, name, description, compatibility, then metadata,
  license and allowed-tools."
  ([fm] (findings fm nil))
  ([fm dir-name]
   (let [extra (extra-fields fm)
         has? #(contains? fm %)]
     (cond-> []
       (seq extra)
       (conj (finding :frontmatter/unexpected-fields
                      (str "Unexpected fields in frontmatter: " (str/join ", " extra)
                           ". Only " (py-list (sort allowed-fields)) " are allowed.")))
       (not (has? "name")) (conj (finding :name/missing "Missing required field in frontmatter: name"))
       (has? "name") (into (name-findings (get fm "name") dir-name))
       (not (has? "description"))
       (conj (finding :description/missing "Missing required field in frontmatter: description"))
       (has? "description") (into (description-findings (get fm "description")))
       (has? "compatibility") (into (compatibility-findings (get fm "compatibility")))
       (has? "metadata") (into (metadata-findings (get fm "metadata")))
       (and (has? "license") (not (string? (get fm "license"))))
       (conj (finding :license/not-a-string "Field 'license' should be a string"))
       (and (has? "allowed-tools") (not (string? (get fm "allowed-tools"))))
       (conj (finding :allowed-tools/not-a-string
                      "Field 'allowed-tools' should be a space-separated string"))))))

(m/=> findings [:function [:=> [:cat :map] Findings] [:=> [:cat :map [:maybe :string]] Findings]])

(defn- parse-finding
  "The finding of a frontmatter reader error `e`."
  [e]
  (let [msg (ex-message e)]
    (cond
      (= "SKILL.md must start with YAML frontmatter (---)" msg)
      (finding :frontmatter/missing msg)
      (= "SKILL.md frontmatter is not closed with ---" msg)
      (finding :frontmatter/unclosed "SKILL.md frontmatter not properly closed with ---")
      (re-find #"must be a mapping" (str msg))
      (finding :frontmatter/not-a-mapping "SKILL.md frontmatter must be a YAML mapping")
      :else (finding :frontmatter/invalid-yaml (str "Invalid YAML in frontmatter: " msg)))))

(defn text-findings
  "Every finding of the SKILL.md text `text` in directory `dir-name` (nil
  skips the name/directory check): its frontmatter read with
  propolis.skills.frontmatter, then `findings`, then the body length."
  ([text] (text-findings text nil))
  ([text dir-name]
   (let [parsed (try {:ok (fm/read-skill-md text)}
                     (catch #?(:clj Exception :cljs :default) e {:error e}))]
     (if-let [e (:error parsed)]
       [(parse-finding e)]
       (let [{:keys [frontmatter body]} (:ok parsed)
             lines (count (str/split-lines (str/trim body)))]
         (cond-> (findings frontmatter dir-name)
           (> lines max-body-lines)
           (conj (finding :body/too-long
                          (str "SKILL.md body is " lines " lines; keep it under " max-body-lines
                               " and move reference material to references/")))))))))

(m/=> text-findings [:function [:=> [:cat :string] Findings] [:=> [:cat :string [:maybe :string]] Findings]])

(defn errors-only
  "The messages of the :error findings in `fs`."
  [fs]
  (into [] (comp (filter #(= :error (:level %))) (map :message)) fs))

(m/=> errors-only [:=> [:cat Findings] Problems])

(defn problems
  "The readable problems of frontmatter map `fm` (string keys) of the skill
  in directory `dir-name` (nil skips that check); empty when valid. Errors
  only: warnings are in `findings`."
  ([fm] (problems fm nil))
  ([fm dir-name] (errors-only (findings fm dir-name))))

(m/=> problems [:function [:=> [:cat :map] Problems] [:=> [:cat :map [:maybe :string]] Problems]])

(defn text-problems
  "The readable problems of SKILL.md text `text` in directory `dir-name`."
  ([text] (text-problems text nil))
  ([text dir-name] (errors-only (text-findings text dir-name))))

(m/=> text-problems [:function [:=> [:cat :string] Problems] [:=> [:cat :string [:maybe :string]] Problems]])

(defn valid?
  "True when frontmatter `fm` of the skill in `dir-name` has no problem."
  ([fm] (valid? fm nil))
  ([fm dir-name] (empty? (problems fm dir-name))))

(m/=> valid? [:function [:=> [:cat :map] :boolean] [:=> [:cat :map [:maybe :string]] :boolean]])
