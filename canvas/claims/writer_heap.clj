(ns canvas.claims.writer-heap
  "The claims keeping what the core's writer holds in memory to its streams' states: the command
   keys and AccountingRows it held besides — every one ever committed, 96,385 keys and 7,665 rows
   on the mothership — live in the log and in control, read where they are kept.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.core.store :as store]))

(Claim command-key-read-from-the-log
  "Whether a command key committed, and where, is read off the log's index on its :tx-meta row's key; the store holds no command key in memory."
  {:evidence "test" :owner store/core-store :reads [store/command-position store/command-outcome] :kind "guarantee" :source "judged"})

(Claim accounting-rows-are-the-logs
  "The AccountingRows a store answers are exactly those a fold of its log gives, over the rows the migration kept beside the log (accounting.edn) for the history it carried, whose transactions fold no row of their own: control holds them through a position it names, written with that position in one control transaction once the log holds the commit; whatever control does not hold yet — a crash between the two writes, a write control refused, a release that wrote none — is written when the store opens or by the next commit, oldest first, and read pending meanwhile; a row is amended only past the position, so no amendment is counted twice; and a reader writes nothing to control and answers the fold of the log as it stood when it opened."
  {:evidence "test" :owner store/core-store :reads [store/accounting store/open store/open-reader] :kind "guarantee" :source "judged"})

(Claim accounting-reads-never-wait-on-commits
  "Reading AccountingRows, and the Enclosures read from them, never takes the lock a commit holds: a read waits on no commit and no commit waits on a read; and a read for a stream's key prefix decodes that stream's rows alone."
  {:evidence "test" :owner store/core-store :reads [store/accounting store/enclosures store/commit!] :kind "guarantee" :source "judged"})
