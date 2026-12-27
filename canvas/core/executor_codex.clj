(ns canvas.core.executor-codex
  "Self-spec: `nido.executor.codex`, codex's provider adapter. Its claims are in
   canvas.claims.provider-adapters."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Module executor-codex
  "The codex adapter, for coordinator-agent's one-shot call only: codex runs no Turn. A call given
   as nido's data — prompt, answer schema, a read-only tools profile, the dirs it may read —
   becomes one `codex exec` command line, held to reading by the call's container or, where there is
   none, by codex's own sandbox, and the log it streams is read back as the call's report: its answer, why it could not run (quota, rate limit, credential,
   capacity, in the vendor's words), whether a command it ran failed, its token usage, and the
   conversation codex started, by the id its stream's `session id:` line prints. A run
   whose stream degenerates — a whitespace run or a line past any answer's size — is stopped by
   the adapter's own watch on its output, and reported so.

   HIDES everything codex-specific: its flags and sandbox, its output-schema and last-message
   files, its log format and the signatures of its vendor's refusals."
  (Operation call-argv
    "What runs one one-shot call: its command line, stdin and the files it needs."
    {:signature [:=> [:catn [:call :map]] :map]})
  (Operation read-call
    "A finished or running call's log as the call's provider-neutral report, naming as :session-id
     the conversation codex started when its stream printed one; with `from`, only what
     the log holds from that byte on — the one call that started writing there, in a log earlier
     calls appended to."
    {:signature [:function
                 [:=> [:catn [:log-path :string]] :map]
                 [:=> [:catn [:log-path :string] [:from :int]] :map]]})
  (Operation degenerate
    "Why a line of a running call's stream shows it degenerate, or nil."
    {:signature [:=> [:catn [:line :string]] [:maybe :keyword]]})
  (Operation concluded?
    "Whether a running call's stream ends in codex's own message rather than a command: it has said
     what it found and is writing its answer, which it does not stream, so a silence there is no
     stall."
    {:signature [:=> [:catn [:log-path :string]] :boolean]}))
