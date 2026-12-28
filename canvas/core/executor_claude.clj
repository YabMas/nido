(ns canvas.core.executor-claude
  "Self-spec: `nido.executor.claude`, a module of the target coordination core (the
   nido-archetecture-review design). Its claims are in canvas.claims.core-target."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Module executor-claude
  "The Claude Code executor: a turn is one `claude -p` run, detached from the
   daemon, with nido's ask tool, a PreToolUse hook that defers the ask, and `--resume`
   to deliver a resolution. A
   turn whose run ended without an outcome is taken back as the outcome failed,
   never resumed. A run following one the host refused resources to starts a new conversation,
   as a first does, rather than resuming. A first run whose spec names images is prompted on stdin, as one stream-json
   user message: the instructions, then one image block per image, read from the image store.
   A prompt too long for one argument goes in the same way.
   Every run is supervised, and the supervisor ends Claude and everything it started at the first
   deferred call: Claude otherwise stays alive past a deferral while a background task of its runs,
   and the task's end wakes the agent past its ask. A run woken past its ask anyway is still :asked,
   and its resumption gives the resolution as a prompt, since no call is left to re-offer.
   A spec's :read-only? is honoured by a hook that denies a file edit into the working copy, and
   admits one under the spec's :writable dirs — opaque paths it never interprets.
   A run whose working directory is a session's worktree is handed the briefing that session's
   bring-up wrote at the worktree's root (AGENTS.override.md: its services' hosts, ports and
   exports, its rules), appended to its system prompt — Codex reads that file there itself.
   A run in a container is handed the current Claude account's token, the account named in its
   executor state, and an account that refused it is marked spent once its outcome says so.

   It is also Claude's side of coordinator-agent's one-shot call: a call given as nido's data —
   prompt, answer schema, tools profile, readable and writable dirs, model tier, resume handle —
   becomes one `claude --print` command line that loads none of a session's local settings, and
   the stream it leaves is read back as the call's report: its answer, its resume handle, why it
   could not run, the tool calls it made and the reads it was refused.
   Every profile keeps the call's conversation as a transcript, the read-only one a reviewer runs
   on included, so every Claude conversation nido launches is in the provider's logs.

   HIDES everything Claude-specific: flags, the permission policy passed on every run, the stream format, session
   ids, model names, and the hook protocol: its hooks report to it and to no other
   module."
  (Operation executor
    "The Claude Code executor, for the turn port."
    {:signature [:=> [:catn [:opts :map]] :map]})
  (Operation tokens
    "The tokens an Attempt's stream-json output records it spent, by model and kind: each message
     once, by its id, a subagent's among them — what its Job's AccountingRow carries."
    {:signature [:=> [:catn [:attempt [:map [:stdout :string]]]] [:map-of :string [:map-of :keyword :int]]]})
  (Operation settled?
    "Whether an Attempt's output is at rest at a final answer, held by no background task it waits
     for: its stdout, as the launcher kept it, and its directory, where the Stop hook records the
     tasks it waits for."
    {:signature [:=> [:catn [:attempt [:map [:dir :string] [:stdout :string]]]] :boolean]})
  (Operation stop-decision
    "The Stop hook's answer: block once per background task still running to ask whether it is
     awaited or left over, and record as awaited one the model ended again over."
    {:signature [:=> [:catn [:run-dir :string] [:event :map]] [:maybe :map]]})
  (Operation hook-decision
    "The PreToolUse hook's answer: allow the resolved call with its resolution; deny any other whose
     question breaks the form, the reason the instructions core-domain's ask-problems gives; defer
     the rest."
    {:signature [:=> [:catn [:run-dir :string] [:event :map]] :map]})
  (Operation call-argv
    "What runs one one-shot call: its command line, stdin and the files it needs."
    {:signature [:=> [:catn [:call :map]] :map]})
  (Operation report-of
    "The provider-neutral report `read-call` reads, of the stream-json text a call wrote."
    {:signature [:=> [:catn [:log [:maybe :string]]] :map]})
  (Operation read-call
    "A finished or running call's log as the call's provider-neutral report; with `from`, only what
     the log holds from that byte on — the one call that started writing there, in a log earlier
     calls appended to."
    {:signature [:function
                 [:=> [:catn [:log-path :string]] :map]
                 [:=> [:catn [:log-path :string] [:from :int]] :map]]})
  (Operation supervise
    "Run a Claude command line with its output passed through, ending it and everything it started
     at its first deferred call; answers the exit code."
    {:signature [:=> [:catn [:argv [:sequential :string]]] :int]}))
