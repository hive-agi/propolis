(ns propolis.acp.v1.ports
  "Role-sized ACP protocol-v1 ports (std01 section 3.4). Optional capabilities
  are separate protocols, so InitializeResponse.agentCapabilities derives from
  satisfies?: loadSession from IAcpSessionRestore, sessionCapabilities
  list/delete/close from IAcpSessionCatalog, options from IAcpSessionOptions,
  title from IAcpSessionTitler, auth status from IAcpAuthStatus. An
  advertised capability that is not implemented is exactly what acp-tck
  CAPABILITY rows catch.

  Contract: `req` is a decoded ACP params map (camelCase keyword keys); returns
  are the response map or an propolis.core.errors value; `emit!` takes one
  SessionNotification map. No transport, no stdio, nothing throws. No
  implementations here.")

;; ---------------------------------------------------------------------------
;; Agent side: what an editor talks to

(defprotocol IAcpInitializer
  "initialize (acp-tck ACP-INIT-*)."
  (initialize [this req]
    "req: InitializeRequest. Return InitializeResponse with an integer
    protocolVersion (1 when 1 was requested; the agent's latest otherwise)."))

(defprotocol IAcpSessions
  "session/new (ACP-SESSION-*)."
  (new-session [this req]
    "req: NewSessionRequest {cwd (absolute), mcpServers}. Return {:sessionId ..}."))

(defprotocol IAcpSessionDirectory
  "Optional: which session ids exist (ACP answers an unknown session -32002).
  Without it an adapter knows only the sessions it saw created, loaded or
  resumed in this process; with it, sessions that outlive the process (a
  chat-point run id) are recognised too. Added 2026-11 for propolis.acp.sdk."
  (session-exists? [this session-id] "True when `session-id` names a live session."))

(defprotocol IAcpSessionRestore
  "session/load and session/resume (capability loadSession; ACP-LOAD-*)."
  (load-session [this req emit!]
    "Replay the session history through emit! BEFORE returning the response.")
  (resume-session [this req]
    "Reattach to the session at its tip without replay."))

(defprotocol IAcpSessionCatalog
  "session/list, session/delete, session/close (sessionCapabilities; ACP-LIST-*)."
  (list-sessions [this req] "Return ListSessionsResponse; :sessions is [] when nothing matches, never nil.")
  (delete-session [this req] "Delete a session. Return {} or an error value.")
  (close-session [this req] "Cancel any turn and free the session. Return {}."))

(defprotocol IAcpPrompter
  "session/prompt and the session/cancel notification (ACP-PROMPT-*, ACP-CANCEL-*)."
  (prompt [this req emit!]
    "Run one turn. emit! each session/update. Return PromptResponse with a
    stopReason (see propolis.core.lifecycle/acp-stop-reasons); a cancelled turn
    returns stopReason \"cancelled\".")
  (cancel [this notif]
    "Handle session/cancel. A notification: the return value is never sent."))

(defprotocol IAcpConfigurable
  "session/set_mode and session/set_config_option."
  (set-mode [this req] "Return {} or an error value.")
  (set-config-option [this req] "Return SetSessionConfigOptionResponse or an error value."))

(defprotocol IAcpAuthenticator
  "authenticate and logout."
  (authenticate [this req] "Return {} or an error value (-32000 auth required on failure).")
  (logout [this req] "Return {}."))

(defprotocol IAcpSessionOptions
  "session/options (sessionCapabilities.options). An agent that implements it
  also accepts configOptions on session/new, load and resume."
  (session-options [this req]
    "req: SessionOptionsRequest. Return SessionOptionsResponse, the options a
    session would start with. Creates, resumes and changes no session, and
    emits no update. An unknown :sessionId is :acp/resource-not-found; the
    session need not be active on this connection."))

(defprotocol IAcpSessionTitler
  "session/set_title (sessionCapabilities.title)."
  (set-title [this req]
    "req: {:sessionId :title}. Store the title and return {:title stored},
    which may be a normalized form of the one sent. An unknown session is
    :acp/resource-not-found with data.sessionId: assoc :data {:sessionId ..}
    on the error value, because the :data option of errors/error makes a
    vector. A title the agent refuses is :jsonrpc/invalid-params."))

(defprotocol IAcpAuthStatus
  "auth/status (agentCapabilities.auth.status)."
  (auth-status [this req]
    "Return AuthStatusResponse {:state .. :accounts?}. Read-only, and never
    :acp/auth-required: a client asks to learn whether it must sign in."))

;; ---------------------------------------------------------------------------
;; Client side: what an agent may call back on the editor, only when the
;; client advertised the matching clientCapabilities (ACP-CLIENTCAP-*)

(defprotocol IAcpPermissionGate
  (request-permission [this req] "session/request_permission -> RequestPermissionResponse."))

(defprotocol IAcpFileSystem
  (read-text-file [this req] "fs/read_text_file; path absolute, line 1-based.")
  (write-text-file [this req] "fs/write_text_file."))

(defprotocol IAcpTerminals
  (create-terminal [this req] "terminal/create -> {:terminalId ..}.")
  (terminal-output [this req] "terminal/output.")
  (release-terminal [this req] "terminal/release.")
  (wait-for-exit [this req] "terminal/wait_for_exit.")
  (kill-terminal [this req] "terminal/kill."))

(defprotocol IAcpElicitor
  (elicit [this req] "elicitation/create -> ElicitationResponse."))

(defprotocol IAcpAuthStatusListener
  "auth/status_update, a notification an agent that advertises
  agentCapabilities.auth.status may send at any time after initialize."
  (auth-status-changed [this notif]
    "notif: AuthStatusUpdateNotification, the whole new status. The return
    value is never sent."))

;; ---------------------------------------------------------------------------
;; Protocol methods: either peer

(defprotocol IAcpRequestCanceller
  "$/cancel_request: either peer asks the other to cancel one of its pending
  requests. Best effort: the cancelled request is still answered, with -32800
  (:acp/request-cancelled) when the cancel won, or normally when it lost the
  race. Separate from IAcpPrompter/cancel (session/cancel ends a turn)."
  (cancel-request [this notif]
    "notif: CancelRequestNotification {:requestId id}, id the JSON-RPC id
    (string, integer or null) of the request to cancel. A notification: the
    return value is never sent; an unknown or finished id is ignored."))
