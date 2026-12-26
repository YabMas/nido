(ns canvas.platform.claude-accounts
  "Self-spec: `nido.platform.claude-accounts` — the Claude accounts a clutch's Job containers run
   their agents under, and which one a call goes to.

   A container reads no Keychain, so each account's setup-token is a credential of the clutch
   (platform-secrets) and the container's agent is handed the current one's. Accounts rotate by
   themselves: one whose usage limit refused a call is spent until the limit resets, one whose
   token was refused until a person adds it again, and a call goes to the person's choice unless it
   is spent, else to the first unspent account in the order they were added."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.platform.secrets :as secrets]))

(Module platform-claude-accounts
  "The Claude accounts a clutch's Job containers run their agents under, and the rotation rule.

   HIDES where the tokens are kept and the rotation rule."
  (Operation add!
    "Keep `token` as account `account`'s, whitespace trimmed, and list the account; it becomes
     current where none is. Adding it again replaces its token and clears its being spent."
    {:signature [:=> [:catn [:account :string] [:token :string]]
                 [:or [:map [:added :string]] [:map [:refused :string]]]]
     :delegates [secrets/store-secret!]})
  (Operation remove!
    "Stop listing account `account` and forget its token: its secret removed, not blanked."
    {:signature [:=> [:catn [:account :string]] [:or [:map [:removed :string]] [:map [:refused :string]]]]
     :delegates [secrets/delete-secret!]})
  (Operation use!
    "Make account `account` the person's choice, its being spent cleared."
    {:signature [:=> [:catn [:account :string]] [:or [:map [:current :string]] [:map [:refused :string]]]]})
  (Operation for-call
    "The account a container's agent runs under at `now`, with its token where this process reads
     the clutch's secrets: the person's choice unless it is spent, else the first unspent account;
     nil where none can take the call."
    {:signature [:=> [:catn [:now :int]] [:maybe [:map [:account :string] [:token {:optional true} :string]]]]
     :delegates [secrets/read-secret]})
  (Operation token-of
    "An account's token, where this process reads the clutch's secrets; nil otherwise. What the
     core hands the container it starts for an account a Job names."
    {:signature [:=> [:catn [:account [:maybe :string]]] [:maybe :string]]
     :delegates [secrets/read-secret]})
  (Operation spent!
    "Mark account `account` spent until `until` (nil until a person acts), because of `why`."
    {:signature [:=> [:catn [:account :string] [:until [:maybe :int]] [:why :string]] :nil]})
  (Operation listing
    "Every listed account at `now`: whether it is the person's choice, whether a call now would go
     to it, and while it is spent, until when and why."
    {:signature [:=> [:catn [:now :int]] [:sequential :map]]})
  (Operation refusal-of
    "How a call's report says its account refused it — its usage limit, spent until it resets, or
     its token — or nil: read only from what the claude CLI itself reported (its rate-limit event,
     the API error it sets on its own events), never from text an answer, a tool or a log line
     holds."
    {:signature [:=> [:catn [:report :map]] [:maybe [:map [:until [:maybe :int]] [:why :string]]]]}))
