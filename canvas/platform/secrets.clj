(ns canvas.platform.secrets
  "Self-spec: `nido.platform.secrets` — where a clutch's named credential is kept.

   A credential belongs to the clutch whose home this process reads: a file under the home's
   secrets/ on a host. In nido's runtime it is on the clutch's secrets volume, which only its core,
   intake, dashboard, cli and what upgrades them mount, and belongs there to a user none of them runs
   as: they ask nido-keep for it by name, so none can open one by any path a Job leads it to. A Job
   or a session is handed what it needs by name when the core starts it. The time of a change is
   recorded where every container of the clutch writes, following no link there.
   Nothing in the runtime reads a host's Keychain; the host carries a
   credential in once, by value on stdin."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.platform.core :as core]
            [canvas.vocab.claim :refer [Claim]]))

(Module platform-secrets
  "Where a clutch's named credential is kept."
  (Claim no-link-leads-to-a-credential
    "A link a Job leaves where nido reads or writes leads none of nido's processes in the runtime to a stored credential, to read, replace or remove it: the clutch's secrets directory and its files belong to a user no container runs as, nor does a clutch come up as that user or as root, which no owner keeps out, and read-secret, store-secret! and delete-secret! reach them only by asking nido-keep by name, a program with that user's setuid bit whose directory is compiled in. A container started with no-new-privileges would give it no such bit and leave the clutch without any credential, so none of a clutch's that needs one is, and bring-up reads one before it starts a role and names that cause. The time of a change is recorded by replacing what lies in its place, never through a link there or in its directory's place, which is refused. It does not cover a program run inside a container that mounts the volume, which can ask nido-keep as nido does: that is why nido starts there no command a project declares and no program a repository names, a project's command typed in the cli being refused with the session to run it in; what a person starts there by hand is theirs. Nor does it cover a credential once handed to a Job or a session."
    {:evidence "round" :reads [platform-secrets read-secret store-secret! delete-secret! changed-at] :kind "guarantee" :source "judged"})
  (Claim none-is-not-unreadable
    "That there is no credential of a name for this process, that the name was refused and that a credential could not be read are three answers. read-secret answers nil for the first alone — the clutch keeps none, or a blank one, or this is a process of the runtime's that mounts no secrets volume — and throws for the others, saying which and why; whether one is there is never guessed from a place that may not be looked into; store-secret! and delete-secret! answer a non-zero exit with why for whatever they did not do."
    {:evidence "test" :reads [platform-secrets read-secret store-secret! delete-secret!] :kind "guarantee" :source "judged"})
  (Operation read-secret
    "The current clutch's credential stored under `service`, or nil when there is none; throws where
     it could not be read."
    {:signature [:=> [:catn [:service :string]] [:maybe :string]]
     :delegates [core/nido-root]})
  (Operation changed-at
    "When a credential was last given another value or removed, readable by every container of the
     clutch; nil where no change is recorded."
    {:signature [:=> [:catn [:service :string]] [:maybe :int]]
     :delegates [core/nido-root]})
  (Operation store-secret!
    "Store `value` as the current clutch's credential under `service`, replacing what was there,
     as {:exit :err}."
    {:signature [:=> [:catn [:service :string] [:value :string]] :map]
     :delegates [core/nido-root]})
  (Operation delete-secret!
    "Forget the current clutch's credential `service`, as {:exit :err}."
    {:signature [:=> [:catn [:service :string]] :map]
     :delegates [core/nido-root]}))
