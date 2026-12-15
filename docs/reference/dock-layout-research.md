# A docking layout for nido's dashboard: research and recommendation

**Written:** 2026-11-27, for workstream `nido/ws-20261127-27f81f`.

**Goal:** a standalone docking/tiling layout library for Clojure + Datastar
dashboards, used first by nido.

**Sources:** facts were checked today against dockview `master` (v8.10.0),
Datastar v1.0.5 source and docs, npm, bundlephobia and the GitHub API. Claims
read from source but not observed in a browser are marked *[source]*.

---

## TL;DR

**Recommendation: do not build on dockview.** Build a Datastar-native layout
library:

- **The server owns the layout tree.** It is a plain Clojure value: n-ary
  splits with weights, and tab stacks as leaves.
- **Hiccup renders the tree** as nested flex containers.
- **One small web component owns only the gestures:** resizing a split,
  dragging a tab to a drop zone, and switching tabs. It sends each gesture to
  the server as an *intent*. The server applies a pure tree operation, saves
  the result, and morphs the frame.
- **Panel contents are ordinary server-rendered, id-addressed regions.**
  Datastar morphs them as it does today.

dockview is a good library, but its whole design is that **the client owns the
layout**. Datastar's whole design is that **the backend is the source of
truth**. Combining them gives the layout two writers. Panel contents end up
re-parented, or lifted into a shell-level overlay, out from under the markup
the server renders. And a JS framework's DOM and CSS would sit inside a
dashboard that bans inline style and ships no JS build.

What dockview provides that the native route does not get cheaply is floating
groups, popout windows and keyboard docking. In the free tier, keyboard
docking is not there either: it is now behind dockview's proprietary
enterprise licence. Popouts, the most bug-prone part of dockview, are actually
*easier* when the server owns the layout. A popout is just another page
rendering a subtree, with no DOM moved across documents.

The one expensive feature to build ourselves is **drag-to-dock**, with five
drop zones and live overlays. dockview's drop-target logic is MIT and vanilla
TypeScript, so it can be read and its geometry adapted.

---

## 1. dockview

### Vision

dockview is a "zero dependency docking layout manager supporting tabs, groups,
grids and splitviews", aimed at "IDE-like interfaces in the browser". It
derives from VS Code's MIT `grid`/`splitview`. It began as a pet project for
financial apps and now claims more than 650k downloads a month.

**Since v8 (2026-08) the funding model is open-core:**

- A proprietary, per-developer `dockview-enterprise` package is what "pays for
  the time".
- The enterprise tier holds keyboard docking, spatial keyboard navigation,
  undo/redo layout history, the drag-and-drop "compass", pinned and multi-row
  tabs, and edge auto-hide.
- The free tier is promised never to fall "behind the competition".

### Packages

Since v7 the packages are:

| package | what it is |
|---|---|
| `dockview` | the vanilla, framework-agnostic package (recommended) |
| `dockview-react` | React bindings |
| `dockview-vue` | Vue bindings |
| `dockview-angular` | Angular bindings |
| `dockview-core` | now internal; installed bare, its context menus, drag hooks and keyboard a11y silently do nothing |

Vanilla use looks like this:

```js
createDockview(el, { createComponent: ({id, name}) =>
  ({ element, init(params), onShow?, onHide?, update?, dispose? }) })
```

### DOM ownership *[source]*

- **Your renderer creates `element` once.** dockview never clones or
  re-creates it.
- **It moves the element with `appendChild` / `remove()`.** It writes no
  attributes or styles on it, only on its own wrappers.
- **`renderer: 'onlyWhenVisible'` (the default):** the element is appended
  into the group's `.dv-content-container`. **Inactive tabs are detached from
  the DOM**, so a selector-targeted morph cannot find them and their scroll
  position is lost.
- **`renderer: 'always'`:** the element lives in a `position:absolute`
  overlay at the **shell root**, repositioned over its group every animation
  frame. Hidden tabs stay in the DOM with `visibility:hidden`. Iframes need
  this mode, because re-parenting an iframe reloads it.
- **Popouts:**
  - dockview calls `window.open('/popout.html')`, which must be same-origin.
  - It appends a container made in the opener document into the new
    document, and copies every stylesheet across.
  - The same DOM nodes and JS objects then live in another `document`,
    driven from the opener's JS realm.
  - Closing the popout moves them back.
  - Popouts are the largest bug cluster in the tracker, with about 41
    issues, for example #1759, #1708, #1477 and #1532.
