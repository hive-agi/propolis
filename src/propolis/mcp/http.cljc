(ns propolis.mcp.http
  "Streamable HTTP transport rules as data and pure checks. No I/O: a
  consumer reads the request headers with its own HTTP stack (header names
  are case-insensitive, so they are given here lower-cased) and asks these
  functions what the revision requires of the MCP-Protocol-Version header.
  Which revision defines that header, and whether a server accepts a request
  without it, is the :protocol-version-header entry of
  propolis.mcp.revisions/revisions.

  Not covered: 2026-07-28 also requires Mcp-Method on every request and
  Mcp-Name on tools/call, resources/read and prompts/get, and a server must
  answer a missing or different value with -32020. The consumer checks those
  two itself."
  (:require [propolis.core.errors :as errors]
            [propolis.mcp.revisions :as rev]
            [propolis.mcp.schema :as schema]))

(def protocol-version-header
  "The MCP-Protocol-Version request header, lower-cased."
  "mcp-protocol-version")

(def session-id-header
  "The Mcp-Session-Id header, lower-cased: the session a legacy Streamable
  HTTP server assigns on the InitializeResult response, sent back by the
  client on every later request."
  "mcp-session-id")

(defn- problem [kw message revision header-value]
  (assoc (errors/error kw {:message message})
         :data {:header protocol-version-header :expected revision :received header-value}))

(defn protocol-header-problem
  "(revision, header-value) -> nil when the MCP-Protocol-Version header
  value (nil when the request has none) is acceptable for a request in
  `revision`, else an error value whose :data is {:header :expected
  :received}.

  revision is the version the request is in: the one initialize agreed on a
  legacy revision, the body's params._meta io.modelcontextprotocol/protocolVersion
  on 2026-07-28.
  - No header defined (2024-11-05, 2025-03-26), or a revision the table does
    not know: always nil.
  - Header optional for the server (2025-06-18, 2025-11-25): nil when absent,
    although a client must send it after initialize; a value other than
    `revision` is :jsonrpc/invalid-request (answered with HTTP 400). This is
    stricter than the text, which asks for 400 only when the value is invalid
    or unsupported: another version the server supports is refused here too.
  - Header required (2026-07-28): absent, or a value other than `revision`,
    is :mcp/header-mismatch (-32020, HTTP 400)."
  [revision header-value]
  (case (get-in rev/revisions [revision :protocol-version-header])
    :optional (when (and (some? header-value) (not= revision header-value))
                (problem :jsonrpc/invalid-request "Invalid MCP-Protocol-Version header" revision header-value))
    :required (cond
                (nil? header-value)
                (problem :mcp/header-mismatch "Header mismatch: MCP-Protocol-Version header is missing" revision header-value)
                (not= revision header-value)
                (problem :mcp/header-mismatch "Header mismatch: MCP-Protocol-Version header does not match the body's protocolVersion" revision header-value))
    nil))

(defn error-status
  "(revision, request, error) -> the HTTP status Streamable HTTP requires for
  answering `request` (the decoded JSON-RPC request, keyword keys) with
  `error` (an error value or a JSON-RPC error object), or nil when no text
  names one and the server chooses.

  revision is the one the server answers in, not the one the request names:
  a request can name a version the server does not have, or none.

  Whatever the revision:
  - 400 for -32020, -32021 and -32022, which only 2026-07-28 defines;
  - 400 for a problem protocol-header-problem returned, known by its :data
    :header.
  2026-07-28 only:
  - 404 for -32601, a method the server does not implement;
  - 400 for -32602 when `request` lacks a required params._meta field
    (protocolVersion or clientCapabilities); nil for any other -32602."
  [revision request error]
  (let [code (:code error)
        modern? (= "2026-07-28" revision)
        request-meta (get-in request [:params :_meta])
        required (map schema/meta-keys [:protocol-version :client-capabilities])]
    (condp = code
      (errors/code-of :jsonrpc/method-not-found) (when modern? 404)
      (errors/code-of :jsonrpc/invalid-params) (when (and modern? (some #(nil? (get request-meta %)) required)) 400)
      (errors/code-of :jsonrpc/invalid-request) (when (= protocol-version-header (:header (:data error))) 400)
      (get-in errors/mcp-errors [(errors/kind-of :mcp code) :http]))))
