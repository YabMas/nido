(ns canvas.platform.occupancy
  "Self-spec: `nido.platform.occupancy` — whether somebody is in a session, read by the core from the
   clutch's running containers."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.vocab.claim :refer [Claim]]
            [fukan.common.typing.malli]))

(Module platform-occupancy
  "Whether somebody is in a session: read from the clutch's running containers, each inside its own.

   HIDES the listing, the script and its lines, and which processes are nido's own."
  (Claim vacant-only-when-every-container-was-read
    "occupancy answers :vacant only when every running container of the clutch that mounts the session's worktree or home, but the one that asks, was read whole and shows nobody or has ended: no process in the session's own container but the runtime's init and the image's own above its supervisor, what the supervisor started and what nido itself runs in under own-exec's mark, which only asks, no chat container working in the worktree, no process elsewhere standing in the worktree or the home but what the first process of a container that runs nido alone started and nido's own exec so marked, and no connection to a port the session's nREPL is recorded to listen on."
    {:evidence "test" :reads [platform-occupancy occupancy somebody] :kind "guarantee" :source "judged"})
  (Claim unread-is-never-vacant
    "Whatever occupancy could not read — the listing, a container that runs and did not answer or into which the runtime was still starting something each time it was read, a process not nido's own whose directory was refused, where the nREPL of a session whose container runs listens, where that is not recorded — makes its answer :unknown unless somebody was seen, which is answered :occupied."
    {:evidence "test" :reads [platform-occupancy occupancy somebody read-script] :kind "guarantee" :source "judged"})
  (Claim nidos-own-exec-is-told-by-its-root
    "A process counts as nido's own exec only where it has no parent in its container, is not the container's first, carries own-exec's mark as a whole entry of its environment and has run no longer than the mark says; what it started counts with it only while it descends from it. The mark inherited by any other process excuses nothing: a program that outlives the exec that started it, an exec past its deadline, or one own-exec was told works there, a setup step among them, is judged as any other process is. The mark is read by the probe as its container's own user, whom own-exec holds every marked exec to."
    {:evidence "test" :reads [platform-occupancy script read-script somebody] :kind "guarantee" :source "judged"})
  (Claim who-works-in-a-session-has-a-process-there
    "Whoever is working in a session has, in a running container of its clutch, a process the session's supervisor did not start, one standing in its worktree or home, or a connection to its nREPL."
    {:evidence "round" :reads [platform-occupancy occupancy] :kind "assumption" :source "judged"})
  (Operation script "The shell that says who runs in the container it is run in, read from a /proc. Pure."
    {:signature [:=> [:catn [:proc :string]] :string]})
  (Operation read-script
    "What the script printed: its own pid, the processes and the ports connected to; nil unless whole. Pure."
    {:signature [:=> [:catn [:out [:maybe :string]]]
                 [:maybe [:map [:self :int] [:processes [:map-of :int :map]] [:ports [:set :int]]]]]})
  (Operation somebody
    "Who one container's reading shows in a session: somebody, not to be told, or nil for nobody. Pure."
    {:signature [:=> [:catn [:q :map] [:container :map] [:reading :map]]
                 [:maybe [:map [:seen :keyword] [:why :string]]]]})
  (Operation occupancy
    "Whether anybody but nido's own is in the session at a worktree and a home: vacant, occupied or
     unknown, and why. The container that asks is left out."
    {:signature [:=> [:catn [:call fn?] [:at :map] [:q :map]]
                 [:map {:closed true} [:seen [:enum :vacant :occupied :unknown]] [:why {:optional true} :string]]]
     :delegates [script read-script somebody]}))
