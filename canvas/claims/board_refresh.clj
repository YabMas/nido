(ns canvas.claims.board-refresh
  "The claims the board-refresh design commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.work :refer [coordinator-work board-stamp grouped]]
            [canvas.platform.io :refer [platform-io update-edn!]]
            [canvas.ui.surface :refer [ui-tui]]))

(Claim tick-rebuilds-only-on-change
  "A TUI board tick rebuilds the board's rows when coordinator-work's board-stamp differs from the value the last tick to rebuild them took, or when 30s have passed since that tick, whatever else rebuilt them meanwhile, and otherwise leaves the rows as they are; every other screen re-reads its rows every tick."
  {:evidence "test" :owner ui-tui :reads [canvas.ui.surface/board-rows canvas.ui.surface/run-once] :kind "guarantee" :source "judged"})

(Claim update-edn-writes-only-change
  "update-edn! leaves an existing file untouched when f returns a value equal to the one it read, and writes it otherwise."
  {:evidence "test" :owner update-edn! :reads [update-edn!] :kind "guarantee" :source "judged"})
