(ns canvas.ui.held
  "Self-spec: `nido.ui.held` — the readings the dashboard's pages show, held between requests and
   renewed beside them."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.vocab.claim :refer [Claim]]
            [fukan.common.typing.malli]))

(Kind Taken
  "When a held value was taken, and how its renewal stands: :at the epoch ms its reading began, nil
   before the first; :began the same moment on the process's monotonic clock, which orders it
   against an act of the process; :old? once that is long past the reading's interval; :failed,
   why the newest attempt to renew it failed, absent once one succeeds. With neither a time nor a
   failure the first reading is still under way.

   HIDES nothing — a value."
  [:map [:at [:maybe :int]] [:began {:optional true} :int] [:old? {:optional true} :boolean] [:failed {:optional true} :string]])

(Module ui-held
  "The newest value of each reading a page shows, held between requests and renewed beside them.

   HIDES the held values, the one renewal a reading may have running, the bound on it, and the
   clocks an age is told by. It knows no reading: its caller names each, with how often it is
   renewed, how long a renewal may take and what takes it."
  {:child [Taken]}
  (Operation newest
    "The value held of a reading and when it was taken, at once, nil before its first; its renewal
     started in the background when the reading is due one and none runs."
    {:signature [:=> [:catn [:k :any] [:reading :map]]
                 [:tuple :any Taken]]})
  (Claim request-never-waits-on-a-reading
    "newest answers from the value held and never waits for a reading: a request that finds a reading due starts at most one renewal, in the background, and only a request starts one, so a reading nobody asks for is not taken."
    {:evidence "round" :reads [newest ui-held] :kind "guarantee" :source "judged"})
  (Claim failed-renewal-is-told
    "A renewal that throws, or does not end within its reading's bound, has failed: the value held keeps its own time, the failure and why are told beside it until a renewal succeeds — so a value whose renewal keeps failing never reads as merely old — and the next request after the reading's interval starts another, so a renewal that never returns does not end the reading's renewal. What a renewal answers after its bound is dropped."
    {:evidence "round" :reads [newest Taken ui-held] :kind "guarantee" :source "judged"}))
