(ns canvas.claims.ui-library
  "The claims the UI-library design commits nido to — a UI library, nido.libraries.ui, that nido's
   dashboard consumes — declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements it
   is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [fukan.fabric.generic :refer [Generic]]
            [canvas.libraries.ui :as lib]
            [canvas.strata :as strata]
            [canvas.ui.presentation :as presentation]
            [canvas.ui.surface :as surface]
            [fukan.common.typing.malli]))

(Generic blocks-are-values
  "Every block the module publishes is registered with the UI library as a value carrying its render function, a props schema, its own CSS, the actions it emits, its morph contract and its scenes, and its markup depends only on its props, the explicit context it is handed (now, locale) and the router its caller passes; a registration's CSS is empty where the block's rules stay among ui-stylesheet's app rules, which share classes with the pages and are ordered against them in the app's cascade layer, each rule still with one owner."
  {:owner strata/ui-blocks :kind "guarantee" :source "judged"
   :select '[(plays ?r ?n) [?r :entity/name "ui-block-modules"]]})


(Claim actions-are-data
  "A block action declared as data — [method name fields], each field a placeholder for a signal or event value ([:signal k] or [:event k]) with the malli schema that value must satisfy — is turned into its Datastar expression through the caller's router, and decoded from a post only by a decoder derived from the same declaration, which returns either the declared fields, each validated against its schema, or a named failure: a body that does not parse, a declared field missing, or a field failing its schema."
  {:evidence "round" :owner lib/libraries-ui-action :reads [lib/expression lib/decode] :kind "guarantee" :source "judged"})

(Claim actions-are-data-handlers-take-decoded
  "ui-server calls a block action's handler only with the declared fields the library's decoder returns, never on a named failure."
  {:evidence "round" :owner surface/handle-request :reads [surface/handle-request] :kind "guarantee" :source "judged"})

(Claim actions-are-data-handlers-take-decoded-no-literal-reads
  "No block action handler reads a field a block posts by a literal of its own."
  {:evidence "round" :owner surface/ui-server :reads [surface/handle-request surface/ui-server] :kind "guarantee" :source "judged"})

(Claim actions-are-data-sends-its-own-and-also
  "The request an action's expression makes for one instance carries that instance's signals, the signals the caller's :also names, and no others."
  {:evidence "round" :owner lib/expression :reads [lib/expression] :kind "guarantee" :source "judged"})

(Claim actions-are-data-kit-passes-also
  "Every action of a kit whose context carries an :also sends the signals it names."
  {:evidence "round" :owner lib/kit :reads [lib/kit] :kind "guarantee" :source "judged"})

(Claim names-derive-from-an-instance
  "Every DOM id, signal and patch target a block emits, and every patch target the server names for a block, is derived by the library from one instance id the caller gives — ids as <scope>:<id>:<part>, signals in a namespace under the instance — so two instances on one page share neither and no target is retyped."
  {:evidence "round" :owner lib/libraries-ui-names :reads [lib/part-id lib/selector lib/signal lib/signal-root] :kind "guarantee" :source "judged"})

(Claim client-state-is-declared
  "What a block leaves to the client — an open panel, a draft, a busy flag, any seeded signal — is declared in its morph contract, whose signals may be a function of the block's props, and the library alone emits the attributes that keep a server patch from resetting it: data-preserve-attr and data-ignore-morph on the parts the contract names, and the seeded signals as data-signals__ifmissing on a hidden element placed just before the root part, never on the root, because Datastar evaluates an element's attributes in order, hiccup writes them sorted, and an expression reading a signal nested under one not yet seeded throws once and never runs again."
  {:evidence "round" :owner lib/libraries-ui-block :reads [lib/block lib/render] :kind "guarantee" :source "judged"})

(Claim client-state-is-declared-dialog-open
  "A dialog's open state is not morph-contract client state: it is the element's own open attribute (dialog-proves-the-groundwork)."
  {:evidence "round" :owner surface/ui-components-dialog :reads [surface/ui-components-dialog] :kind "guarantee" :source "judged"})

(Claim one-token-contract
  "The library emits the token map it is supplied as the single :root block, and every colour, font size, spacing, radius, shadow and duration in nido's assembled stylesheet reads a declared token through var(--…) or, with a fallback, a property the page sets at runtime. The library's lint over that stylesheet, run in nido's tests, fails on such a value written as a literal, on a var() with no fallback naming an undeclared token, and on a declared token nothing reads."
  {:evidence "round" :owner lib/libraries-ui-style :reads [lib/root-block lib/lint] :kind "guarantee" :source "judged"})

(Claim one-token-contract-one-map
  "nido's tokens are one map, covering colour, type, spacing, radius, shadow and motion, in the data file resources/nido/tokens.edn, declared in no nido.ui namespace, which ui-stylesheet reads and supplies for the library to emit."
  {:evidence "round" :owner surface/ui-stylesheet :reads [surface/ui-stylesheet surface/stylesheet] :kind "guarantee" :source "judged"})

(Claim stylesheet-assembled-at-registry-time
  "ui-registry makes the library's stylesheet call once, not per request, over the token values and rules ui-stylesheet supplies and every registration in nido's registry, and every nido chrome that emits a stylesheet emits the text ui-registry holds, so a fragment Datastar patches in later is already styled."
  {:evidence "round" :owner surface/ui-registry :reads [surface/assembled-stylesheet surface/registry] :kind "guarantee" :source "judged"})

(Claim stylesheet-assembled-at-registry-time-one-owner
  "Every rule nido writes for its own stylesheet has one owner: a rule a block's registration carries is that block's, a rule of the control set is the control set's, which ui-stylesheet passes on beside its own, and every other, the state marks' included, is ui-stylesheet's."
  {:evidence "round" :owner surface/ui-stylesheet :reads [surface/ui-stylesheet surface/stylesheet] :kind "guarantee" :source "judged"})

(Claim stylesheet-assembled-at-registry-time-layers
  "The library assembles the token values, rules and registrations it is given with its own layout rules in the declared cascade layers."
  {:evidence "round" :owner lib/stylesheet :reads [lib/stylesheet] :kind "guarantee" :source "judged"})

(Claim library-owns-the-wire
  "The Datastar bundle and the spelling of every SSE event belong to the UI library's wire: no namespace under nido.ui names the bundle or writes an 'event: datastar-' line."
  {:evidence "round" :owner lib/libraries-ui-wire :reads [lib/script lib/bundle lib/patch-elements-event lib/patch-signals-event] :kind "guarantee" :source "judged"})

(Claim library-owns-the-wire-catalog-chrome
  "The catalog's chrome belongs to the UI library's catalog page: it alone draws the frame a scene sits in, that scene's title, and the selectors that choose what is shown. A scene may set several renderings side by side inside its frame, each under the value that produced it, which is the scene's content."
  {:evidence "round" :owner lib/libraries-ui-catalog-page :reads [lib/catalog-page lib/libraries-ui-catalog-page] :kind "guarantee" :source "judged"})

(Claim catalog-is-the-library-over-nidos-registry
  "nido's registry holds every block registration of nido's component namespaces with the scenes that registration carries, and, for each public function of nido.ui.components.state, the scenes ui-catalog-scenes supplies, that function staying a plain function, not a registration."
  {:evidence "round" :owner surface/registry :reads [surface/registry] :kind "guarantee" :source "judged"})

(Claim catalog-is-the-library-over-nidos-registry-every-block-has-a-scene
  "No public block registration or public function of a component namespace is without a scene, the library's block refusing a registration with none and nido's test suite failing on the rest."
  {:evidence "round" :owner surface/ui-registry :reads [surface/registry surface/ui-registry] :kind "guarantee" :source "judged"})

(Claim catalog-is-the-library-over-nidos-registry-page
  "/_catalog is the library's catalog over nido's registry, in nido's stylesheet, both as ui-registry holds them."
  {:evidence "round" :owner surface/ui-catalog :reads [surface/catalog-page surface/ui-catalog] :kind "guarantee" :source "judged"})

(Claim catalog-is-the-library-over-nidos-registry-scenes
  "Every scene calls the block or function the dashboard calls, over literal values, and any router it hands a block is one that goes nowhere."
  {:evidence "round" :owner surface/ui-catalog-scenes :reads [surface/ui-catalog-scenes surface/groups] :kind "guarantee" :source "judged"})

(Claim dialog-proves-the-groundwork
  "The dialog is a native <dialog> opened and closed by command/commandfor, so the platform owns focus, Escape and the top layer and whether it is open lives in the DOM alone; its parts carry data-scope and data-part with presence attributes for state, its part ids and the signal namespace its registration declares both derive from one instance id through the library's derivation, so its title labels it, its slots are render functions handed the attrs map they spread, and its scenes pass a browser-run test that finds it by role and name and closes it with Escape. It is always modal: a dialog's commands are show-modal, close and request-close, so a non-modal dialog would need a script to open it; which control closed it is its one signal, returned. It is nido's block, internal to nido: the library exports no dialog."
  {:evidence "round" :owner surface/ui-components-dialog :reads [surface/ui-components-dialog] :kind "guarantee" :source "judged"})

(Claim presentation-frames-the-projects-app
  "The Presentation slice shows the focused project's catalog as that project's own running app serves it — the newest of the project's sessions whose app answers — at the path the project declares as :catalog-path on its projects.edn entry, or the dashboard itself for nido, framed through a forward under the dashboard's origin; with no declared catalog or no app up it shows a notice saying which, never an error."
  {:evidence "round" :owner presentation/ui-presentation :reads [presentation/target presentation/forward] :kind "guarantee" :source "judged"})

(Claim presentation-frames-the-projects-app-forward-as-came
  "forward sends the target the request's method, path, query string and body as they came."
  {:evidence "round" :owner presentation/forward :reads [presentation/forward] :kind "guarantee" :source "judged"})

(Claim presentation-frames-the-projects-app-every-request
  "The dashboard hands forward every GET and POST under a project's Presentation prefix, /presentation/app/<project>/; the same address without its last slash is redirected to it, since a catalog's relative requests resolve only under the slash."
  {:evidence "round" :owner surface/handle-request :reads [surface/handle-request] :kind "guarantee" :source "judged"})

(Claim presentation-frames-the-projects-app-relative-paths
  "The catalog page the library returns writes its own links as relative paths, and nido's scenes route theirs to paths relative to that page, so the catalog runs unchanged under a forward's prefix."
  {:evidence "round" :owner lib/catalog-page :reads [lib/catalog-page] :kind "guarantee" :source "judged"})

(Claim rows-say-states-through-marks
  "Where a row says what state a workstream is in — that it needs a person, is worked on, paused, stalled or winding down, or which stage or position it is at — it says it only by calling a function of nido.ui.components.state, the needs-you mark included; no row writes such a mark's glyph, class or wording itself. What a row words of its own is what its value counts or carries: records, visits, open findings, a gate's criterion, an error's message."
  {:evidence "round" :owner surface/ui-components-row :reads [surface/ui-components-row] :kind "guarantee" :source "judged"})

(Claim page-query-names-shared-by-literal
  "nido.ui.views writes the query names of the URLs its pages link to as string literals, and nido.ui.view-state reads each one back by a string literal of its own."
  {:evidence "round" :reads [surface/ui-views surface/ui-view-state] :kind "guarantee" :source "judged"})

(Claim library-is-a-band
  "The UI library lives in nido's codebase under nido.libraries.ui, as the Library band canvas/bands.clj declares: it depends on no other nido band, and only Surface and Tasks may depend on it. It operates on hiccup data, requires nothing babashka does not bundle beyond malli, which nido declares in bb.edn and which its props and action schemas are written in, and its own tests in nido's suite exercise it through nothing but its public functions."
  {:evidence "round" :reads [lib/libraries-ui-style lib/libraries-ui-block lib/libraries-ui-wire surface/ui-server] :kind "guarantee" :source "judged"})
