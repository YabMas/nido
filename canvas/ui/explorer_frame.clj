(ns canvas.ui.explorer-frame
  "Self-spec: `nido.ui.explorer-frame` — what a frame on fukan's explorer is answered with."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.design.explorer :as explorer]
            [canvas.ui.person-key :as person-key]
            [fukan.common.typing.malli]))

(Module ui-explorer-frame
  "The answers a page's frame on an explorer gets, whichever slice holds the explorer.

   HIDES that the explorer's own page is given a script that loads the frame again when a request
   of its finds the explorer ended, and that a notice asking again stands in for the explorer until
   it serves. Every answer is held by the browser as a page of no origin."
  (Operation notice
    "A page standing in for the explorer, saying why, and asking again shortly where told to."
    {:signature [:=> [:catn [:text :any] [:refresh? :boolean]] :map]})
  (Operation answer
    "Forward a request to an explorer, which counts as its use, or answer the notice for where it
     is: starting, ended and so started again, or failed."
    {:signature [:=> [:catn [:handle [:maybe :map]]
                            [:ask [:map [:path :string] [:query-string [:maybe :string]] [:what :string] [:again! fn?]]]]
                 :map]
     :delegates [explorer/address explorer/used! person-key/as-guest person-key/whole person-key/withheld?]}))
