(ns canvas.claims.board-refresh
  "The claims the board-refresh design commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :about the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.work :refer [board-stamp grouped]]
            [canvas.platform.io :refer [update-edn!]]
            [canvas.ui.surface :refer [ui-tui]]))

(Claim board-stamp-moves-with-what-grouped-reads
  "board-stamp returns a different value after any of these: a ledger entry appended, a workstream created, a session record written with new content, a review claim taken or released, a review loop's stream opened, appended to or ended, a holding review claim's lease ending, the session registry changed, or a project page's Notion facts changed. It is taken from each workstream's ledger as the core holds it, from the mtimes of its sessions/ directory and of each session's, from the record count of every review loop stream not ended and whether each review claim's lease still holds, and from the registry and Notion page facts as values, so it moves with any file created in, removed from or renamed within those sessions directories, whatever that file records, and two calls between which none of these happened and those values are unchanged return equal values. No run record and no lock file enters it."
  {:about [board-stamp grouped] :evidence "test" :reads [board-stamp grouped] :kind "guarantee" :source "judged"})

(Claim tick-rebuilds-only-on-change
  "A board tick rebuilds the board's rows when board-stamp differs from the value the last rebuild took, or when 30s have passed since that rebuild, and otherwise leaves the rows as they are; every other screen re-reads its rows every tick."
  {:about [ui-tui board-stamp] :evidence "test" :reads [ui-tui board-stamp] :kind "guarantee" :source "judged"})

(Claim update-edn-writes-only-change
  "update-edn! leaves an existing file untouched when f returns a value equal to the one it read, and writes it otherwise."
  {:about [update-edn!] :evidence "test" :owner update-edn! :reads [update-edn!] :kind "guarantee" :source "judged"})
