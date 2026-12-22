(ns canvas.claims.amender-canvas
  "The claims the amender-canvas design (workstream ws-20261127-ce17f2) commits nido to,
   declared where they live on. Each Claim's name is the claim's id, its docstring the statement,
   and its :reads the elements it is about — the three the design record states, which the
   landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.core.domain :refer [code-held core-domain decide]]
            [canvas.core.executor-claude :refer [executor-claude]]
            [canvas.core.provision :refer [core-provision]]
            [canvas.design.check :refer [design-check]]))

(Claim load-error-names-its-cause
  "When a listing fails because a canvas namespace does not load, the error design-check hands its caller names the namespace and form that does not load (for a duplicate, that the module authors two instances of one name), not only the first namespace whose load failed — whenever loading the changed canvas namespaces, then the one fukan named, each on its own traces a load error; where none can be traced (the trace times out, or every namespace loads on its own) it hands back fukan's own error unchanged."
  {:evidence "test" :owner design-check :reads [design-check] :kind "guarantee" :source "judged"})

(Claim held-turns-write-only-the-declaration
  "While code-held answers :design-not-cleared, decide starts every unit Job with :read-only? set, plus :writable as the declaration dirs its session's :up recorded — but the one Job its command marks as the rebase the unit owes, which starts as canvas.claims.auto-rebase/code-held-admits-the-rebase says; a session that recorded none (an unmodelled project, or one provisioned without them) is held read-only with no :writable. code-held reads only the activation, design, clearance and retraction entries, and no grant bears on it."
  {:evidence "test" :owner core-domain :reads [code-held decide] :kind "guarantee" :source "judged"})

(Claim held-turns-write-only-the-declaration-tools
  "In a :read-only? turn carrying :writable, the file-editing tools are admitted for a path under one of the :writable dirs and denied for every other path inside the turn's working copy."
  {:evidence "test" :owner canvas.core.executor-claude/hook-decision :reads [canvas.core.executor-claude/hook-decision] :kind "guarantee" :source "judged"})

(Claim core-knows-no-canvas
  "The core reads no project's design configuration: the declaration dirs reach it only as opaque absolute paths in the provision verb's :up result."
  {:evidence "round" :owner core-provision :reads [canvas.core.provision/parse-result canvas.core.provision/verb-argv] :kind "guarantee" :source "judged"})
