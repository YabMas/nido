(ns canvas.claims.ui-house-controls
  "The claims the house-controls design commits the web dashboard to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.libraries.ui :refer [libraries-ui-style]]
            [canvas.strata :refer [ui-visual-language ui-blocks]]
            [canvas.ui.surface :refer [ui-views ui-stylesheet ui-registry ui-catalog-scenes
                                       ui-components-ask ui-components-dialog]]))

(Claim one-producer-of-controls
  "The control set is the only producer of a button, input, textarea or select element in the web dashboard's markup; pages, blocks and nido's catalog chrome call its functions."
  {:evidence "round" :owner canvas.ui.surface/ui-components-control :reads [canvas.ui.surface/ui-components-control] :kind "guarantee" :source "judged"})

(Claim one-rule-per-control-kind
  "Each kind of control is styled only by the control set's own rule for it: no other rule, in ui-stylesheet or any block registration, styles a button, input, textarea or select, either by element or under a container selector."
  {:evidence "round" :owner canvas.ui.surface/ui-components-control :reads [canvas.ui.surface/ui-components-control] :kind "guarantee" :source "judged"})

(Claim every-control-class-styled
  "Every class the control set writes on a control is named by a rule in the assembled stylesheet."
  {:evidence "round" :owner canvas.ui.surface/ui-components-control :reads [canvas.ui.surface/ui-components-control] :kind "guarantee" :source "judged"})

(Claim fields-one-look
  "Text input, textarea and select share one sunken-field look at one size, with one focus treatment. A field's width is set by the layout it sits in, never by a variant of the field."
  {:evidence "round" :owner canvas.ui.surface/ui-components-control :reads [canvas.ui.surface/ui-components-control] :kind "guarantee" :source "judged"})

(Claim one-quiet-button
  "Every borderless or icon button is the set's quiet button. The icon-only form cannot be rendered without an accessible label."
  {:evidence "round" :owner canvas.ui.surface/ui-components-control :reads [canvas.ui.surface/ui-components-control] :kind "guarantee" :source "judged"})

(Claim choices-are-house-controls
  "A selectable option is the control set's choice card, with its chosen and primary states: an Ask's options are drawn with it, and its question stepper is drawn with the quiet icon button."
  {:evidence "round" :owner ui-blocks :reads [ui-blocks] :kind "guarantee" :source "judged"})

(Claim no-inline-style
  "Markup nido's server writes in src/nido/ui carries no inline style, with no exception for custom properties: spacing and type go through classes over the tokens, and a value computed from data, the fleet bar's fill for instance, is carried by a control whose element takes it natively (a meter's value); a value the page's own script measures from the live layout at runtime, such as the chat log's --chat-tail scroll room, is outside the rule, by the person's answer, and the written rule says so."
  {:evidence "round" :owner canvas.ui.surface/ui-components-control :reads [canvas.ui.surface/ui-components-control] :kind "guarantee" :source "judged"})

(Claim blocks-own-their-rules
  "ui-registry assembles, once, the rules blocks' registrations carry, each that block's own, with ui-stylesheet's, which hold nido's other rules (the control set's and nido's catalog page's among them), into the one stylesheet every chrome under src/nido/ui emits, none of those chromes emitting rules of its own, and it holds none of the UI library's catalog chrome rules, which the library's catalog page, framing that stylesheet, keeps in its catalog layer."
  {:evidence "round" :owner ui-registry :reads [ui-registry canvas.ui.surface/assembled-stylesheet] :kind "guarantee" :source "judged"})

(Claim catalog-shows-the-set
  "Every public function of the control set has a scene in /_catalog that calls it, and the catalog test's public-function check covers the set's namespace."
  {:evidence "round" :owner ui-catalog-scenes :reads [ui-catalog-scenes] :kind "guarantee" :source "judged"})

(Claim rule-stated-generically
  "CLAUDE.md and docs/reference/ui-principles.md each state, as a rule for all dashboard UI and not only for form fields, that UI is built from house-style, purpose-made components and never from ad-hoc markup or inline styling. Each names where the set lives, how a new component is added (a function, its one rule and its scene) and the test that holds the rule. Each also says the inline-style ban covers the markup the server writes, and that a value script measures from the live layout at runtime is outside it."
  {:evidence "round" :owner ui-visual-language :reads [ui-visual-language] :kind "guarantee" :source "judged"})
