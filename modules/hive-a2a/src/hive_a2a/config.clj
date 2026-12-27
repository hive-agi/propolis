(ns hive-a2a.config
  "hive-a2a configuration: defaults, validation, and the two request gates
   (client allow-list, bearer token). Pure: no I/O except `resolve-token`,
   which reads the environment at the edge.

   Config map (the addon's :addon/config, or the opts of server/start!):
     :a2a/host        bind address, default \"127.0.0.1\" (tailnet later)
     :a2a/port        bind port, default 0 (any free port)
     :a2a/public-url  base URL written into the card; default http://host:port
     :a2a/allow       client addresses allowed to connect (remote-addr),
                      default loopback only. \"*\" allows any address.
     :a2a/bearer-token        the token clients must send, or nil
     :a2a/bearer-token-env    env var holding the token (read at start)
     :a2a/run-timeout-ms      how long one A2A task may wait on its run
     :a2a/card        overrides merged into the generated card map

   Safety rule: a non-loopback bind without a bearer token is refused. An open
   A2A endpoint on the tailnet would let any peer drive lings."
  (:require [clojure.string :as str]
            [hive-dsl.result :as r])
  (:import (java.nio.charset StandardCharsets)
           (java.security MessageDigest)))

;; SPDX-License-Identifier: LicenseRef-MITNC-1.1

(def loopback #{"127.0.0.1" "0:0:0:0:0:0:0:1" "::1" "localhost"})

(def defaults
  {:a2a/host "127.0.0.1"
   :a2a/port 0
   :a2a/allow ["127.0.0.1" "0:0:0:0:0:0:0:1" "::1"]
   :a2a/bearer-token nil
   :a2a/run-timeout-ms (* 30 60 1000)})

(defn loopback-host? [host] (contains? loopback host))

(defn validate
  "CONFIG (merged over defaults) -> Result<config>. Refuses a port out of
   range, an empty allow-list, and a non-loopback bind with no bearer token."
  [config]
  (let [c (merge defaults config)
        {:a2a/keys [host port allow bearer-token]} c]
    (cond
      (not (and (string? host) (seq host)))
      (r/err :a2a/invalid-config {:key :a2a/host :value host})

      (not (and (int? port) (<= 0 port 65535)))
      (r/err :a2a/invalid-config {:key :a2a/port :value port})

      (empty? allow)
      (r/err :a2a/invalid-config {:key :a2a/allow :reason "empty allow-list admits nobody"})

      (and (not (loopback-host? host)) (str/blank? bearer-token))
      (r/err :a2a/insecure-bind {:host host
                                 :reason "a non-loopback bind needs :a2a/bearer-token"})

      :else (r/ok c))))

(defn resolve-token
  "Fill :a2a/bearer-token from :a2a/bearer-token-env when it is not set.
   The only effect in this namespace."
  [config]
  (if (and (nil? (:a2a/bearer-token config)) (:a2a/bearer-token-env config))
    (assoc config :a2a/bearer-token (System/getenv ^String (:a2a/bearer-token-env config)))
    config))

;; ---------------------------------------------------------------------------
;; Request gates (pure over a Ring request)

(defn allowed-client?
  "True when the request's remote address is on ALLOW (\"*\" admits all)."
  [allow remote-addr]
  (let [allow (set allow)]
    (boolean (or (contains? allow "*") (contains? allow remote-addr)))))

(defn- bytes-of ^bytes [^String s] (.getBytes s StandardCharsets/UTF_8))

(defn bearer-ok?
  "True when no token is configured, or the Authorization header carries
   exactly `Bearer <token>`. Constant-time compare."
  [token authorization]
  (or (str/blank? token)
      (boolean
       (when-let [[_ given] (and (string? authorization)
                                 (re-matches #"(?i)bearer\s+(\S+)\s*" authorization))]
         (MessageDigest/isEqual (bytes-of given) (bytes-of token))))))

(defn base-url
  "The base URL the card advertises."
  [config bound-port]
  (or (:a2a/public-url config)
      (let [h (:a2a/host config)
            h (if (str/includes? h ":") (str "[" h "]") h)]
        (str "http://" h ":" bound-port))))
