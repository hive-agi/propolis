(ns propolis.mcp.http
  "Streamable HTTP transport rules as data and pure checks. No I/O: a
  consumer reads the request headers with its own HTTP stack (header names
  are case-insensitive, so they are given here lower-cased) and asks these
  functions what the revision requires. Which revision defines the
  MCP-Protocol-Version header, and whether a request may omit it, is the
  :protocol-version-header entry of propolis.mcp.revisions/revisions."
  (:require [propolis.core.errors :as errors]
            [propolis.mcp.revisions :as rev]))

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
  - Header optional (2025-06-18, 2025-11-25): nil when absent; a value other
    than `revision` is :jsonrpc/invalid-request (answered with HTTP 400).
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
