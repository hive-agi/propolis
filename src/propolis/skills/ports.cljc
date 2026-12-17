(ns propolis.skills.ports
  "The port a skill catalog is read through, in the propolis ports style
  (std01 section 3.4): role-sized, plain data in and out, error values
  (propolis.core.errors) instead of exceptions, no implementation here.

  An adapter owns the roots, the filesystem (or a pack in a jar, or a
  remote store), symlink policy, caching and digests: bb-mcp serves skill
  directories, hive-mcp its seed pack, the Go CLI its installed packs. A
  SEP-2640 handler (propolis.mcp.skills) and a validator
  (propolis.skills.spec) consume the same port.")

(defprotocol ISkillSource
  "Lists skills and reads their files."
  (list-skills [this]
    "Every skill this source serves, sorted by uri, as SEP-2640 Skill maps:
    {:uri \"skill://<path>/SKILL.md\" :frontmatter {string any}
     :resources [{:uri :digest \"sha256:<hex>\" :size n}] | \"dynamic\"}.
    Each entry's frontmatter passed propolis.skills.spec/problems; a skill
    that did not is left out (the adapter says why in its own log). [] when
    there are none, never nil. An error value when the catalog cannot be
    built (:jsonrpc/internal-error).")
  (read-skill-file [this uri]
    "The bytes of the listed file `uri` as resources/read contents:
    {:uri :mimeType? :text} for UTF-8, {:uri :mimeType? :blob base64}
    otherwise, its digest and size equal to the manifest's. nil when `uri`
    is not a listed file. An error value when the file changed since it was
    listed, or cannot be read (:jsonrpc/internal-error)."))
