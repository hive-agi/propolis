(ns interop.build.proto
  "A small parser for the proto3 subset that the A2A spec uses: package,
  import, option, enum, message (scalar / repeated / optional / map<,> /
  oneof fields with [..] options) and service/rpc with option literals.

  Pure: text in, data out. It is not a general protobuf parser. Constructs
  outside the subset fail loudly (ex-info), so a spec bump that uses a new
  construct cannot pass silently.

  Output:
    {:syntax \"proto3\" :package \"lf.a2a.v1\" :imports [..]
     :enums    [{:name :doc :values [{:name :number :doc}]}]
     :messages [{:name :doc :fields [{:name :type :label :number :options :doc :oneof}]
                 :oneofs [\"content\"]}]
     :services [{:name :doc :rpcs [{:name :doc :request :response
                                    :client-streaming? :server-streaming?
                                    :options [[name value] ..]}]}]}"
  (:require [clojure.string :as str]))

;; ---------------------------------------------------------------------------
;; Lexing

(def ^:private token-re
  #"//[^\n]*|/\*[\s\S]*?\*/|\"(?:[^\"\\]|\\.)*\"|[A-Za-z_][A-Za-z0-9_.]*|-?[0-9]+|[{}()\[\];=<>,:]")

(defn- unquote-str [s]
  (-> (subs s 1 (dec (count s)))
      (str/replace #"\\\"" "\"")
      (str/replace #"\\\\" "\\\\")))

(defn tokenize
  "proto text -> vector of {:t kind :v value}. Kinds: :comment :str :ident :num :punct."
  [text]
  (mapv (fn [tok]
          (cond
            (str/starts-with? tok "//") {:t :comment :v (str/trim (subs tok 2))}
            (str/starts-with? tok "/*") {:t :comment :v ""}
            (str/starts-with? tok "\"") {:t :str :v (unquote-str tok)}
            (re-matches #"-?[0-9]+" tok) {:t :num :v tok}
            (re-matches #"[A-Za-z_].*" tok) {:t :ident :v tok}
            :else {:t :punct :v tok}))
        (re-seq token-re text)))

;; ---------------------------------------------------------------------------
;; Doc comments

(defn- doc-line? [line]
  (not (or (str/blank? line)
           (str/starts-with? line "protolint:")
           (str/starts-with? line "api-linter:")
           (str/starts-with? line "aip.dev/"))))

(defn clean-doc
  "Join leading comment lines into one description. Drops the api-linter
  `(-- ... --)` blocks and protolint pragmas, which are tooling, not prose."
  [lines]
  (let [lines (loop [ls lines in-block? false acc []]
                (if-let [[l & more] (seq ls)]
                  (cond
                    (str/starts-with? l "(--") (recur more (not (str/ends-with? l "--)")) acc)
                    in-block?                  (recur more (not (str/ends-with? l "--)")) acc)
                    :else                      (recur more false (conj acc l)))
                  acc))
        s (str/join " " (filter doc-line? lines))]
    (when-not (str/blank? s) s)))

;; ---------------------------------------------------------------------------
;; Parsing (recursive descent over a token vector, cursor in a volatile)

(defn- parser [tokens] {:toks tokens :pos (volatile! 0) :docs (volatile! [])})

(defn- skip-comments! [{:keys [toks pos docs]}]
  (loop []
    (let [t (get toks @pos)]
      (when (= :comment (:t t))
        (vswap! docs conj (:v t))
        (vswap! pos inc)
        (recur)))))

(defn- peek-tok [p] (skip-comments! p) (get (:toks p) @(:pos p)))

(defn- take-doc! [p] (skip-comments! p) (let [d @(:docs p)] (vreset! (:docs p) []) (clean-doc d)))

(defn- fail! [p msg]
  (throw (ex-info (str "proto parse: " msg) {:at (peek-tok p) :pos @(:pos p)})))

(defn- next-tok! [p]
  (let [t (peek-tok p)]
    (when-not t (fail! p "unexpected end of input"))
    (vswap! (:pos p) inc)
    t))

(defn- expect! [p v]
  (let [t (next-tok! p)]
    (when-not (= v (:v t)) (fail! p (str "expected " (pr-str v) ", got " (pr-str (:v t)))))
    t))

(defn- accept! [p v]
  (when (= v (:v (peek-tok p))) (next-tok! p)))

(defn- ident! [p]
  (let [t (next-tok! p)]
    (when-not (= :ident (:t t)) (fail! p (str "expected identifier, got " (pr-str (:v t)))))
    (:v t)))

(defn- option-name! [p]
  (if (accept! p "(")
    (let [n (ident! p)] (expect! p ")")
         (str "(" n ")" (when (str/starts-with? (or (:v (peek-tok p)) "") ".") (ident! p))))
    (ident! p)))

(declare literal!)

(defn- message-literal!
  "{ key: value  key { .. }  ... } -> vector of [key value], order kept, keys may repeat."
  [p]
  (expect! p "{")
  (loop [acc []]
    (if (accept! p "}")
      acc
      (let [k (ident! p)
            _ (accept! p ":")
            v (literal! p)]
        (accept! p ",") (accept! p ";")
        (recur (conj acc [k v]))))))

(defn- literal! [p]
  (let [t (peek-tok p)]
    (case (:t t)
      :punct (if (= "{" (:v t)) (message-literal! p) (fail! p "bad literal"))
      (:str :num :ident) (do (next-tok! p) (:v t))
      (fail! p "bad literal"))))

(defn- field-options! [p]
  (if (accept! p "[")
    (loop [acc []]
      (let [k (option-name! p) _ (expect! p "=") v (literal! p) acc (conj acc [k v])]
        (if (accept! p ",") (recur acc) (do (expect! p "]") acc))))
    []))

(defn- field! [p doc oneof]
  (let [label (when (#{"repeated" "optional"} (:v (peek-tok p))) (keyword (ident! p)))
        type  (if (= "map" (:v (peek-tok p)))
                (do (ident! p) (expect! p "<")
                    (let [k (ident! p) _ (expect! p ",") v (ident! p)] (expect! p ">") {:map [k v]}))
                (ident! p))
        name  (ident! p)
        _     (expect! p "=")
        num   (:v (next-tok! p))
        opts  (field-options! p)]
    (expect! p ";")
    (cond-> {:name name :type type :number (parse-long num) :options opts}
      label (assoc :label label)
      doc   (assoc :doc doc)
      oneof (assoc :oneof oneof))))

(defn- skip-statement! [p]
  (loop [] (let [t (next-tok! p)] (when-not (= ";" (:v t)) (recur)))))

(declare message!)

(defn- enum! [p doc]
  (let [name (ident! p)]
    (expect! p "{")
    (loop [vals []]
      (let [d (take-doc! p)]
        (cond
          (accept! p "}") {:name name :doc doc :values vals}
          (#{"option" "reserved"} (:v (peek-tok p))) (do (skip-statement! p) (recur vals))
          :else (let [n (ident! p) _ (expect! p "=") num (:v (next-tok! p)) _ (field-options! p)]
                  (expect! p ";")
                  (recur (conj vals (cond-> {:name n :number (parse-long num)} d (assoc :doc d))))))))))

(defn- message! [p doc]
  (let [name (ident! p)]
    (expect! p "{")
    (loop [m {:name name :doc doc :fields [] :oneofs []}]
      (let [d (take-doc! p) kw (:v (peek-tok p))]
        (cond
          (accept! p "}") m
          (#{"option" "reserved" "extensions"} kw) (do (skip-statement! p) (recur m))
          (= "oneof" kw)
          (let [_ (ident! p) oname (ident! p)]
            (expect! p "{")
            (recur (loop [m (update m :oneofs conj oname)]
                     (let [fd (take-doc! p)]
                       (cond
                         (accept! p "}") m
                         (= "option" (:v (peek-tok p))) (do (skip-statement! p) (recur m))
                         :else (recur (update m :fields conj (field! p fd oname))))))))
          (#{"message" "enum"} kw) (fail! p (str "nested " kw " is outside the supported subset"))
          :else (recur (update m :fields conj (field! p d nil))))))))

(defn- rpc! [p doc]
  (let [name (ident! p)
        _ (expect! p "(")
        cs? (boolean (accept! p "stream"))
        req (ident! p)
        _ (expect! p ")") _ (expect! p "returns") _ (expect! p "(")
        ss? (boolean (accept! p "stream"))
        resp (ident! p)
        _ (expect! p ")")
        opts (if (accept! p "{")
               (loop [acc []]
                 (take-doc! p)
                 (cond
                   (accept! p "}") acc
                   (accept! p "option") (let [k (option-name! p) _ (expect! p "=") v (literal! p)]
                                          (expect! p ";") (recur (conj acc [k v])))
                   :else (fail! p "expected option or } in rpc body")))
               (do (expect! p ";") []))]
    (cond-> {:name name :request req :response resp
             :client-streaming? cs? :server-streaming? ss? :options opts}
      doc (assoc :doc doc))))

(defn- service! [p doc]
  (let [name (ident! p)]
    (expect! p "{")
    (loop [s {:name name :doc doc :rpcs []}]
      (let [d (take-doc! p)]
        (cond
          (accept! p "}") s
          (accept! p "rpc") (recur (update s :rpcs conj (rpc! p d)))
          (accept! p "option") (do (skip-statement! p) (recur s))
          :else (fail! p "expected rpc in service"))))))

(defn parse
  "proto3 source text -> data (see ns doc)."
  [text]
  (let [p (parser (tokenize text))]
    (loop [acc {:imports [] :options [] :enums [] :messages [] :services []}]
      (let [d (take-doc! p) t (peek-tok p)]
        (if-not t
          acc
          (case (:v t)
            "syntax"  (do (next-tok! p) (expect! p "=") (let [v (:v (next-tok! p))] (expect! p ";") (recur (assoc acc :syntax v))))
            "edition" (fail! p "proto editions are outside the supported subset")
            "package" (do (next-tok! p) (let [v (ident! p)] (expect! p ";") (recur (assoc acc :package v))))
            "import"  (do (next-tok! p) (accept! p "public") (let [v (:v (next-tok! p))] (expect! p ";") (recur (update acc :imports conj v))))
            "option"  (do (next-tok! p) (let [k (option-name! p) _ (expect! p "=") v (literal! p)] (expect! p ";") (recur (update acc :options conj [k v]))))
            "enum"    (do (next-tok! p) (recur (update acc :enums conj (enum! p d))))
            "message" (do (next-tok! p) (recur (update acc :messages conj (message! p d))))
            "service" (do (next-tok! p) (recur (update acc :services conj (service! p d))))
            (fail! p (str "unexpected top-level token " (pr-str (:v t))))))))))