- **Floating groups:** a group re-homed into an in-page floating host.

### Model and serialisation

- There are four components:
  - **Dockview:** grid, groups, tabs, drag and drop, floating, popout.
  - **Gridview:** resizable grid, no tabs.
  - **Splitview:** one axis.
  - **Paneview:** collapsible panes.
- **The grid** is VS Code's: an n-ary tree whose **orientation alternates by
  depth**. It stores only the root's orientation, and sizes are **pixels**
  rescaled against a stored width and height. Leaves are groups, and groups
  are tab stacks of panels.
- **`toJSON()` shape:**
  `{grid:{root,width,height,orientation}, panels:{id→{contentComponent,title,params,renderer,…}}, activeGroup, floatingGroups, popoutGroups, edgeGroups}`.
  - It captures structure, sizes, active tab and group, component names and
    `params`.
  - It does not capture DOM, scroll position, or any renderer state other
    than `params`.
- **The format** has been extended additively, but carries no version field
  or migration policy.

### Events

The events are rich and settled:

- `onDidLayoutChange`, which is coalesced and carries a reason: geometry,
  structure, activePanel, …
- `onDidAddPanel`, `onDidRemovePanel` and `onDidMovePanel`
  (`{panel, from, to}`), plus `onDidActivePanelChange` (`{panel, origin}`).
- `onWillDrop` / `onDidDrop`, and `onUnhandledDragOver` for external drags.
- `onWillMutateLayout` / `onDidMutateLayout`.

Pointer, touch and pen are all supported.

### Theming, size, licence

- **Theming:** 114 `--dv-*` CSS variables and 18 built-in themes, all with a
  `dv-` class prefix.
- **Size:** `dockview-core` is **391 KB minified / 91–93 KB gzip**, plus CSS of
  161 KB / 12.7 KB gzip.
  - It has grown steadily: 36 KB gzip at 1.17, 61 KB at 6.0, 91 KB at 8.10.
  - That is roughly **7× Datastar** (13.8 KB gzip).
- **Licence:** MIT for core and the bindings; proprietary for enterprise.
- **Browser support:** no matrix is documented.

### Health

- It is very active: weekly releases, and v8.10.0 shipped 2026-11-25.
- **The bus factor is one** (mathuo writes about 92% of recent commits, with
  heavy AI assistance).
- **It has had four major versions in 2026 alone** (5, 6, 7, 8). v7 renamed
  every package; v8 changed reported panel dimensions.
