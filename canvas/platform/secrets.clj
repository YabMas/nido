(ns canvas.platform.secrets
  "Self-spec: `nido.platform.secrets` — where a clutch's named credential is kept on this host.

   A credential belongs to the current clutch. On a Mac it is a login-Keychain item whose service
   name carries the clutch's name, taken from platform-clutch. A host without a Keychain — a
   headless Linux box has no unlocked keyring for a daemon to read — keeps it in an owner-only
   file under the clutch's home's secrets/."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.platform.clutch :as clutch]))

(Module platform-secrets
  "Where a clutch's named credential is kept on this host."
  (Operation sh!
    "Shell out — a redef seam, so the Keychain verbs can be tested without a Keychain."
    {:signature [:=> [:catn [:args :any]] :map]})
  (Operation keychain?
    "Whether this host keeps credentials in the macOS Keychain. Wrapped so a test can pick."
    {:signature [:=> [:catn] :boolean]})
  (Operation read-secret
    "The current clutch's credential stored under `service`, or nil when there is none."
    {:signature [:=> [:catn [:service :string]] [:maybe :string]]
     :delegates [clutch/current]})
  (Operation store-secret!
    "Store `value` as the current clutch's credential under `service`, replacing what was there,
     as {:exit :err}."
    {:signature [:=> [:catn [:service :string] [:value :string]] :map]
     :delegates [clutch/current]})
  (Operation adopt-legacy-secrets!
    "Where there is a Keychain, move the legacy home's item of each named service, whose name
     carries no clutch, to the item named for the mothership: store it, read it back, and only then
     remove the legacy item. It answers as data, never by throwing: [:moved {:moved :failed}], the
     services moved and, for each whose copy failed or did not read back, why — that one keeping
     its legacy item while every other is moved. An item already moved is left, so a re-run
     completes a cut-off or failed move. It answers [:refused {:why}] when the current clutch is not
     the mothership; adopt alone calls it, in a child acting for the mothership. Elsewhere it moves
     nothing: the files moved with the home."
    {:signature [:=> [:catn [:services [:sequential :string]]]
                 [:or [:tuple [:enum :moved] [:map [:moved [:sequential :string]]
                                                   [:failed [:map-of :string :string]]]]
                      [:tuple [:enum :refused] [:map [:why :string]]]]]
     :delegates [sh! keychain? read-secret store-secret! clutch/current]}))
