(ns canvas.session.fleet
  "Self-spec: `nido.session.fleet` — what the running sessions cost, and which nobody is driving."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.record.state :refer [Path]]
            [canvas.session.state :as sstate]
            [canvas.vocab.claim :refer [Claim]]
            [fukan.common.typing.malli]))

(Module session-fleet
  "The memory arithmetic behind deciding whether to boot another session, and which idle one to
   reclaim.

   A session is up while the registry names its container and that container's heartbeat is
   fresh — one a crash, a reboot or a dockerd restart left stopped is not; what each container holds is handed
   in by the caller — the collector's newest reading of it, off Metrology — since this band may
   not read Metrology itself. Every signal can FAIL to answer, and that is modelled rather than
   papered over: `signals-ok?` says whether the snapshot is trustworthy, and a candidate is only a
   candidate when the transcripts and the usage reading both answered. Reclaiming a session
   because a signal was silent is how you kill the one somebody was using.

   HIDES where machine memory is read: through platform-host, from the runtime's /proc/meminfo
   (MemTotal, and MemTotal less MemAvailable as what is in use — the reading the admission gate
   admits against)."
  (Operation machine-bytes "Physical RAM, or nil when it cannot be read."
    {:signature [:=> [:catn] [:maybe :int]]})
  (Operation in-use-bytes "What the machine has committed right now."
    {:signature [:=> [:catn] [:maybe :int]]})
  (Operation session-homes "Worktree to session-home, from the registry."
    {:signature [:=> [:catn] :map]})
  (Operation transcripts-available? "Whether Claude Code's transcripts can be read at all."
    {:signature [:=> [:catn] :boolean]})
  (Operation agent-last-seen
    "When an agent last wrote a conversation begun in or below a session's worktree or home: the
     newest of Claude Code's transcripts and Codex's rollouts, both listed once and handed in."
    {:signature [:=> [:catn [:worktree Path] [:home Path] [:seen :map]] [:maybe :int]]})
  (Operation candidate?
    "Whether nobody appears to be driving a session. Only answers yes when the signals that
     would have said otherwise actually answered."
    {:signature [:=> [:catn [:row :map] [:signals :map]] :boolean]})
  (Operation signals-ok? "Whether every probe answered for this snapshot."
    {:signature [:=> [:catn [:rows [:vector :map]]] :boolean]})
  (Operation snapshot
    "Every session up in the runtime, what its container holds — of the {container-name bytes}
     handed in, unknown without it — and what has touched it. Up is by the container's heartbeat, or
     as the test handed in says."
    {:signature [:function [:=> [:catn] [:vector :map]]
                 [:=> [:catn [:usage [:maybe [:map-of :string number?]]]] [:vector :map]]
                 [:=> [:catn [:usage [:maybe [:map-of :string number?]]] [:up? fn?]] [:vector :map]]]
     :delegates [session-homes agent-last-seen transcripts-available?]})
  (Operation totals "What the fleet holds, and what one more would cost."
    {:signature [:=> [:catn [:rows [:vector :map]] [:project [:maybe :project/id]]] :map]
     :delegates [machine-bytes in-use-bytes]})
  (Operation over-budget? "Whether booting one more is projected to cross the budget."
    {:signature [:=> [:catn [:totals :map]] :boolean]})
  (Operation candidates "Sessions nobody appears to be driving, dearest first."
    {:signature [:=> [:catn [:rows [:vector :map]]] [:vector :map]]}))
