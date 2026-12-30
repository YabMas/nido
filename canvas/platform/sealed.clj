(ns canvas.platform.sealed
  "Self-spec: `nido.platform.sealed` — files nido writes where a Job could lead the write astray.

   Every container of a clutch runs as the same user, and a process that mounts the control volume
   also writes on the volumes every Job writes. So what lies on the control volume carries no write
   bit between writes, and what is written where Jobs write is made under a name nobody can guess
   and moved into place, through no link below the root it belongs to."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.vocab.claim :refer [Claim]]))

(Module platform-sealed
  "Files nido writes in its runtime where a link a Job leaves could lead the write elsewhere."
  (Claim no-link-names-what-nido-runs
    "A link a Job leaves where nido writes changes none of what says which image nido runs or which commit a release is built from: on the control volume the image records, the upgrades' records, each export once it is written, and the origin store between fetches carry no write bit but while nido's own writer of them has its turn, and no file of the store does even then: a fetch puts a new file in an old one's place, and the store's hooks and alternates stay closed to that too. Sealing a tree, deleting one or sweeping what runs left goes through no link in it, so nothing outside it changes its mode or goes. The writes whose text a Job can choose - an executor's files for a turn or a call, an Attempt's standard input, a file rendered into a worktree and the record of it - follow no link below their root: one in the file's place is replaced, one in a directory's is refused where it lies there as nido looks, just before it writes. A directory swapped for a link in the instant between leads that one file into another directory of the same volume, where any Job that writes the first can write as well, or an empty directory made on the way to wherever the link leads; the file itself never reaches the control volume. Nor does what the launcher writes of an Attempt while it lives, its usage and its refused forks among it, follow one in the file's place. It does not cover other writes nido makes in place where Jobs write: such a link can still lead one to a file of the control volume that is written as it runs (what ssh learned of hosts, a lock file, an export while it is being written, a ref a fetch has just moved, until that fetch ends), make a file there under the writer's own name, or lead it elsewhere on the volumes Jobs write anyway. Nor does it say anything of a program of the clutch's own that gives itself the write bit."
    {:evidence "test" :reads [platform-sealed store! unsealed make-repository! repository-unsealed seal-tree! write-below! make-parents-below!] :kind "guarantee" :source "judged"})
  (Operation write-new!
    "Write a file whole or not at all, through a name beside it nobody can guess; a link in its place
     is replaced."
    {:signature [:=> [:catn [:f :any] [:text :any]] :any]})
  (Operation make-parents-below!
    "Make the directories a file lies in below a root; throws where one is a link or no directory, or
     where the file is not below the root."
    {:signature [:=> [:catn [:root :any] [:f :any]] :any]})
  (Claim a-jobs-words-are-its-own
    "What the launcher kept of an Attempt - its output, its exit, its usage and its record - and what an executor kept beside it reach nido as the Job's words only from a regular file that lies there itself: read-text throws for a link or anything else in the file's place. A pipe put there in the instant after it was looked at holds its reader up for at most twenty seconds, and the file is then unread. A directory's place is not covered."
    {:evidence "test" :reads [platform-sealed read-text] :kind "guarantee" :source "judged"})
  (Operation read-text
    "The text of a file a Job wrote or could have, nil where there is none; throws for a link or no
     regular file, and for one longer than a caller allows."
    {:signature [:function [:=> [:catn [:f :any]] [:maybe :string]]
                 [:=> [:catn [:f :any] [:from :int]] [:maybe :string]]
                 [:=> [:catn [:f :any] [:from :int] [:most [:maybe :int]]] [:maybe :string]]]})
  (Operation write-below!
    "Write a file below a root, following no link that lies below it as nido looks, just before."
    {:signature [:=> [:catn [:root :any] [:f :any] [:text :any]] :any]
     :delegates [make-parents-below!]})
  (Operation unsealed
    "The answer of a function run while a directory can be written, alone and sealed again after where
     it lies on the control volume."
    {:signature [:=> [:catn [:dir :any] [:f fn?]] :any]})
  (Operation store!
    "Write a file in its directory unsealed, and leave it without a write bit on the control volume."
    {:signature [:=> [:catn [:f :any] [:text :any]] :any]
     :delegates [unsealed write-new!]})
  (Operation forget!
    "Delete a file store! wrote."
    {:signature [:=> [:catn [:f :any]] :any]
     :delegates [unsealed]})
  (Operation seal-tree!
    "Take the write bit from a directory of the control volume and all it holds."
    {:signature [:=> [:catn [:dir :any]] :any]})
  (Operation make-repository!
    "Where no whole bare git repository stands at a path, have a function make one beside it, which takes
     the path only once it is whole and, on the control volume, sealed; what a kill left half made goes."
    {:signature [:=> [:catn [:store :any] [:init fn?]] :any]})
  (Operation repository-unsealed
    "The answer of a function run while a bare git repository of the control volume can be fetched
     into, its configuration, hooks and alternates sealed all the same."
    {:signature [:=> [:catn [:store :any] [:f fn?]] :any]}))
