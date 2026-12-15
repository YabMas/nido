(ns canvas.libraries.dock
  "Self-spec: `nido.libraries.dock.*` — a docking layout for server-rendered Clojure + Datastar apps.

   dockview's client-side frame around panel contents the server renders and patches by id. The
   browser arranges the panels — splits, tabs, sizes, a maximised group, a panel embedded in a
   host's slot — and keeps the arrangement, one per page; the server draws only the contents and
   never sees the arrangement. It loads from libraries/dock/ with a deps.edn of its own, vendors
   dockview (MIT), and requires nothing of nido, nido.libraries.ui included.

   Module names carry the `libraries-dock-` prefix for the reason canvas.libraries.ui gives: fukan
   pairs a Module to a namespace by a dotted suffix."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Module libraries-dock-frame
  "The frame: the markup a host draws, the assets it loads, and the element that arranges it.

   HIDES dockview and every use of it — how a panel's element becomes a dockview panel and moves
   into and out of a slot, how the arrangement is kept in the browser and restored, how an absent
   panel's place is hidden and given back, and the cascade layer the frame's stylesheets sit in —
   together, because the element reads the very attributes the markup writes."
  (Operation panel "The attributes that make an element a panel of the frame: its kind, its tab's
    title, and whether it is present — absent, its place is hidden and kept."
    {:signature [:=> [:catn [:kind :keyword] [:title :string] [:present :boolean]] :map]})
  (Operation slot "A host panel's embed slot, accepting the kinds named, as an element the browser
    owns: a host draws it outside every element it patches."
    {:signature [:=> [:catn [:host :keyword] [:accepts [:sequential :keyword]]] :any]})
  (Operation frame "A frame for a page around panel elements, its assets loaded from under a path
    the host serves them at, arranged by a default until a person arranges it: groups of tabbed
    panel kinds laid out left to right, and the kinds a host kind's slot embeds."
    {:signature [:=> [:catn [:opts [:map [:page :string] [:assets :string] [:default :map]]]
                     [:contents [:* :any]]] :any]})
  (Operation asset "A frame asset by name, as its content type and body, its stylesheet in the
    frame's layer; nil for a name the frame does not load."
    {:signature [:=> [:catn [:name :string]] [:maybe [:map [:content-type :string] [:body :string]]]]})
  (Operation page-of "The page a request came from, read off its Datastar signals; nil when it came
    from no frame."
    {:signature [:=> [:catn [:signals :any]] [:maybe :string]]}))
