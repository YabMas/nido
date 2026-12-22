(ns canvas.claims.component-catalog
  "The claims the component-catalog design commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements it
   is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [fukan.common.vocab.role :refer [Role]]
            [fukan.fabric.generic :refer [Generic]]
            [canvas.ui.catalog-chat :refer [ui-catalog-chat]]
            [canvas.libraries.ui :refer [libraries-ui-wire]]
            [canvas.strata :refer [ui-blocks ui-state-marks ui-visual-language]]
            [canvas.ui.surface :refer [handle-request shell status-heading
                                        ui-catalog ui-catalog-scenes ui-components-ask ui-components-row
                                        ui-components-state ui-server ui-stylesheet
                                        ui-views workstreams-fragment]]))

(Role ui-block-modules
  "The component modules that publish the dashboard's blocks."
  {:plays [ui-components-row ui-components-ask canvas.ui.surface/ui-components-chat canvas.ui.surface/ui-components-dialog]})

(Generic blocks-render-from-a-value
  "Every block the module publishes renders from its arguments alone: a value, plus — where the block is clickable — the URL or Datastar expression a click carries; none reads the ledger, the work plane's state, the session registry, the filesystem, the clock, the system timezone, a request or page state. What it calls outside the component namespaces is pure over the values it is given: the UI library (block registration and rendering, name derivation) and the Markdown renderer; inside them, a row calls a mark, the level edge ui-blocks declares onto ui-state-marks."
  {:owner ui-blocks :kind "guarantee" :source "judged"
   :select '[(plays ?r ?n) [?r :entity/name "ui-block-modules"]]})

(Claim blocks-are-addressable
  "A page renders each of the dashboard's visual building blocks — the marks, the rows, the ask and the stylesheet — by calling the function the module of its vocabulary publishes, never a private copy of its own; ui-views publishes to production code only its pages, fragments, operations-home-cards and fire-signal, plus shell, which the catalog's chat page is drawn in, and workstream-pane, which the server patches a pane with; fleet-card and pickup-bar are public for their tests and catalog scenes alone, and no production namespace outside it calls them; it holds privately only the page-specific regions it composes a page from and the reading of a ledger record."
  {:evidence "round" :owner ui-views :reads [ui-views shell canvas.ui.surface/operations-home-cards canvas.ui.surface/fire-signal canvas.ui.surface/workstream-pane] :kind "guarantee" :source "judged"})

(Claim one-token-block
  "Every colour and every font size the dashboard's pages and blocks render is declared once, as a token in resources/nido/tokens.edn, which the UI library emits as the single :root block of custom properties; every class rule that uses one reads it as var(--…), and every chrome that renders dashboard markup emits the stylesheet ui-registry assembles. The catalog page's own chrome (the UI library's catalog_page stylesheet) is the library's, apart from the dashboard's, and is not held to the tokens."
  {:evidence "test" :owner ui-stylesheet :reads [ui-stylesheet canvas.ui.surface/stylesheet] :kind "guarantee" :source "judged"})

(Claim one-state-vocabulary
  "nido.ui.components.state words the position, the next stage a workstream owes, who owes it, the arc stage and the mark for an arc stage's record state each in one table, and its functions are the only way to show one, so the dashboard and every scene say them by calling those functions rather than wording them inline."
  {:evidence "round" :owner ui-components-state :reads [ui-components-state status-heading canvas.ui.surface/state-mark canvas.ui.surface/arc-mark] :kind "guarantee" :source "judged"})

(Claim posted-names-shared-by-literal
  "The server reads a posted JSON signal body by key names the markup writes as literals in its hiccup — reply, evidence, pickup, findings, staging, and the qcard/answers/q<i> layout of the question card's signals — and names the ws-pane region a gate response patches by a literal of its own. No definition is shared between the sides, so a rename in the markup breaks the server without either namespace saying so. The split moves the reply, evidence and qcard literals into nido.ui.components.ask, which leaves the sharing exactly as it was and puts one more module between the two ends."
  {:evidence "round" :reads [ui-views ui-server ui-components-ask] :kind "guarantee" :source "judged"})

(Claim url-params-shared-by-literal
  "The names in the query strings of the URLs the dashboard's markup writes are literals in nido.ui.views and nido.ui.components.ask, and the server side reads each back by a literal of its own, so no definition is shared and a rename on one side breaks the other without either saying so. The catalog is the one exception the split adds rather than inherits: its three names are written and read in nido.ui.catalog alone, from one table, so nothing repeats them."
  {:evidence "round" :reads [ui-views ui-server ui-components-ask ui-catalog] :kind "guarantee" :source "judged"})

(Claim every-block-has-a-scene
  "Every function and block the component modules publish that answers markup or words has at least one named scene in the catalog's registry, a function answering words given a scene that shows them, and the question card's scenes cover one question, several questions, pending, a failed action, no recommendation, an evidence box, and a question too long to read in one line. A test holds the registry to every published one, renders every registered scene, and fails on one that throws or renders nothing, and on a registered block's that lost the scope the block's parts are named under."
  {:evidence "test" :owner ui-catalog-scenes :reads [ui-catalog-scenes canvas.ui.surface/groups] :kind "guarantee" :source "judged"})

(Claim catalog-renders-what-the-app-renders
  "GET /_catalog's page lists the registry's block vocabularies in a sidebar and renders every scene of the selected one, each by calling the same function the dashboard calls, in the stylesheet every nido chrome emits, with Datastar loaded from the one script element libraries-ui-wire publishes, which the dashboard's pages load it from too; it holds no copy of anything it shows, so a scene that looks wrong is the block being wrong, never the catalog disagreeing with the app."
  {:evidence "round" :owner ui-catalog :reads [canvas.ui.surface/catalog-page ui-catalog] :kind "guarantee" :source "judged"})

(Claim catalog-is-unlinked
  "The catalog's scene page reads nothing of nido's state: only the registry, its query string, and the clock its sample ages are told by. Of the catalog only its chat reaches a process: through its conversation, the preview, and the verbs that publish or throw away its session's change."
  {:evidence "round" :owner ui-catalog :reads [canvas.ui.surface/catalog-page canvas.ui.surface/chat-page] :kind "guarantee" :source "judged"})

(Claim catalog-is-unlinked-served-by-the-handler
  "GET /_catalog is served by the one dashboard handler, handle-request, on every dashboard."
  {:evidence "round" :owner handle-request :reads [handle-request] :kind "guarantee" :source "judged"})

(Claim catalog-is-unlinked-served-by-the-handler-only-through-development-tile-and-presentation
  "The product reaches /_catalog only through the Development page's tile and the presentation page, which embeds nido's catalog as /_catalog?embed=1."
  {:evidence "round" :owner ui-server :reads [handle-request ui-server] :kind "guarantee" :source "judged"})

