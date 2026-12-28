(ns propolis.mcp.authorization
  "MCP authorization as data and pure decisions: the protected resource
  metadata a server publishes (RFC 9728), the `WWW-Authenticate: Bearer`
  challenge it answers with (RFC 6750, RFC 9728 section 5.1), and the decision
  over a token's claims.

  The core rule: `decide` judges claims, it does not verify a signature. A
  caller hands it the claims of a token whose signature it has already checked
  against the authorization server's keys. Fetching those keys, parsing JSON
  and serving HTTP belong to the caller.

  Source: docs/specification/2026-07-28/basic/authorization of
  modelcontextprotocol.io. MCP servers MUST publish the metadata, MUST accept
  only tokens issued for themselves (the audience check) and MUST answer 401
  for an invalid or expired token, 403 for insufficient permissions."
  (:require [clojure.string :as str]
            [malli.core :as m]))

;; ---------------------------------------------------------------------------
;; Protected resource metadata (RFC 9728 section 2)

(def ResourceUri
  "An absolute http(s) URI with a host and no fragment (RFC 8707 section 2)."
  [:re #"^https?://[^/?#\s]+([/?][^#\s]*)?$"])

(def ScopeToken
  "One scope: printable ASCII without space, double quote or backslash
  (RFC 6749 section 3.3)."
  [:re #"^[\x21\x23-\x5B\x5D-\x7E]+$"])

(def ProtectedResourceMetadata
  "The document served at `metadata-url`. Open: RFC 9728 allows additional
  parameters. MCP requires at least one authorization server."
  [:map
   [:resource ResourceUri]
   [:authorization_servers [:vector {:min 1} ResourceUri]]
   [:scopes_supported {:optional true} [:vector ScopeToken]]
   [:bearer_methods_supported {:optional true} [:vector [:enum "header" "body" "query"]]]
   [:resource_name {:optional true} :string]
   [:resource_documentation {:optional true} :string]])

(defn protected-resource-metadata
  "The metadata document of an MCP server at `resource` whose tokens come from
  `authorization-servers`. Tokens are accepted in the header only: MCP forbids
  them in the query string."
  [{:keys [resource authorization-servers scopes resource-name]}]
  (cond-> {:resource                 resource
           :authorization_servers    (vec authorization-servers)
           :bearer_methods_supported ["header"]}
    (seq scopes)  (assoc :scopes_supported (vec scopes))
    resource-name (assoc :resource_name resource-name)))

(def well-known-segment "/.well-known/oauth-protected-resource")

(defn- split-uri
  "[origin rest] of an absolute http(s) URI, or nil. The rest starts with / or
  ?, so no text splits in two ways and a long one takes linear time."
  [uri]
  (when-let [[_ origin more] (re-find #"^(https?://[^/?#\s]+)([/?][^#\s]*)?$" (str uri))]
    [origin more]))

(defn metadata-url
  "Where the metadata of `resource` is served: the well-known segment goes
  between the host and the path (RFC 9728 section 3.1), so
  https://h/mcp -> https://h/.well-known/oauth-protected-resource/mcp.
  nil when `resource` is not an absolute http(s) URI."
  [resource]
  (when-let [[origin more] (split-uri resource)]
    (str origin well-known-segment (when-not (= "/" more) more))))

(defn metadata-path
  "The request path a server must answer with the metadata of `resource`."
  [resource]
  (when-let [[origin _] (split-uri resource)]
    (first (str/split (subs (metadata-url resource) (count origin)) #"\?" 2))))

(defn metadata-for?
  "True when a fetched `metadata` document speaks for `resource`. A client
  MUST refuse a document whose resource differs (RFC 9728 section 3.3); the
  comparison is exact."
  [resource metadata]
  (and (some? resource) (= resource (:resource metadata))))

;; ---------------------------------------------------------------------------
;; The Bearer challenge

(def Challenge
  "The parameters of one Bearer challenge."
  [:map {:closed true}
   [:realm {:optional true} :string]
   [:error {:optional true} [:enum "invalid_request" "invalid_token" "insufficient_scope"]]
   [:error-description {:optional true} :string]
   [:scope {:optional true} [:vector ScopeToken]]
   [:resource-metadata {:optional true} :string]])

(def ^:private challenge-params
  "Challenge key -> wire name, in the order they are written."
  [[:realm "realm"] [:error "error"] [:error-description "error_description"]
   [:scope "scope"] [:resource-metadata "resource_metadata"]])

(defn- quoted
  "`s` as an HTTP quoted-string. Characters outside printable ASCII become a
  space, so no value can end the header line and start another."
  [s]
  (str \" (-> (str s)
              (str/replace #"[^\x20-\x7E]" " ")
              (str/replace #"[\\\"]" #(str "\\" %)))
       \"))

(defn challenge
  "The `WWW-Authenticate` value for `params` (a `Challenge`)."
  [params]
  (let [parts (for [[k wire] challenge-params
                    :let [v (get params k)]
                    :when (if (coll? v) (seq v) (some? v))]
                (str wire "=" (quoted (if (coll? v) (str/join " " v) v))))]
    (if (seq parts) (str "Bearer " (str/join ", " parts)) "Bearer")))

(defn- char-at [s i] (subs s i (inc i)))

(defn- quoted-text
  "[text next-index] of the quoted-string in `s` whose opening quote is just
  before `i`. An unterminated one runs to the end."
  [s i]
  (let [n (count s)]
    (loop [i i out []]
      (if (>= i n)
        [(str/join out) n]
        (let [c (char-at s i)]
          (cond
            (= "\"" c)                         [(str/join out) (inc i)]
            (and (= "\\" c) (< (inc i) n))     (recur (+ i 2) (conj out (char-at s (inc i))))
            :else                              (recur (inc i) (conj out c))))))))

(def ^:private blank-chars #{" " "\t" "\r" "\n"})
(def ^:private delimiters (into blank-chars ["," "=" "\""]))

(defn- tokens
  "`s` as [:comma] [:eq] [:word w] and [:text quoted]. Loops rather than one
  regex: a regex over a long quoted value exhausts the JVM stack."
  [s]
  (let [n (count s)]
    (loop [i 0 acc []]
      (if (>= i n)
        acc
        (let [c (char-at s i)]
          (cond
            (blank-chars c) (recur (inc i) acc)
            (= "," c)       (recur (inc i) (conj acc [:comma]))
            (= "=" c)       (recur (inc i) (conj acc [:eq]))
            (= "\"" c)      (let [[text j] (quoted-text s (inc i))] (recur j (conj acc [:text text])))
            :else           (let [j (loop [j i] (if (and (< j n) (not (delimiters (char-at s j)))) (recur (inc j)) j))]
                              (recur j (conj acc [:word (subs s i j)])))))))))

(defn- bearer-params
  "The [name value] pairs of the first Bearer challenge in `toks`, or nil when
  there is none. A scheme is a word that starts an element and is not a name."
  [toks]
  (loop [[[k v] :as toks] (seq toks), start? true, bearer? false, acc []]
    (let [[_ [eq] [vk value]] toks]
      (cond
        (empty? toks)                  (when bearer? acc)
        (= :comma k)                   (recur (next toks) true bearer? acc)
        (and (= :word k) (= :eq eq) (#{:word :text} vk))
        (recur (seq (drop 3 toks)) false bearer? (cond-> acc bearer? (conj [v value])))
        (and start? (= :word k))
        (if bearer? acc (recur (next toks) false (= "bearer" (str/lower-case v)) acc))
        :else                          (recur (next toks) false bearer? acc)))))

(defn parse-challenge
  "The Bearer challenge in a `WWW-Authenticate` value as a `Challenge`, or nil
  when there is none. Unknown parameters are dropped; an unknown `error` too,
  since a client must not act on a code it does not know. The first value of a
  repeated parameter wins."
  [header]
  (when-let [params (bearer-params (tokens (str header)))]
    (let [wire->key (into {} (map (fn [[k w]] [w k])) challenge-params)
          known     #{"invalid_request" "invalid_token" "insufficient_scope"}]
      (reduce (fn [acc [n v]]
                (let [k (wire->key (str/lower-case n))]
                  (cond
                    (or (nil? k) (contains? acc k))    acc
                    (and (= :error k) (not (known v))) acc
                    (= :scope k) (assoc acc k (into [] (remove str/blank?) (str/split v #" ")))
                    :else        (assoc acc k v))))
              {}
              params))))

(defn bearer-token
  "The token of an `Authorization` header value, or nil when it is absent, of
  another scheme or not a b64token (RFC 6750 section 2.1)."
  [header]
  (second (re-matches #"[Bb][Ee][Aa][Rr][Ee][Rr] +([A-Za-z0-9\-._~+/]+=*)" (str header))))

;; ---------------------------------------------------------------------------
;; The decision

(def Policy
  "What a server demands of a token. :issuer and :resource are compared
  exactly. At least one scope or role is demanded: an audience alone would let
  in every user the authorization server knows. :roles must ALL be held;
  :roles-path says where the authorization server puts them, because that is
  vendor data (Keycloak realm roles live at [:realm_access :roles]). :claims
  are further claims that must equal a given string, vendor data again
  (Keycloak marks an access token `typ` Bearer, so demanding it refuses an ID
  token). :leeway-s absorbs clock skew."
  [:and
   [:map {:closed true}
    [:claims {:optional true} [:map-of :keyword [:string {:min 1}]]]
    [:issuer [:string {:min 1}]]
    [:resource ResourceUri]
    [:scopes {:optional true} [:vector ScopeToken]]
    [:roles {:optional true} [:vector [:string {:min 1}]]]
    [:roles-path {:optional true} [:vector {:min 1} :keyword]]
    [:leeway-s {:optional true} [:int {:min 0 :max 300}]]]
   [:fn {:error/message ":roles needs :roles-path"}
    (fn [{:keys [roles roles-path]}] (or (empty? roles) (some? roles-path)))]
   [:fn {:error/message "name at least one of :scopes and :roles"}
    (fn [{:keys [scopes roles]}] (boolean (or (seq scopes) (seq roles))))]])

(def Decision
  "Allowed with the identity, or refused with the HTTP status, the RFC 6750
  error code (absent when no token was sent) and a :reason for the server log."
  [:or
   [:map {:closed true} [:allowed? [:= true]] [:subject [:string {:min 1}]] [:scopes [:set :string]]]
   [:map {:closed true}
    [:allowed? [:= false]] [:status [:enum 401 403]] [:reason :keyword]
    [:error {:optional true} [:enum "invalid_token" "insufficient_scope"]]
    [:scopes {:optional true} [:vector :string]]]])

(defn- strings
  "The strings in a claim that may be one string or a list of them."
  [v]
  (cond (string? v) #{v} (coll? v) (into #{} (filter string?) v) :else #{}))

(defn token-scopes
  "The scopes a token carries: `scope` is one space-separated string
  (RFC 8693 section 4.2)."
  [claims]
  (let [s (:scope claims)]
    (if (string? s) (into #{} (remove str/blank?) (str/split s #" ")) #{})))

(defn- invalid [reason] {:allowed? false :status 401 :error "invalid_token" :reason reason})

(def no-token
  "The refusal of a request that carried no token. It names no error code:
  RFC 6750 section 3.1 keeps codes for requests that tried to authenticate."
  {:allowed? false :status 401 :reason :no-token})

(def ^:private valid-policy? (m/validator Policy))

(defn- instant?
  "True for a number of seconds every runtime holds exactly. Infinity, NaN and
  anything beyond 2^53 are no point in time: as `exp` they would never expire."
  [x]
  (and (number? x) (<= -9007199254740991 x 9007199254740991)))

(defn- judge
  "The `Decision` over a map of claims under a valid policy."
  [{:keys [issuer resource scopes roles roles-path leeway-s] demanded :claims :or {leeway-s 0}}
   {:keys [iss aud exp nbf sub] :as claims}
   now-s]
  (let [held (token-scopes claims)]
    (cond
      (not= issuer iss)                                         (invalid :wrong-issuer)
      (not (contains? (strings aud) resource))                  (invalid :wrong-audience)
      (not (instant? exp))                                      (invalid :no-expiry)
      (>= now-s (+ exp leeway-s))                               (invalid :expired)
      (and (some? nbf)
           (not (and (instant? nbf) (<= (- nbf leeway-s) now-s)))) (invalid :not-yet-valid)
      (not (and (string? sub) (not (str/blank? sub))))          (invalid :no-subject)
      (not-every? (fn [[k v]] (= v (get claims k))) demanded)   (invalid :wrong-claim)
      (not-every? held scopes)
      {:allowed? false :status 403 :error "insufficient_scope" :reason :missing-scope :scopes (vec scopes)}
      (not-every? (strings (get-in claims roles-path)) roles)
      {:allowed? false :status 403 :error "insufficient_scope" :reason :missing-role}
      :else {:allowed? true :subject sub :scopes held})))

(defn decide
  "Judge `claims` (keyword keys, signature already verified) against `policy`
  at `now-s`, seconds since the epoch. nil claims mean no token was sent.
  Returns a `Decision`; never throws. Every missing or malformed claim is a
  refusal: a token without `exp` or `sub` is not accepted. A policy that is not
  a valid `Policy` lets nobody in (:invalid-policy); a server should validate
  its policy when it starts, so that this is seen before the first request."
  [policy claims now-s]
  (cond
    (not (valid-policy? policy)) {:allowed? false :status 403 :reason :invalid-policy}
    (nil? claims)                no-token
    (not (map? claims))          (invalid :malformed-claims)
    :else                        (judge policy claims now-s)))

(defn refusal-challenge
  "The `WWW-Authenticate` value for a refused `decision` on `resource`. Only
  protocol facts go out: the :reason stays with the server, so a caller does
  not learn which role it lacks. `scopes` are the ones a client should ask for
  when the decision names none."
  [resource scopes decision]
  (challenge (cond-> {:resource-metadata (metadata-url resource)}
               (:error decision) (assoc :error (:error decision))
               (seq (or (:scopes decision) scopes))
               (assoc :scope (vec (or (:scopes decision) scopes))))))
