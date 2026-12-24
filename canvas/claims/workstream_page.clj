(ns canvas.claims.workstream-page
  "The claims the workstream-page design commits the web dashboard to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.ui.surface :refer [ui-views workstream-pane workstreams-page workstream-page
                                       handle-request]]))

(Claim page-hosts-the-pane
  "GET /workstreams/<p>/<ws-id> answers workstream-page, which draws that workstream's content from the screen selection's :ws, :dev-states and :machine through the same pane regions workstream-pane composes for the board, with the Ask set in a panel of its own the person can move, and draws no board (#workstreams) and no other workstream content of its own."
  {:evidence "test" :owner ui-views :reads [workstream-page workstream-pane workstreams-page] :kind "guarantee" :source "judged"})

(Claim page-is-live-through-its-own-poll
  "On the workstream's page the pane acts through the routes the board's pane uses [pane-is-self-refreshing]; an action whose posted signals name the page answers with the page's regions — the pane that replaces #ws-pane, its tail and its Ask, which the page draws apart — rather than the board's #ws-pane alone. Its poll is the one route the page has of its own, /_fragment/workstream-page/<project>/<ws-id>, which answers with those same regions at the reader's position, read in one request read."
  {:evidence "round" :owner canvas.ui.surface/ui-server :reads [handle-request canvas.ui.surface/ui-server] :kind "guarantee" :source "judged"})

(Claim page-is-live-through-its-own-poll-ask-names-its-page
  "Every action of the ask a workstream's pane draws is rendered to send, beside its own signals, the signal that names the page it is on, so an answer given on the workstream's page posts that page's name."
  {:evidence "round" :owner ui-views :reads [ui-views] :kind "guarantee" :source "judged"})

(Claim pane-links-to-page
  "workstream-pane, for any workstream but a bare watched-view row, renders a link to /workstreams/<p>/<ws-id> in its heading on every host, and takes no argument saying which page it is drawn on."
  {:evidence "test" :owner workstream-pane :reads [workstream-pane] :kind "guarantee" :source "judged"})

(Claim pane-links-to-page-page-hides-link
  "The workstream page hides the pane's link to /workstreams/<p>/<ws-id> by a stylesheet rule scoped to the page."
  {:evidence "test" :owner ui-views :reads [workstream-pane ui-views] :kind "guarantee" :source "judged"})

(Claim page-full-width
  "The workstream page gives the shell's whole content area to the dock frame under its way back to the board: no grid column beside it and no width rule narrower than the content area on the pane's container, the pane filling it until the person arranges the panels otherwise. Markdown prose and the Ask's words inside keep the reading measure."
  {:evidence "round" :owner workstream-page :reads [workstream-page] :kind "guarantee" :source "judged"})

(Claim one-page-href
  "ui-views builds the path of a workstream's page in one function, and every link that names one workstream as a destination outside the board's own rows and Needs-you's rows — the open-the-gate links, hold rows, recovery rows, pickup results, the gate-action confirmation, the drains' slice links and the pane's own link — uses it."
  {:evidence "round" :owner ui-views :reads [ui-views] :kind "guarantee" :source "judged"})