- SSR is explicitly unsupported (#659 has been open since 2024).
- There is **no known htmx, Datastar or morphing-library integration**: zero
  issues, zero articles.

## 2. Datastar

### Vision

"Most state should live in the backend." The backend drives the UI by
patching elements and signals over SSE.

- **Signals are kept minimal:** "overusing signals typically indicates
  trying to manage state on the frontend".
- **Send fat HTML, let the morph keep state:** "morphing ensures that only
  modified parts of the DOM are updated".
- **No optimistic updates; show indicators instead.**
- **CQRS:** one long-lived read stream, plus short write requests.
- **"The core is done."**

nido pins **v1.0.1** from the jsDelivr CDN in `nido.libraries.ui.wire`. The
current release is v1.0.5 (2026-11-09).

### Morphing *[source]*

The algorithm is idiomorph's.

- `datastar-patch-elements` with no selector matches each top-level element by
  `getElementById` **anywhere in the document**, then morphs it in place.
- Inside a morphed target, children match by id first (identity is kept: the
  node is moved, not recreated), then by a "soft" match.
- **Any old node that matches nothing in the new markup is removed.**
  Attributes are forced to equal the server's, which strips inline `style` and
  `class` set by JS, unless they are listed in `data-preserve-attr`.

### DOM Datastar does not own

- **`data-ignore`** only stops attribute *processing*. It does not stop
  morphs.
- **`data-ignore-morph`** skips a subtree only when *both* the live and the
  incoming element carry it. At the top level, a patch is skipped if the
  target **or any ancestor** has it. So an ignored frame also blocks id-targeted
  patches *into* panels nested inside it: issue #1188, open. The known
  workaround is `replace` mode.
- **Third-party children inside a morphed region are wiped.** Issue #1232 is a
  chart library erased by exactly this.
  - The fix is Rocket's `ignoredByMorph` (`true` or `'children'`).
  - Rocket is Datastar's component API: free since v1.0.4, still beta.
  - Plain custom elements get no equivalent.
- **Re-parenting by client JS:**
  - An id-targeted outer patch still finds a moved element.
  - An *ancestor* morph does not: ids are gathered only from inside the old
    subtree, so a moved-out element is duplicated or lost.
  - Datastar's MutationObserver tears down and re-applies the bindings of
    every removed and added node. Re-parenting a bound element therefore
    re-runs its `data-init`.
- **A popout window's document is not observed** by Datastar at all.

### Signals and the JS bridge

- Every request sends all non-`_` signals.
- The sanctioned bridge from foreign JS is "props down, events up":
  - the component dispatches a `CustomEvent`;
  - `data-on:my-event="@post(...)"` posts it.
- There is no `window` global. The ES module exports `signal`, `effect`,
  `root` and so on, but that is undocumented.

### Clojure SDK

- `dev.data-star.clojure/sdk`, at v1.0.0-RC13 (MIT).
- nido does not use it. It writes its own SSE events in
  `nido.libraries.ui.wire`.

## 3. The wider field

Every docking library reduces to one data model:

```
Node   = Split | Stack
Split  = {orientation, children:[Node], weights:[num]}   ; n-ary
Stack  = {panels:[panel-id], active:panel-id}             ; the leaf
Layout = {root:Node, floating:[…], popouts:[…], maximised:path?}
```

Floating groups and popouts are always a *second list of roots*, never part of
the main tree.

### Library comparison

| library | tree | content DOM | framework | size (gz) | licence | health |
|---|---|---|---|---|---|---|
| **dockview** | VS Code grid; orientation alternates; px sizes | re-parents, or a shell overlay (`always`) | none | ~91 KB | MIT + proprietary tier | very active, one maintainer, 4 majors in 2026 |
| **Golden Layout 2** | row/column/stack, fractional sizes | **"virtual" mode never touches your element**: it emits rects and the app positions it | none | ~30 KB | MIT | effectively frozen; last release 2022-09 |
| FlexLayout | row/tabset/tab; alternating; weights; model changed only by *actions* | React renders content | React | ~53 KB | MIT | active |
| rc-dock | dockbox/floatbox; explicit orientation | React | React + lodash | ~58 KB | Apache-2 | active |
| Lumino (JupyterLab) | split-area/tab-area; normalised sizes | its Widgets own and re-parent their nodes | none (own widget model) | ~52 KB | BSD-3 | very active |
| VS Code grid | the origin of dockview's model | — | — | — | MIT | — |

Window managers frame the same tree in different ways:

- **i3:** n-ary containers. Tabbed or stacked is a *layout mode of an inner
  node*, not a leaf type.
- **bspwm:** a strictly binary tree with a split ratio per node. It is simple,
  but three equal columns need nested ratios.
- **tmux:** absolute cells in a layout string.

### Two choices that matter for a server

- **Store weights, not pixels.** Weights need no viewport, which is what a
  server lacks.
- **Normalise orientation by alternation.** This forbids a split nested in a
  split of the same orientation, so every layout has exactly one tree.
  dockview and FlexLayout already do it.

### Split-pane building blocks

- **Split.js:** about 2.5 KB, stale since 2022.
- **react-resizable-panels:** React. It is the reference for the WAI-ARIA
  window-splitter keyboard pattern.
- **Web Awesome `<wa-split-panel>`:** two panes only.
- **`@skammer/schism`:** framework-free split-pane web components *with a
  Datastar `bindLayoutSignal` helper*, about 7 KB.
  - It is 0.1.1 and young.
  - Its sizes are inline `flex-grow`, which a parent morph would strip.

### Hypermedia prior art

**None found.** There is no published htmx or Datastar docking layout. The
nearest pattern is htmx's sortable example: a JS gesture, then a POST of the
new order, then a server re-render. That is the shape recommended here.

## 4. Where the two philosophies collide

| question | dockview's answer | Datastar's answer | consequence of combining them |
|---|---|---|---|
| Who owns layout state? | the client: the `DockviewComponent` instance; `toJSON` is a snapshot of it | the backend | **two writers**. Every drag must be mirrored to the server, and every server-side change (open a panel for a new workstream, restore a saved layout) must go through a signal patch that JS turns into `api.addPanel` or `fromJSON`. The morph cannot express it. |
| Who owns the frame DOM? | dockview | whoever renders it | the frame must sit under `data-ignore-morph`, and by the ancestor rule that also **blocks every id-targeted patch to panel content inside it** (#1188) unless content is lifted out of it |
| Where does panel content live? | inside the group (re-parented), or in a shell-root overlay (`always`) | where the server renders it, found by id | re-parented: Datastar's observer re-runs bindings on every move, and a detached inactive tab cannot be patched. Overlay: the content sits outside its group in the DOM, so nothing nested-selector-based matches and a morph must never touch the overlay's wrappers. |
| Hidden tabs | detached (default) or `visibility:hidden` | patch by id anywhere | only `always` keeps them patchable, which forces the heavier mode on every panel |
| Popouts | DOM transplanted across documents, same JS realm | observes one `document` | Datastar bindings in a popout are dead. Its SSE and morphs never reach it. |
| Styling | 161 KB CSS, inline left/top/width/height, `dv-*` classes | n/a | nido bans inline style and requires house components (`controls-test`). dockview's DOM would be a permanent exemption the test must be taught to skip. |
| Build | npm or ESM bundle | one CDN script | nido has no JS build. It would load a 93 KB ESM module from a CDN, which is workable, and keep a JS glue layer (renderer factory, event→`@post` bridge, signal→API bridge) beside it. |
| Upgrade cadence | 4 majors a year | "the core is done" | the library's stability is set by its least stable dependency |

### What a dockview synthesis would have to be

None of this is impossible. The workable version is:

- dockview owns the frame under `data-ignore-morph`.
- Every panel is `renderer:'always'`, with content lifted to the overlay.
  Each content root is an id'd element the server patches by id. This has to
  avoid the ancestor rule, so the overlay container must sit *outside* the
  ignored root, which `always` happens to arrange.
- `onDidLayoutChange` posts `toJSON()` to the server, debounced, and the
  server persists it.
- A server-side layout change is sent as a signal patch, and an effect runs
  `fromJSON` (with `reuseExistingPanels`).

It works. But the layout's source of truth is then a JSON blob shaped by a
foreign library's private model, which has had no version field across four
majors. The server cannot reason about it except as an opaque document, or
through a translator from its own tree that has to be kept in step with
dockview's format.

## 5. The Datastar-native alternative

### Shape

- **The tree as data.** The layout is a malli-schemed Clojure value:
  `Split{orientation, children, weights}` / `Stack{panels, active}`, with
  alternating orientation and weights that sum to 1.
- **Operations as pure functions.** Every change is a pure function on the
  tree: `split`, `move-panel`, `close` (which collapses single-child splits
  and merges same-orientation splits), `resize`, `activate` and `maximise`.
  These are the whole behaviour, and they are trivially testable.
- **Rendering.** `(render layout panel-fn)` produces hiccup: a split becomes a
  flex container with gutters, and a stack becomes a tab strip plus panel
  slots. `panel-fn` is the host's: it returns the panel's content, which
  carries the panel's id, so the host's existing id-targeted patches keep
  working unchanged.
- **Gestures.** One web component, `<dock-frame>`, handles them all:
  - **Resize:** pointer capture on a gutter. Flex weights update live and
    locally, then one intent is posted on pointerup.
  - **Tab switch:** local and immediate, then an intent.
  - **Drag-to-dock:** hit-test the stacks, compute a five-zone target, draw
    the overlay, and post `{panel, target-stack, zone}` on drop.

  Each gesture becomes a `CustomEvent` that `data-on:dock-intent="@post(...)"`
  sends, in Datastar's own "events up" idiom.
- **Server.** It applies the intent, persists, and patches the frame back.
  Nothing is optimistic except the in-flight gesture, which the next morph
  confirms or corrects.
- **Persistence and restore come free:** the layout is server data. Where it
  is stored, and keyed by what, is the host's call through a small protocol.
- **Popouts (later):** a second page that renders a subtree of the same
  layout and has its own Datastar connection. No DOM crosses documents.

### Costs

| cost | items |
|---|---|
| **Cheap** (hours to a day each) | the tree and its operations; rendering; resize (port the min/max and collapse arithmetic from react-resizable-panels or paneforge); tabs; maximise; persistence; reordering tabs in a strip; the ARIA splitter pattern (`role=separator`, arrow keys) and the ARIA tabs pattern |
| **Expensive** | drag-to-dock (days to a week: pointer events, drop zones, a ghost, iframes stealing pointer events, touch); floating groups; keyboard *docking*. All three can be phased in after a first landing. |

### The real friction is nido's own styling rule, not Datastar

Weights have to reach the browser somehow, and inline `style="flex-grow:…"`
is banned. Three ways round it:

- **The web component applies weights at runtime** from `data-weights`. This
  is the same exception the chat log's `--chat-tail` already has, but nothing
  is sized before the script runs.
- **The server writes a per-layout rule** into the assembled stylesheet, or a
  scoped `<style>`. Both are banned today.
- **Quantise weights to classes,** such as `dock-w-25`. This restricts what a
  layout can hold.

This is a design decision, so it is listed under §6.

## 6. Recommendation, and what is still open

**Build the Datastar-native library.** In the stance's terms:

- **Essential state:** the layout tree, held once, on the server.
- **Accidental state:** a second copy in dockview's instance, and the sync
  protocol keeping the two together. Avoiding that pays for drag-to-dock
  several times over.
- **Code volume:** about 7× Datastar's size in a dependency, whose upgrade
  cadence would set ours.

The tree, its operations and its renderer form a deep module: a small
interface hiding orientation normalisation, weight arithmetic and frame
markup. The gesture component is the one place JS lives, and it holds no
state the server does not also hold.

**Where it lives:** an in-repo band beside `nido.libraries.ui` follows the
existing precedent. That band depends on nothing in nido and is described as
"held to the shape it would have in a repo of its own; lifting it out is a move
of files". The alternative is a separate repository from day one.

**Decisions for the person before the design:**

1. dockview-based or Datastar-native.
2. What the first landing must include, and what can come later. Proposed
   first: split, resize, tabs, maximise, drag-to-dock, persistence. Later:
   floating groups, popouts, keyboard docking.
3. Where the layout is persisted, and per what. nido has no users: per page,
   per browser, or per workstream?
4. Which dashboard page adopts it first.
5. In-repo library band or separate repository. This bears on the intent's
   "own deps.edn" condition.
6. How weights reach the browser under the no-inline-style rule.

---

## 7. Reassessment: the layout in the browser (2026-12-15)

The recommendation above rests on one premise: **the layout is the server's**.
Its case against dockview is the two-writer problem. The server would hold the
layout, dockview would hold a second copy, and a sync protocol would keep the
two together.

The person dropped that premise. The arrangement of panels is state about one
person's screen, not about the work. It now lives only in the browser, one per
page, in localStorage, with no server copy and no hybrid. Panel *contents*
stay server-rendered and server-pushed.

With the layout client-owned, the two-writer problem is gone. dockview is the
only writer of the arrangement, and the server writes only contents. What was
left of the case against dockview, checked again against dockview 8.11.1 and
Datastar 1.0.1:

| concern | finding |
|---|---|
| Re-parented contents out from under the server's markup | Harmless by construction. Datastar patches by id anywhere in the document, so a panel element moved into a dockview panel is still patched. The host never patches an element that contains a moved one: the slot a panel embeds in sits between two patched regions, inside neither. |
| `data-ignore-morph` would block patches to a moved element | Not used. Nothing is shielded from a morph, because nothing patched contains a moved element. |
| An inactive tab's content detached from the document | `defaultRenderer: 'always'` keeps every panel in the document while hidden, so a patch reaches it. |
| A JS framework's CSS inside a no-inline-style dashboard | dockview's bundle injects its stylesheet unlayered, so it beats every rule in a host's cascade layers. The frame moves that sheet into its own `dock` layer, which nido's stylesheet orders beneath all of its own, and nido skins it through dockview's `--dv-*` variables from its tokens. |
| Size, and a dependency's upgrade cadence | 575 KB minified, about 110 KB gzipped, vendored and served only to a page that draws a frame. That is accepted as the price of not owning drag-to-dock, sash geometry, tab overflow and maximise. |

**Revised recommendation: build on dockview.** The library becomes a thin
adapter, a `<dock-frame>` element of a few hundred lines, around vendored
dockview. In return the server-held layout tree, its intent protocol, its
parser, the per-page layout store and the stream parts that redrew the frame
are all deleted.

Floating groups and popouts stay off. Each would move a panel into another
document or overlay, where the hiding and moving above have not been checked.
