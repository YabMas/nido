(ns canvas.core.code-key
  "Self-spec: `nido.core.code-key`, the code keys a vocabulary's :code declares (L2b F4)."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Module core-code-key
  "Code keys: each namespace's key is the hash of the dependency pins and the source of every
   namespace its closure holds — itself and, transitively, what its requires, its literal-symbol
   requires and resolves, and the symbols it quotes reach; the rule over-counts, never misses. A vocabulary's :code is these keys, so changed code moves the hash of
   every relation that names a function whose namespace's closure holds it.

   HIDES how edges are read off source, how a closure is followed, and what a key is a hash of."
  (Operation graph
    "Each namespace of a source map with its edges among them."
    {:signature [:=> [:catn [:sources [:map-of :symbol :string]]] [:map-of :symbol :map]]})
  (Operation closure
    "A namespace and every namespace its edges reach, transitively."
    {:signature [:=> [:catn [:g [:map-of :symbol :map]] [:n :symbol]] [:set :symbol]]})
  (Operation unfollowed
    "Every place a source names a call that loads or looks up code by a symbol, other than as the
     head of a call handed only literal symbols, with the definition it stands in; it over-counts,
     never misses."
    {:signature [:=> [:catn [:text :string]] [:sequential :map]]})
  (Operation code-keys
    "Every namespace of a source map to its code key under the pins."
    {:signature [:=> [:catn [:sources [:map-of :symbol :string]] [:pins :string]] [:map-of :symbol :string]]})
  (Operation sources
    "Every namespace under a tree's source directories to its source text."
    {:signature [:=> [:catn [:root :string] [:dirs [:* :string]]] [:map-of :symbol :string]]})
  (Operation pins
    "What a tree pins its dependencies to: its deps.edn and bb.edn dependency maps and the source
     of each library they reach by :local/root."
    {:signature [:=> [:catn [:root :string]] :string]})
  (Operation of-tree
    "Every namespace of a tree to its code key."
    {:signature [:=> [:catn [:root :string]] [:map-of :symbol :string]]}))
