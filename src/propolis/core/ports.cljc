(ns propolis.core.ports
  "Ports shared by every protocol context (std01 section 3.4). Role-sized: an
  implementation holds only the ports it serves, and capability flags are
  derived from what it satisfies (see propolis.core.capability).

  Every port method returns plain data: a value, or an error value from
  propolis.core.errors/error. No exceptions and no Result type cross the seam.
  This ns ships no implementations.")

(defprotocol IAgentDescriptor
  "Who the agent is and what it can do."
  (descriptor [this]
    "Return the agent's self-description as wire data: the A2A AgentCard map
    (served at /.well-known/agent-card.json), or the ACP InitializeResponse
    capabilities. Capability flags in it must come from the ports this value
    satisfies, never be hand-set."))

(defprotocol IContentCodec
  "Which content an agent accepts, so a request can be refused up front with
  A2A ContentTypeNotSupported or an ACP prompt-capability check."
  (supports-media? [this media-type]
    "True when this agent can consume content of `media-type` (a MIME string)."))
