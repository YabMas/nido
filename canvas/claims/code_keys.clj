(ns canvas.claims.code-keys
  "The claims code-keyed invalidation (L2b F4) commits nido to: what moves a namespace's code key,
   and that a release records them as its image is built, for the core to start its readings'
   engine with (release-code-keys)."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.core.code-key :as ck]
            [canvas.core.readings :as readings]
            [canvas.core.release :as release]
            [fukan.common.typing.malli]))

(Claim code-key-moves-with-its-closure
  "A namespace's code key moves whenever the source of a namespace in its closure changes, or the dependency pins do, and moves for no other change of source; its closure, read off the source as text, holds at least itself and, transitively, every namespace of the tree it requires and every one a literal symbol names to a require or a resolve, however the call is named, rebound or aliased — since every symbol in its code, quoted or not, that names a namespace of the tree or is qualified by one is read as an edge, off the tokens alone — and may hold more: the reading over-counts (quoted data, a form the reader would discard, a vector read as a prefix list), which only moves a key needlessly, and never misses a require or a literal-symbol resolve; what a line comment or a string holds is no code; the pins are the deps.edn and bb.edn dependency maps, and the source and deps.edn of each library they reach by :local/root, each library named by where it lies, so the order a map is written in moves nothing; a test asserts each, on a synthetic tree and on nido's own."
  {:evidence "round" :owner ck/core-code-key :reads [ck/graph ck/closure ck/code-keys ck/pins] :kind "guarantee" :source "judged"})

(Claim release-records-code-keys
  "record-release-facts!, run as a release image is built, writes every namespace's code key, computed over the release's own tree, into the release's source, and release-code-keys reads them back, or answers nil for a release built before releases recorded them."
  {:evidence "round" :owner release/core-release :reads [release/record-release-facts! release/release-code-keys] :kind "guarantee" :source "judged"})

(Claim local-library-coordinates-are-pinned
  "A library a tree reaches by :local/root is pinned by its own deps.edn as well as its source, so changing a dependency coordinate that library declares changes the pins and every namespace's code key; a test asserts it."
  {:evidence "round" :owner ck/pins :reads [ck/pins] :kind "guarantee" :source "judged"})

(Claim unfollowed-resolve-found-conservatively
  "code-key's unfollowed names every place a source names requiring-resolve, resolve, ns-resolve, find-var or require, under any qualifier, other than as the head of a call handed only literal symbols, qualified for a resolve, requiring-resolve or find-var — a call given a symbol computed at run time or an unqualified one, looked up in whatever *ns* is bound to, the name passed as a value, rebound or renamed in an ns form, or in quoted data — with the top-level definition it stands in; what it cannot read as literal it names, so it over-counts and never misses; a test asserts each case."
  {:evidence "round" :owner ck/unfollowed :reads [ck/unfollowed] :kind "guarantee" :source "judged"})

(Claim readings-reach-no-io
  "readings' check refuses a tree whose declared reading's closure holds a namespace the declaration names as I/O (by name or prefix), naming the path its edges take there, or a resolve code-key's scanner cannot follow — a runtime value unquoted into a syntax quote, (requiring-resolve `~s), among them — outside a function the declaration exempts, or a root the tree does not hold; a tree with no readings declaration is never refused; record-release-facts! throws the refusal of a refused release, so its image is never built; a test asserts each, on synthetic trees and on nido's own, whose declared readings (ws-state, parse, standing, pipeline, board) pass."
  {:evidence "round" :owner readings/core-readings :reads [readings/check readings/refusals readings/declaration] :kind "guarantee" :source "judged"})

(Claim murmur-resolve-exemption-sound
  "The resolves nido's readings declaration exempts — murmur.vocab's resolve-fn! and murmur.ops' select-plan — resolve only the qualified symbols a vocabulary declares as its functions, the declaration's own; where the vocabulary declares :code, the namespace of every function a relation, the admission or the residency names is keyed, and the :path-resolver's for each base relation holding a path — otherwise it is in no relation's hash, since resolving a path is a reader's act and no part of a derivation; without :code a relation's hash moves with its declared :version, as Murmur's vocabulary documents; the exemption is declared data naming each function, never a namespace test inside the check, and any other unfollowed resolve in murmur is refused; a test asserts both."
  {:evidence "round" :owner readings/refusals :reads [readings/refusals] :kind "guarantee" :source "judged"})
