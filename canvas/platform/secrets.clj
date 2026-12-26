(ns canvas.platform.secrets
  "Self-spec: `nido.platform.secrets` — where a clutch's named credential is kept.

   A credential belongs to the clutch whose home this process reads: a file under the home's
   secrets/ on a host, and in nido's runtime one on the clutch's secrets volume, which only its
   core, intake, dashboard and cli mount — that placement, not the file's mode, is what keeps it
   from a Job or a session, which run as the same user; they are handed what they need by name
   when the core starts them. Nothing in the runtime reads a host's Keychain; the host carries a
   credential in once, by value on stdin."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.platform.core :as core]))

(Module platform-secrets
  "Where a clutch's named credential is kept."
  (Operation read-secret
    "The current clutch's credential stored under `service`, or nil when there is none."
    {:signature [:=> [:catn [:service :string]] [:maybe :string]]
     :delegates [core/nido-root]})
  (Operation secret-path
    "The file the current clutch's credential `service` is kept in, where this process reaches the
     clutch's secrets, else nil."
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
    "Forget the current clutch's credential `service`: its file removed, as {:exit :err}."
    {:signature [:=> [:catn [:service :string]] :map]
     :delegates [core/nido-root]}))
