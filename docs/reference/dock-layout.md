# The dock library — `nido.libraries.dock`

A docking layout for server-rendered Clojure + Datastar apps. A person splits,
resizes, tabs, maximises and drags panels to dock. The browser arranges the
panels and keeps the arrangement. The server renders the panels' contents and
pushes them by id, as it does for any other region. nido's workstream page is
its first user.

The frame is [dockview](https://dockview.dev) (MIT, vendored). Why it is
dockview, after an earlier recommendation against it, is §7 of
[`dock-layout-research.md`](dock-layout-research.md). Once the layout was the
browser's alone, the two-writer problem that argued against dockview was gone
(workstream `ws-20261127-27f81f`, ledger entry 63).

## Where it lives

`libraries/dock/`, outside `src/`, with a `deps.edn` of its own and no
dependencies. That file is the library's whole classpath, so a require of any
nido namespace, `nido.libraries.ui` included, fails to load there. nido takes
it as a local dependency (`bb.edn` `:deps`).

```
bb test                  # in libraries/dock/ — the library's own tests
bb demo [:port 8790]     # the demo page, without nido
```

nido's design check reads it too. fukan's command line takes one `--src`, so
`fukan.edn` at the repo root runs fukan through `scripts.fukan-roots`, which
registers fukan's extractor over `src/` and `libraries/dock/src/`.

## The parts

`nido.libraries.dock.frame` is the server side:

| function | what it gives |
|---|---|
| `(panel kind title present?)` | the attributes that make an element a panel: its kind, its tab's title, whether it is present |
| `(slot host accepts)` | a host panel's embed slot, accepting the kinds named |
| `(frame {:page :assets :default} & panels)` | the `<dock-frame>` element around the panel elements, with the tags loading its assets |
| `(asset name)` | an asset's content type and body, for the host to serve under `:assets` |
| `(page-of signals)` | the page a request came from, read off its Datastar signals |
| `layer` | the cascade layer the frame's stylesheets sit in |

`resources/nido/libraries/dock/dock.js` is the browser side: the `<dock-frame>`
element. It hands each panel element to dockview and keeps the arrangement in
localStorage under `nido.libraries.dock:<page>`. It restores the arrangement on
load and follows another tab that stores a new one. It also moves panels into
and out of slots and hides an absent panel's place.

## A host's obligations

1. **Serve the assets** at a path of its choice (`(frame/asset name)`) and name
   that path as the frame's `:assets`.
2. **Order the frame's layer beneath its own.** The frame's stylesheets sit in
   the cascade layer `frame/layer`. A host that writes its rules in cascade
   layers declares that one first, so that its rules win. nido passes it as
   `:beneath` to `nido.libraries.ui.style/stylesheet`. The host skins the frame
   through dockview's `--dv-*` variables on `dock-frame .dockview-theme-light`.
3. **Draw the frame** with `(frame/frame {:page :assets :default} & panels)`.
   Each panel is an element carrying `(frame/panel …)`. `:default` arranges the
   page until a person does: `{:groups [[kind …] …] :embeds {host [kind …]}}`,
   groups left to right, each a set of tabs.
4. **Patch contents by id, never the frame.** The frame moves panel elements
   into dockview's DOM, and Datastar finds them by id wherever they are. Never
   patch an element that contains a moved one: a morph of the parent would
   remove it. A slot must therefore sit outside every patched element. Draw a
   host panel as patched regions with the slot between them, and patch the
   regions.
5. **Draw an absent panel, marked absent.** `data-dock-present="false"` hides
   its place and keeps the arrangement. The patch that marks it present again
   brings it back where it was. The panel stays in the page so that the patch
   has somewhere to land.
6. **Keep no arrangement.** Nothing about the arrangement reaches the server.
   `frame/page-of` says only which page a request came from, so an action can
   answer with that page's regions.

## Embed slots

A slot holds the panels a person embedded in their host panel, under a drag
handle (⠿). Dragging the handle onto a group's edge or centre docks the panel
there. Dropping a tab on the slot embeds the panel again, if the slot accepts
its kind. An empty slot is hidden except while something is dragged.

## In nido

The workstream page (`/workstreams/:project/:ws-id`) has two panels:

- `:workstream`, the pane. It is drawn as `#ws-pane` (from the heading down to
  the gate's note), then the slot, then `#ws-pane-tail` (from the action bar
  on).
- `:ask`, `#ws-ask`, the Ask card. It is always drawn, and marked absent while
  the workstream asks nothing.

By default the Ask sits in the pane's slot. Its arrangement is the browser's,
one for every workstream. The page's fragment,
`/_fragment/workstream-page/:project/:ws-id`, answers the three regions by id,
and the tab's stream (`nido.ui.live`) pushes them when they change. A pane
action or gate action posted from the page carries the `dock.page` signal, and
the answer is those regions, or a toast kept current from the page's fragment.
The board and Needs you are not laid out by the dock. Their pane shows the Ask
inline, as before.

The assets are served at `/_dock/:name`, only to a page that draws a frame.
