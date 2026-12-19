(ns canvas.claims.code-keys
  "The claims code-keyed invalidation (L2b F4) commits nido to: what moves a namespace's code key,
   and that a release records them at install."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.core.code-key :as ck]
            [canvas.core.release :as release]
            [fukan.common.typing.malli]))

(Claim code-key-moves-with-its-closure
  "A namespace's code key moves whenever the source of a namespace in its closure changes, or the dependency pins do, and moves for no other change of source; its closure, read off the source as text, holds at least itself and, transitively, every namespace of the tree it requires and every one a literal symbol names to a require or a resolve, however the call is named, rebound or aliased — since every symbol in its code, quoted or not, that names a namespace of the tree or is qualified by one is read as an edge, off the tokens alone — and may hold more: the reading over-counts (quoted data, a form the reader would discard, a vector read as a prefix list), which only moves a key needlessly, and never misses a require or a literal-symbol resolve; what a line comment or a string holds is no code; the pins are the deps.edn and bb.edn dependency maps, and the source and deps.edn of each library they reach by :local/root, each library named by where it lies, so the order a map is written in moves nothing; a test asserts each, on a synthetic tree and on nido's own."
  {:evidence "round" :owner ck/core-code-key :reads [ck/graph ck/closure ck/code-keys ck/pins] :kind "guarantee" :source "judged"})

(Claim release-records-code-keys
  "install-release! writes every namespace's code key, computed over the release's own tree, into the release, and release-code-keys reads them back, or answers nil for a release installed before releases recorded them."
  {:evidence "round" :owner release/core-release :reads [release/install-release! release/release-code-keys] :kind "guarantee" :source "judged"})

(Claim local-library-coordinates-are-pinned
  "A library a tree reaches by :local/root is pinned by its own deps.edn as well as its source, so changing a dependency coordinate that library declares changes the pins and every namespace's code key; a test asserts it."
  {:evidence "round" :owner ck/pins :reads [ck/pins] :kind "guarantee" :source "judged"})
