(ns canvas.claims.amender-canvas
  "The claims the amender-canvas design (workstream ws-20261127-ce17f2) commits nido to,
   declared where they live on. Each Claim's name is the claim's id, its docstring the statement,
   and its :reads the elements it is about — the three the design record states, which the
   landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.core.domain :refer [code-held core-domain decide]]
            [canvas.core.executor-claude :refer [executor-claude]]
            [canvas.core.provision :refer [core-provision]]
            [canvas.design.check :refer [design-check elements]]))

(Claim load-error-names-its-cause
  "When a listing fails because a canvas namespace does not load, the error design-check hands its caller names the namespace and form that does not load (for a duplicate, that the module authors two instances of one name), not only the first namespace whose load failed."
  {:evidence "test" :owner design-check :reads [design-check] :kind "guarantee" :source "judged"})

(Claim held-turns-write-only-the-declaration
  "While code-held answers :design-not-cleared, every unit turn starts with :read-only? set, plus :writable as the declaration dirs its session's :up recorded. Its file-editing tools are admitted for a path under one of those dirs and denied for every other path inside its working copy. A session that recorded none (an unmodelled project, or one provisioned before this change) is held exactly as today. code-held still reads only the activation, design, clearance and retraction entries, and no grant bears on it."
  {:evidence "test" :reads [code-held decide executor-claude] :kind "guarantee" :source "judged"})

(Claim core-knows-no-canvas
  "The core reads no project's design configuration. The declaration dirs reach it only as opaque absolute paths in the provision verb's :up result, and no nido.core. or nido.executor. namespace requires a nido.design. one."
  {:evidence "round" :reads [core-domain core-provision] :kind "guarantee" :source "judged"})
