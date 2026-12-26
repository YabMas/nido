(ns canvas.core.follower
  "Self-spec: `nido.core.follower`, a derived relation's slice as a client of the core holds it, and the
   claim it owns."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]
            [canvas.core.api :as api]
            [canvas.libraries.murmur :as murmur]
            [canvas.vocab.claim :refer [Claim]]))

(Module core-follower
  "A part of what the core derives, held in a client's process as the core has it: the rows of a slice
   of one derived relation, first the whole, then each change as it is made. What a surface that shows
   such a part reads.

   HIDES the connection to the core, when the whole is sent again, and how the rows held are known to
   be the core's."
  (Operation follow!
    "Follow a slice of a derived relation on a thread of its own, answering at once."
    {:signature [:=> [:catn [:opts :map]] :map]
     :delegates [api/connect api/follow api/next-message api/disconnect murmur/apply-message]})
  (Operation held
    "The rows a follower holds, at which position, and how they stand: current, or why not and since
     when."
    {:signature [:=> [:catn [:follower :map]]
                 [:map [:pos :int] [:rows :map] [:standing [:map [:state :keyword]]] [:at [:maybe :int]] [:wrong [:maybe :map]]]]})
  (Operation stop!
    "Stop following."
    {:signature [:=> [:catn [:follower :map]] :nil]})
  (Claim a-follower-says-when-its-rows-are-not-current
    "What core-follower holds is said to be current only while the core tells it of every change; once its connection has ended, the core cannot serve the relation, or a commit has waited longer than the bound core-policy states to be worked into it, it goes on holding the rows it had, says since when they are not current, and asks again until the core serves it. It tells apart a core that does not answer, one that is behind, one that is making the rows from its log, with how far it is, and one that could not make them, with why. Rows that turn out not to be the core's are replaced whole, after a wait that grows to a bound while it goes on happening; where the whole itself has arrived, as often in a row as core-policy states, as other rows than were sent, the follower asks for no other while its connection lasts, holds the last as rows that are wrong, with why, and changes them as the core tells, until a digest of the core's agrees with them. Both the follower and the core's own status say how often that was."
    {:evidence "test" :kind "guarantee" :source "judged"}))
