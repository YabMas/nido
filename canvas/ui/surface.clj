(ns canvas.ui.surface
  "Self-spec: `nido.ui.*` — the TUI, the web dashboard, and the views behind them.

   The band that is SEALED behind the work plane: these reach `WorkPlane` to act, `View` to
   read, `Control` for the daemon and `Report` for the value they render, and nothing beneath.
   That is what stops a surface inventing a stage transition or reading a record the work plane
   has an opinion about."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.control :as control]
            [canvas.coordinator.control.release :as control-release :refer [ReleaseStanding UpdateOutcome]]
            [canvas.coordinator.view.host :refer [HostModel]]
            [canvas.coordinator.view.machine :refer [MachineModel]]
            [canvas.coordinator.view.spend :refer [SpendModel]]
            [canvas.coordinator.report :as report]
            [canvas.coordinator.work :as work :refer [Screen]]
            [canvas.integration.acp :as acp]
            [canvas.libraries.ui :as lib]
            [canvas.session.chat :as chat]
            [canvas.session.preview :as preview]
            [canvas.ui.held :as held :refer [Taken]]
            [canvas.ui.person-key :as person-key]
            [canvas.ui.presentation :as presentation]
            [canvas.platform.runtime :as runtime]
            [canvas.ui.structure :as structure]
            [canvas.ui.domain :as domain]
            [canvas.vocab.claim :refer [Claim]]
            [fukan.common.typing.malli]))

(Kind ViewState
  "What a request or a keypress means, as state: which scope, which tab, which selection.

   The single input the screen is derived from — so a URL and a TUI keystroke that mean the same
   thing produce the same screen, and the dashboard is bookmarkable for free.")

(Module ui-view-state
  "Turning a request into view-state."
  {:child [ViewState]}
  (Operation known-form
    "A text where it has the form of a project's or a workstream's name, nil where it can be the name of none."
    {:signature [:=> [:cat [:maybe :string]] [:maybe :string]]})
  (Operation parse "A request as view-state."
    {:signature [:=> [:catn [:req :map]] ViewState]}))

(Module ui-markdown
  "Markdown as renderable markup."
  (Operation render "A markdown string as hiccup; `{:links? false}` renders its links as their
    text, for a host that is itself interactive (an option inside its <button>)."
    {:signature [:function
                 [:=> [:catn [:s [:maybe :string]]] :any]
                 [:=> [:catn [:s [:maybe :string]] [:opts [:map [:links? {:optional true} :boolean]]]] :any]]}))

(Module ui-stylesheet
  "nido's visual language, as the UI library takes it.

   HIDES the token values and nido's shared and per-page layout rules, among them nido's catalog
   page's: the token values, read from resources/nido/tokens.edn — colour, type, space, radius,
   shadow, motion — and every class rule no block registration carries. None of its own rules
   names a control element or a control by its container. The control set's rules are not its
   secret: it passes them on beside its own. It assembles nothing; `ui-registry` hands these to
   the library beside the registrations, so no chrome can emit a stylesheet of its own.

   Its interface is the class names markup may write, and `stylesheet` — the tokens, its own
   rules and the control set's, handed to the library."
  (Operation stylesheet
    "nido's inputs to the library's stylesheet call: `:tokens`, the token map, `:rules`, the
     text of every rule no block registration carries — its own and the control set's — and
     `:beneath`, the dock frame's layer, so those rules skin the frame."
    {:signature [:=> [:catn] :map]}))

(Module ui-components-control
  "The dashboard's house controls: one public function per kind of control, and the one rule
   that styles each.

   HIDES how each kind of control is drawn: its element, its class, its variants and the one rule
   that styles it. The kinds are the button (default, primary, danger), the quiet and icon-only
   button, the link drawn as a button, the selectable choice card, the sunken text input,
   textarea and select at one size, the compact dropdown for chrome, the labelled field, the form section with its heading, the
   meter that shows a fraction (the fleet bar's fill), the sparkline that draws a series (a
   drain's census trend), the tabs that link a page's views, the stat that shows one key figure,
   the steps that show a sequence and where it stands, the chart that draws readings over time with marks (a drain's
   burndown), the figure that shows one measured number, partial or unavailable with why, the words
   that say when an old value was taken and that renewing it failed, and the
   hidden and file inputs.

   Its interface is one public function per kind, returning that control's hiccup over the
   caller's own attributes (data-bind, data-on:*, placeholder, label, title) and a closed set of
   emphases — the sparkline, a series of non-negative numbers drawn as an SVG figure, among them; and the rules for those classes, which reach the assembled stylesheet through
   ui-stylesheet. It is the only writer of a button, input, textarea or select element in the
   dashboard's markup."
  (Operation button "A button in one of three emphases: default, primary, danger."
    {:signature [:=> [:catn [:attrs :map] [:content [:* :any]]] :any]})
  (Operation link-button "A link drawn as a button, in the button's emphases."
    {:signature [:=> [:catn [:attrs :map] [:content [:* :any]]] :any]})
  (Operation quiet-button "A borderless button for chrome, accent-tinted while it is on."
    {:signature [:=> [:catn [:attrs :map] [:content [:* :any]]] :any]})
  (Operation icon-button
    "A quiet button showing only a glyph; refused without the label that is its accessible name."
    {:signature [:=> [:catn [:attrs :map] [:content [:* :any]]] :any]})
  (Operation choice "A selectable option card, with its chosen, primary and static states."
    {:signature [:=> [:catn [:attrs :map] [:content [:* :any]]] :any]})
  (Operation text-input "A one-line field in the one sunken look, at the one size."
    {:signature [:=> [:catn [:attrs :map]] :any]})
  (Operation textarea "A multi-line field in the same look and size."
    {:signature [:=> [:catn [:attrs :map] [:content [:* :any]]] :any]})
  (Operation select "A choice among fixed values, in the same look and size."
    {:signature [:=> [:catn [:attrs :map] [:options [:sequential :any]]] :any]})
  (Operation dropdown "A compact choice among fixed values for chrome, as wide as its longest option."
    {:signature [:=> [:catn [:attrs :map] [:options [:sequential :any]]] :any]})
  (Operation labelled "A field with its label above it."
    {:signature [:=> [:catn [:label :any] [:control :any]] :any]})
  (Operation form-section "A small form: its heading, then its fields and actions."
    {:signature [:=> [:catn [:heading :any] [:content [:* :any]]] :any]})
  (Operation meter "A fraction as a bar, carried by the element's own value."
    {:signature [:=> [:catn [:attrs :map]] :any]})
  (Operation sparkline
    "A series of non-negative numbers as a line, oldest at the left: its points computed into the
     SVG's own geometry, no style attribute, and the readings in its accessible name."
    {:signature [:=> [:catn [:attrs :map]] :any]})
  (Operation tabs
    "A row of tabs, each a link to its view; the current one marked as the page's current, so a
     tab is kept by the URL and never by state a poll could reset."
    {:signature [:=> [:catn [:attrs :map] [:items [:sequential :any]]] :any]})
  (Operation stat
    "One key figure: its number, its label beneath, and an optional change beside it, marked as a
     rise or a fall in the hue the caller says is good or bad."
    {:signature [:=> [:catn [:attrs :map]] :any]})
  (Operation steps
    "A sequence of steps in a row, each done, current or ahead, the current one named to assistive
     technology as the current step."
    {:signature [:=> [:catn [:attrs :map] [:items [:sequential :any]]] :any]})
  (Operation chart
    "A series of readings over time as a line, with labelled marks at given times — a landing, a
     change of recipe — and breaks where the series restarts: its points computed into the SVG's
     own geometry, no style attribute, and the readings and marks in its accessible name."
    {:signature [:=> [:catn [:attrs :map]] :any]})
  (Operation figure
    "One measured number as text: whole, partial (marked, with why) or unavailable (a dash, with
     why) — so a partial figure never reads as a whole one, nor a missing one as zero."
    {:signature [:=> [:catn [:attrs :map]] :any]})
  (Operation as-of
    "When a value shown was taken, where it is old or could not be renewed, and that its last
     renewal failed, with why — or nothing where neither holds."
    {:signature [:=> [:catn [:taken :map]] :any]})
  (Operation hidden-input "A value the page's script writes and a signal reads."
    {:signature [:=> [:catn [:attrs :map]] :any]})
  (Operation file-input "The hidden file picker a visible control opens."
    {:signature [:=> [:catn [:attrs :map]] :any]}))

(Module ui-catalog-scenes
  "The state functions' named renderings over literal sample data. A block's scenes are carried by
   its own registration; these are the scenes of the functions that stay plain functions.

   HIDES the sample data — which values make a state mark show the state worth looking at. A scene is
   a literal value and a router that goes nowhere, which is what the catalog and its test both
   need, and what makes the blocks' independence checkable rather than asserted."
  (Operation groups
    "How the catalog groups its scenes: one group per vocabulary, in reading order — each
     registered block's scenes as its registration carries them, and the scenes this module
     supplies for each public function of the state marks. ui-registry is the registry; this is
     only its grouping."
    {:signature [:=> [:catn] :any]}))

(Module ui-registry
  "nido's registry of blocks, and the stylesheet assembled over it.

   HIDES which block registrations nido publishes and that the stylesheet is assembled from them
   once, not per request. It collects every block registration of nido's component namespaces with
   the scenes each carries, adds the state functions' scenes `ui-catalog-scenes` supplies, and
   makes the library's one stylesheet call over the token values and rules `ui-stylesheet`
   supplies and those registrations. Every chrome takes the assembled text from here, so
   `ui-stylesheet` never reads a registration."
  (Operation registry
    "nido's registry: each block registration with its scenes, and the state functions' scenes —
     what the library's catalog-page reads."
    {:signature [:=> [:catn] :map] :delegates [groups]})
  (Operation assembled-stylesheet
    "The stylesheet every nido chrome emits, assembled once by the library."
    {:signature [:=> [:catn] :string] :delegates [stylesheet registry]}))

(Module ui-components-notice
  "What the dashboard says that asks no move on any workstream: over the page a person is on, of
   something they did there, and among Operations' cards, of something nido could not do itself.

   HIDES the words and the look. A notice over a page covers a corner and takes no focus; one among
   the cards is a card. It reads nothing and keeps no state: where it is drawn, when it is seen and
   what putting it away does are the caller's."
  (Operation refused-act
    "That what was just pressed did nothing, for want of the dashboard's key in this browser, and the
     command that hands it over; or, with none, that this is a preview, which only reads."
    {:signature [:=> [:catn [:command [:maybe :string]] [:dismiss :string]] :any]})
  (Operation preview-standing
    "How a chat's preview stands where none answers, and what moves it on, as the frame that shows it
     reads it."
    {:signature [:=> [:catn [:standing :map] [:busy? :boolean] [:nido :string]] :any]})
  (Operation ops-notice
    "An operational notice among Operations' cards: a title, a headline and its lines, which say what
     to do. No link of its own."
    {:signature [:=> [:catn [:notice :map]] :any]})
  (Operation failed-upgrade
    "The upgrade the landings owed that failed: the commit nido's services are not on, why, and what
     puts them there; or that whether one failed could not be read, and what to ask. A command is
     printed whole, beginning as it is handed what `nido` is typed as."
    {:signature [:=> [:catn [:upgrade :map] [:nido :string]] :any] :delegates [ops-notice]})
  (Operation cut-off-upgrade
    "The upgrade cut off that the core gave up putting back: what stayed set aside, why, and what a
     person does."
    {:signature [:=> [:catn [:cut-off :map] [:nido :string]] :any] :delegates [ops-notice]}))

(Module ui-components-state
  "A workstream's state as a reader sees it: the words each facet is said in, and the mark that
   says it.

   HIDES how a state is worded and how it is marked — a drain's phase and a slice's state among
   them — which word a position reads as, which
   glyph and which semantic colour mark it, the kind the person is needed in among them, and
   when a mark is lit rather than muted. One table
   per facet, so a second wording cannot exist. What it publishes is the marks, and the words
   that sit beside them where a mark is not enough — a review round's progress, an arc stage's
   heading, the status heading — each over the part of the state it says; a chip's title also
   carries any words its caller adds.

   The state level reaches `View` for one function — the single wording of what a workstream is doing, which
   the TUI says too. Taking that wording as a caller's string instead would let two surfaces
   word it differently, which is the thing the one labeller exists to prevent, so the dependency
   is kept and the level is not self-contained."
  (Operation origin-badge "A workstream's origin as a badge."
    {:signature [:=> [:catn [:origin :keyword]] :any]})
  (Operation stage-chip "A board stage as a chip."
    {:signature [:=> [:catn [:stage :any]] :any]})
  (Operation position-chip
    "Where the pipeline says a row is. Muted by default and lit while the category the caller
     hands it — the activity's :needs — names one, because that is the distinction a board is
     scanned for; that category in needs-words, what would move it, and any caller's extra tip are
     the chip's title."
    {:signature [:=> [:catn [:position [:maybe :map]] [:tip [:? :any]] [:needs [:? [:maybe :keyword]]]] :any]})
  (Operation state-mark
    "Whether anything is happening in a workstream, as one mark and no words. What runs and who
     owes the next move are the mark's title; a merge keeps its words."
    {:signature [:=> [:catn [:status [:maybe :map]] [:doing [:maybe :map]]] :any]})
  (Operation round-label
    "The words beside a running stage row: where a review round has got, and nothing for any
     other activity — which is why it answers with a string or nothing, where every other member
     here answers with markup."
    {:signature [:=> [:catn [:doing [:maybe :map]]] [:maybe :string]]})
  (Operation land-trail
    "The words of the Land rung's line, of round-label's kind: `granted` while the core holds the
     person's grant, then each step the landing recorded, oldest first — an ejection kept after the
     re-queue that follows it — or nothing for a landing with neither."
    {:signature [:=> [:catn [:trail [:maybe :map]]] [:maybe :string]]})
  (Operation phase-chip "Which landing of a phased plan a row is in, or nothing."
    {:signature [:=> [:catn [:phase [:maybe :map]]] :any]})
  (Operation drain-phase-tag
    "A drain's phase as a chip in the hue of the party owing its next move: the person's where a
     recipe waits on their approval or the drain on their close, the working hue while nido or the
     coordinator has it, ok once closed."
    {:signature [:=> [:catn [:phase :keyword]] :any]})
  (Operation slice-state-tag
    "A drain slice's board column as a chip: the person's hue while it awaits their Land, the
     working hue while it is built, reviewed, cleared or landing, ok once landed, and muted as
     closed once it was closed without landing. A cleared slice still held from landing is worded by
     where the pipeline places it, `waits`, in place of the column."
    {:signature [:=> [:catn [:column :keyword] [:waits [:? [:maybe :map]]]] :any]})
  (Operation establish-state-tag
    "An Establish workstream's state as a chip: the person's hue while a proposed outcome awaits
     them, the working hue while it stress-tests, ok once established, muted once invalidated or
     closed without an outcome."
    {:signature [:=> [:catn [:state :keyword]] :any]})
  (Operation drain-phase-steps
    "A drain's phase as the header's five steps — Chartered, Recipe approved, Draining, Exhausted,
     Closed — each worded and marked done, current or ahead, as the items the steps control draws."
    {:signature [:=> [:catn [:current :keyword]] :any]})
  (Operation site-state-tag
    "A drain site's status — untouched, planned, in a slice, landed, residue, exempt — as a chip in
     its own hue, the same one Coverage colours the site in; exempt (the counter's scope rule) and
     residue (the coordinator's call on an in-scope site) never share a word or a hue."
    {:signature [:=> [:catn [:status :keyword]] :any]})
  (Operation owner-tag
    "Who owes a drain's next move — the person, the coordinator, a slice, nido — as a chip in that
     party's hue."
    {:signature [:=> [:catn [:owner :keyword]] :any]})
  (Operation status-heading "The status section's heading: the position label, which nothing replaces
    — what runs, a merge's words included, is the state mark's beside it — and that the person is
    needed, in the category's words, while the workstream's activity needs them; a position that is
    the core asking them says so itself, and takes only a category other than the ask."
    {:signature [:=> [:catn [:ctx :map] [:doing [:? [:maybe :map]]] [:status [:? [:maybe :map]]]] :any]})
  (Operation arc-name "One arc stage's heading."
    {:signature [:=> [:catn [:stage :any]] :any]})
  (Operation arc-records-standing
    "What became of an arc stage's records, where that is said beside their count: that a stale
     stage's no longer stand, and nothing for any other."
    {:signature [:=> [:catn [:state :any]] [:maybe :string]]})
  (Operation needs-mark
    "The needs-you mark: the dot that says the next move is a person's in no kind in particular
     — an aggregate such as a project's drop-down entry, or a category no kind names. Its title
     is the caller's to word."
    {:signature [:=> [:catn [:title [:? :string]]] :any]})
  (Operation error-mark
    "The error mark: the machine stopped on a failure, and the person's move is its recovery — the
     system-error kind's mark. Its title is the caller's to word."
    {:signature [:=> [:catn [:title [:? :string]]] :any]})
  (Operation queued-landing-line
    "How a row says its workstream's change stands in the landing queue: its place, what nido is
     doing with it at this step, and why it was last put back or stopped, in the landing's words."
    {:signature [:=> [:catn [:queued :map]] :any]})
  (Operation rebase-held-back-line
    "How a row says that nido has long not brought its workstream onto a moved main: since when, and
     why in a few words, the whole of it in the line's title."
    {:signature [:=> [:catn [:held :map]] :any]})
  (Operation rebase-held-back-note
    "The same in the workstream's detail, with all the newest try said."
    {:signature [:=> [:catn [:held :map]] :any]})
  (Operation gate-standing
    "How a needs-you card says where its request stands: working while its resolve runs, parked on
     the session it waits in, else the category's word."
    {:signature [:=> [:catn [:gate :map]] :string]})
  (Operation winddown-words
    "How a closed workstream still holding live sessions says where it stands: stopping while its
     bring-down runs, else how it closed and what it still holds."
    {:signature [:=> [:catn [:row :map]] :string]})
  (Operation needs-words
    "How every surface says the kind the person is needed in — an ask, a landing, a system
     error, an unread chat — so the mark, the heading, the arc and the card word it alike."
    {:signature [:=> [:catn [:needs [:maybe :keyword]]] :string]})
  (Operation needs-category
    "The category alone, in the words needs-words says it in, for a surface that already says the
     person is needed; nothing for an unnamed one."
    {:signature [:=> [:catn [:needs [:maybe :keyword]]] [:maybe :string]]})
  (Operation needs-kind-heading "The heading of a list holding only one needs kind's items."
    {:signature [:=> [:catn [:kind :keyword]] :string]})
  (Operation kind-mark
    "The mark of one needs kind — a raised hand, a rocket, an octagon holding an exclamation, a
     speech bubble — the only glyph any surface says that kind with, in the needs colour, titled
     with the kind's needs-words unless its caller words it."
    {:signature [:=> [:catn [:kind :keyword] [:title [:? :string]]] :any]})
  (Operation unread-chat-mark
    "The unread-chat kind's mark as a row listing a workstream carries it, titled with what
     happened in the chat pinned there since the person last looked."
    {:signature [:=> [:catn] :any]})
  (Operation needs-kind-mark
    "The mark a state is said with wherever the person is needed — a board row, a needs-you row,
     an arc stage: the kind's own mark when the category names one, the needs-you dot when none
     does, titled with the category's needs-words unless its caller words it."
    {:signature [:=> [:catn [:needs [:maybe :keyword]] [:title [:? :string]]] :any]})
  (Operation arc-mark
    "The mark for one arc stage: what is happening there right now if anything is — the person
     waited on, titled with the category they are needed in, or an agent working — and otherwise
     what the stage's records amount to."
    {:signature [:=> [:catn [:state :any] [:now :any] [:needs [:? [:maybe :keyword]]]] :any]}))

(Module ui-components-row
  "The scannable list rows, registered with the UI library as four blocks: `board-row`, one
   selectable Workstreams row; `gate-row`, one needs-you row in the category the person is needed
   in, previewing the question it asks or what it waits on; `winddown-row`, a closed workstream still
   holding live sessions, with one action; and `arc-row`, one stage of a workstream's arc, whose
   click is an action the pane routes.

   HIDES what a row puts where and how dense it is. Each renders over the row's value as props
   and the page's router, so a row names no page's URL scheme and any surface can list one. A row
   listing a workstream the page says has news in a side chat pinned to it draws the unread-chat
   kind's mark, which the marks level draws.
   Written in `ui-components-state`'s marks; its rules are nido's, because the classes it is
   drawn with are shared with the pages around it.")

(Module ui-components-ask
  "One Ask, offered for answer, registered with the UI library as two blocks: `card`, the Ask
   answered — its questions one at a time, their options, and every action the gate offers
   beside what it does — and `bar`, one action set, the single renderer behind every gate's
   controls. They are values, not functions: each renders through the library over props, the
   context and the page's router alone, on the workstream's id as its instance.

   HIDES how one Ask is offered — question order, which choice is primary, where consequence sits
   relative to the button that carries it — the key each question's answer is posted under, and the
   layout rules of its own regions; its options, stepper, reply and evidence fields and buttons are
   the control set's. Its interface is the card and bar block registrations, and `picks`.

   Each block declares its actions as data, and the server reads a gate's posted body only
   through the decoder the same declaration derives, and a card's answers out of what that read
   only through `picks`, so no posted name is repeated on two sides."
  (Operation picks
    "What a card's submit posted, as one pick per question in question order: its letter, the words
     written about it, both, or neither for one left open, each question keeping its place."
    {:signature [:=> [:catn [:decoded :map]] [:vector :map]]}))

(Module ui-components-chat
  "A conversation with an agent, registered with the UI library as two blocks: `panel`, the side
   panel — a bar with its toggle and New conversation, the transcript, the turn's status row and
   the composer with its picks and staged images, and, given several conversations, each as a
   full-width row stacked under the last with its mark and pin control, one open beneath its
   row — and `change-bar`, the conversation's unlanded change with Publish and Cancel, each
   confirmed in place.

   HIDES how a chat panel and its composer are laid out: item order, folding, the status row, the
   composer and its picks. Its icon buttons, composer textarea and attach input are the control
   set's. Its interface is the panel and change-bar block registrations.

   Each renders over a transcript value as props, the explicit context and a caller's router;
   every control is an action the panel declares — send, stop, reset, the stream, a permission
   answer, a pick removed, an image unstaged, the picks synced — and its draft, picks, busy flag,
   open state and pending reset are signals its morph contract seeds where missing. The panel
   renders one part alone when its props name it, on the same instance, which is how a stream
   patches an item, the status row, the chips, the staged images or the log in place.")

(Module ui-components-dialog
  "A dialog, registered with the UI library as one block: a native <dialog> opened by its own
   trigger, with a title that labels it, a body, and optionally a footer of closing controls.

   HIDES the native-dialog mechanics: the trigger names it in commandfor and asks for show-modal,
   so the platform owns the top layer, focus moving in and back out, and Escape, and whether it
   is open lives in the DOM alone — no script and no signal holds it. Its close button and
   footer buttons are the control set's. Its interface is the dialog block registration, whose
   props are a :title and :trigger, :body and optional :footer render functions.

   Its parts carry data-scope and data-part, and their ids and ARIA derive from one instance id,
   so its title labels it. The slots — trigger, body, footer — are render functions each handed
   the attrs its part must spread; which control closed it is its one signal, `returned`.")

(Module ui-components-domain
  "A project's Lexicon vocabulary as fukan reads it from the code, as one function, `readings`,
   over the value fukan's `domain` verb prints.

   HIDES how a vocabulary is laid out: each vocabulary's shapes — entities, then value shapes —
   with what each refers to and what holds it, how much of it the code speaks as a meter, and the
   words nothing speaks; a shape opening onto its attributes, each spoken by name, through what
   embeds it, or not at all; then the readings across vocabularies, each only when non-empty.
   Every figure is fukan's, as printed: it judges no reading and reads nothing else. Built from the
   control set."
  (Operation readings
    "A project's vocabulary as fukan reads it: each vocabulary, its shapes and attributes and how
     much of each the code speaks, then where the words are written, how far they travel, who
     speaks which vocabulary, the translators and the unread claims."
    {:signature [:=> [:catn [:readings :map]] :any]}))

(Module ui-forms
  "What the forms the dashboard's pages draw outside a block post: the start of a drain and the
   rejection of its recipe proposal, the start of an Establish session and the rejection of its
   proposal, the pasted ticket and the staging findings.

   HIDES the signal each field is typed into, and which fields a form may leave out. A page binds
   its controls to the names a form declares and the server reads the body back by the same
   declaration, so neither spells a field itself."
  (Operation form
    "A form as an action of the UI library; one drawn once per row, for the row given."
    {:signature [:=> [:catn [:k :keyword] [:row [:* :any]]] [:vector :any]]})
  (Operation bound "The signal a field of a form is typed into."
    {:signature [:=> [:catn [:form [:vector :any]] [:k :keyword]] :string]})
  (Operation finding-asking "The signal naming which finding of a round asks whether it is done."
    {:signature [:=> [:catn [:ws-id :string] [:round :int]] :string]})
  (Operation posting "The expression that posts a form to a URL."
    {:signature [:=> [:catn [:form [:vector :any]] [:url :string]] :string]
     :delegates [lib/expression]})
  (Operation posted
    "What a form posted: its declared fields through the library's decoder, or the decoder's named
     failure."
    {:signature [:=> [:catn [:form [:vector :any]] [:body [:maybe :string]]] :map]
     :delegates [lib/decode]}))

(Module ui-components-finding
  "What a findings round still owes, as the person works through it: one row per open finding, the
   most pressing first, each with a field for what fixed it, the button that marks it done and the
   question that button asks first.

   HIDES how a finding is laid out and in which order, and how the question is asked. The signal a field is typed into and the
   request a button makes are its caller's router's. It stands with `ui-components-drain`, outside
   the levels."
  (Operation open-findings "The open findings of a round, or nothing when none is open."
    {:signature [:=> [:catn [:owed :map] [:asking :string] [:router fn?]] :any]}))

(Module ui-components-drain
  "A drain as the person operates it, as four functions over the value `View` reads a drain as:
   `index`, the open drains one row each; `start-form`, the start of a drain; `tab`, one tab of a
   drain's page under the header every tab carries; and `signals`, the page state those tabs read.

   HIDES how a drain is laid out — the index's columns, the header, the Needs-you cards, the
   progress figures and burndown, the slices board, coverage by area, the recipe as a document
   and the activity ledger — and which page signals hold a tab's folds, filter, selection,
   confirms and typed reasons, so the poll's morph never resets them. Written in the control
   set and `ui-components-state`'s drain marks.

   Every link and request it draws is its caller's router's, given an action and its params — a
   drain's page and a workstream's page as URLs, an act on a drain and the start as whole
   requests, so it spells no request itself — and the catalog renders it posting nowhere while
   the dashboard renders it posting to its routes. The element a poll patches, and its id, is
   the page's. It belongs to no stratum yet: it is a page's composition moved out of `ui-views` so
   the catalog can show it, reads a clock for how long ago a thing happened, and is not a block
   value — so it stands with `ui-views`, outside the levels, until its own level is read."
  (Operation index
    "The drains index: one row per open drain linking to its page — its progress as a meter, its
     census as a sparkline, its slices in flight, its exempt figure and the decisions it owes the
     person — a project whose drains could not be read, with why, and what an act was refused for."
    {:signature [:=> [:catn [:drains [:vector :map]] [:router fn?] [:notice [:maybe :string]]] :any]})
  (Operation start-form
    "The person's start of a drain: its project unless the scope names one, its exit criterion,
     and what established the pattern — a concluded Establish workstream or a landed commit."
    {:signature [:=> [:catn [:router fn?] [:ctx :map] [:open? :boolean] [:established [:sequential :map]]] :any]})
  (Operation tab
    "One tab of a drain's page under its header: Overview (needs you, progress, the slices board,
     misfits and residue), Coverage (sites by area), Recipe (the recipe as a document, its versions
     and proposals) or Activity (its ledger in time order), and what an act was refused for."
    {:signature [:=> [:catn [:drain :map] [:tab :keyword] [:router fn?] [:notice [:maybe :string]]] :any]})
  (Operation signals
    "The page signals a drain's tab holds its folds, filter, selection, confirms and typed reasons
     in, as a JSON object a page seeds only where it lacks one."
    {:signature [:=> [:catn [:drain :map]] :string]}))

(Module ui-views
  "The dashboard's pages and fragments, and the twenty per-kind cards a ledger record reads as.

   Fragment-first, because the dashboard updates in place — a click re-renders one fragment
   rather than a page, which is why every region a click or a poll replaces is addressable on
   its own.

   HIDES which blocks each page is composed of, and how a record of each kind reads. The blocks
   themselves are not here: the stylesheet, the state marks, the rows and the ask are levels of
   their own, and a page is written in them. The record cards are the one vocabulary still
   sharing this boundary with the pages, and the reason is in the design that moved the others
   out — a card is read from a ledger record's shape, and reading twenty of those apart is a
   different job from the blocks a person iterates on. Its rows listing workstreams, on the board
   and on Needs you, say which workstreams have a side chat with news. The top bar's layout is
   its: one icon and count per needs kind for the focused project, and a project drop-down whose
   entries say where the person is needed, all read from the tally the server hands it."
  (Operation rail-status-fragment "The top bar's live bits, from the request's tally: the focused project's count of each needs kind, each drop-down entry's mark, and how the daemon is."
    {:signature [:=> [:catn [:ctx :map]] :any]})
  (Operation fire-signal "The signal name for one field of a fire form."
    {:signature [:=> [:catn [:trigger-name :any] [:k :keyword]] :string]})
  (Operation fleet-card "What the fleet costs, and whether another session fits."
    {:signature [:=> [:catn [:fleet [:maybe :map]] [:scope [:? [:maybe :string]]] [:taken [:? [:maybe Taken]]]] :any]})
  (Operation ops-panel-fragment "The ambient ops chrome: daemon, halt, breakers — each open one saying how many fires it holds — the held fires awaiting a person's Fire or Discard, triggers, fleet."
    {:signature [:=> [:catn [:ctx :map]] :any] :delegates [fleet-card fire-signal]})
  (Operation shell
    "The page chrome every page sits inside: a top bar — the project drop-down, marking each project
     the person is needed in, and the focused project's needs kinds, an icon and count each — and a
     sidebar of the focused project's slices. An act refused for want of the dashboard's key is said
     over it."
    {:signature [:=> [:catn [:ctx :map] [:body :any]] :any] :delegates [assembled-stylesheet lib/script refused-act]})
  (Operation needs-fragment "The home column: what needs the person in the focused project, one section per kind — or the one kind the request names — each headed by its mark and count."
    {:signature [:=> [:catn [:ctx :map]] :any]}
    (Claim unknown-red-is-no-unread-project
      "Where the focused project's gates were read and only whether its scheduled triggers are red is not known, Needs you lists the gates that were read, says among the system errors, with why, that whether a scheduled trigger failed is not known, and never that the project is not loaded or that its gates could not be read."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation gate-action-confirm-fragment "The immediate confirmation a gate action swaps in."
    {:signature [:=> [:catn [:action-id :any] [:project :project/id] [:ws-id :workstream/id]
                            [:pane-id :string] [:page? [:? :boolean]]] :any]})
  (Operation gate-action-skip-fragment "What is rendered when a gate action is not offered."
    {:signature [:=> [:catn [:msg :string] [:project :project/id] [:ws-id :workstream/id]
                            [:pane-id :string] [:page? [:? :boolean]]] :any]})
  (Operation needs-page "The home page: the list of what waits on you beside the pane of the workstream a row selects."
    {:signature [:=> [:catn [:ctx :map] [:data :map]] :any]
     :delegates [shell needs-fragment workstream-pane]})
  (Operation workstreams-fragment "The selected tab's stage groups."
    {:signature [:=> [:catn [:ctx :map]] :any]})
  (Operation workstream-pane "The read-only ledger pane for one workstream."
    {:signature [:=> [:catn [:ws :map] [:session-dev-states [:? :any]]] :any]
     :delegates [status-heading state-mark
                 report/report->markdown render]})
  (Operation pickup-bar "The paste-a-ticket bar."
    {:signature [:=> [:catn [:project :project/id]] :any]})
  (Operation pickup-result-fragment "What a pickup attempt swaps in."
    {:signature [:=> [:catn [:result :map] [:opts :map]] :string]})
  (Operation workstreams-page "The Legacy slice: the focused project's board and its ledger pane."
    {:signature [:=> [:catn [:ctx :map] [:data :map]] :any]
     :delegates [shell workstreams-fragment workstream-pane pickup-bar]})
  (Operation workstream-page
    "One workstream's own page: a dock frame around the pane — the second host of workstream-pane,
     drawn from the same selection the board's pane is — holding the Ask's embed slot between its
     regions, and the Ask as a panel of its own. The browser arranges the panels and keeps the
     arrangement; nothing of it reaches the server."
    {:signature [:=> [:catn [:ctx :map] [:data :map]] :any]
     :delegates [shell]})
  (Operation workstream-page-fragment
    "What keeps a workstream's own page current: #ws-pane, #ws-pane-tail and #ws-ask, one HTML
     string each, and nothing of the frame around them."
    {:signature [:=> [:catn [:ws :map] [:session-dev-states :any] [:machine-facts :any]]
                [:sequential :string]]})
  (Operation recovery-fragment
    "Session recovery: counts, one row per live or recently settled cause, and the activity
     feed — or a notice when recovery could not be read."
    {:signature [:=> [:catn [:overview [:maybe :map]]] :string]})
  (Operation operations-home-cards
    "One card per operational concern — its name, whether it needs a person, a line or two —
     read from the same values its own page renders, so a card and its page cannot disagree.
     A concern that could not be read says so on its card rather than reading as zero, and a held
     one says when it was read once it is old or could not be renewed; the
     review-queue card appears only where some project declares the grooming trigger, and the
     nido release card says whether the clutch's release is current or behind nido's main, never
     current over a fetch of origin that is not fresh. The schedules card appears only where some
     project declares a scheduled trigger, and lists every scheduled trigger with its next fire and
     its last fire's outcome, red ones first. Beside
     them, the operational notices — host casualties to revive, an upgrade that failed, one cut off that could not be put back — each only
     when there is one: what nido wants a person to know that is no workstream's question."
    {:signature [:=> [:catn [:recovery [:maybe :map]] [:queues [:maybe [:vector :map]]]
                  [:notices [:maybe :map]] [:host [:maybe HostModel]] [:release [:maybe ReleaseStanding]]
                  [:schedules [:maybe :map]] [:ages [:? [:maybe :map]]]] :any]
     :delegates [ops-notice failed-upgrade cut-off-upgrade]})
  (Operation schedules-fragment
    "Every scheduled trigger, one row each: its project and name, its cadence and missed-fire
     policy, whether it is enabled, paused, halted or a dry run, the next fire, and the last
     fire's outcome with its subject and when — a red one naming the subjects from its last
     completed run to the run that failed — or a notice for each project that could not be read."
    {:signature [:=> [:catn [:schedules [:maybe :map]]] :string]})
  (Operation schedules-page
    "The scheduled triggers page under Operations: schedules-fragment, refreshed by a poll."
    {:signature [:=> [:catn [:ctx :map] [:schedules [:maybe :map]]] :any]
     :delegates [shell schedules-fragment]})
  (Operation release-fragment
    "The clutch's nido release: which release runs, the main commit it contains, origin's main as
     last fetched and when, how far behind it is, how the newest update went, and — while the
     release is behind and no update runs — the action that starts one."
    {:signature [:=> [:catn [:standing [:maybe ReleaseStanding]] [:last-update [:maybe UpdateOutcome]] [:taken [:? [:maybe Taken]]]] :string]}
    (Claim the-page-says-when-a-checkout-was-not-put-back
      "For every update outcome that carries :checkout-back, the release page says when the update's checkout was not put back."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation release-page
    "The nido release page: release-fragment, refreshed by a poll."
    {:signature [:=> [:catn [:ctx :map] [:standing [:maybe ReleaseStanding]] [:last-update [:maybe UpdateOutcome]] [:taken [:? [:maybe Taken]]]] :any]
     :delegates [shell release-fragment]})
  (Operation review-queue-fragment
    "Each project's latest review-queue grooming: where it stands, the levers that fit that
     stage (run, approve the undecided, apply the approved), the queue in rank order with each
     ticket's proposed writes and their full text, and the flags."
    {:signature [:=> [:catn [:queues [:maybe [:vector :map]]] [:requested [:set :any]]] :string]})
  (Operation review-queue-page
    "The review-queue grooming: run it, go through its plan ticket by ticket, approve or skip
     each write, and apply what was approved."
    {:signature [:=> [:catn [:ctx :map] [:queues [:maybe [:vector :map]]]
                  [:requested [:set :any]]] :any]
     :delegates [shell review-queue-fragment]})
  (Operation operations-home-fragment "The home's card grid."
    {:signature [:=> [:catn [:cards [:vector :any]]] :string]})
  (Operation operations-home-page
    "Operations' home: a card per concern nido operates on itself, each opening its own page."
    {:signature [:=> [:catn [:ctx :map] [:cards [:vector :any]]] :any]
     :delegates [shell operations-home-fragment]})
  (Operation machine-fragment
    "The Machine page's body for one window: the host now, its trends with spikes and the events
     beside them, the top consumers by owner, the rollups, the cost of each landed change, the
     idle-resident sessions and the gate, waste and saturation — each figure as the model gives
     it, a partial or unavailable one saying why."
    {:signature [:=> [:catn [:machine [:maybe MachineModel]] [:taken [:? [:maybe Taken]]]] :string]})
  (Operation machine-page
    "The machine on its own page: tabs for the window, kept in the URL, over the model's body."
    {:signature [:=> [:catn [:ctx :map] [:machine [:maybe MachineModel]] [:taken [:? [:maybe Taken]]]] :any]
     :delegates [shell machine-fragment]})
  (Operation queues-fragment
    "The Queues page's body: each resource of the catalogue a Job holds or waits on, those with
     waiters first, with its holders and its waiters in admission order; the machine's memory gate;
     and each JobType's queue time over the window — each as the queues read model gives it."
    {:signature [:=> [:catn [:model [:maybe :map]] [:ages [:? [:maybe :map]]]] :string]})
  (Operation queues-page
    "The queues on their own page, its body polled every five seconds."
    {:signature [:=> [:catn [:ctx :map] [:model [:maybe :map]] [:ages [:? [:maybe :map]]]] :any]
     :delegates [shell queues-fragment]})
  (Operation spend-fragment
    "The Spend page's body: the model's sections, each partial or unavailable figure saying why."
    {:signature [:=> [:catn [:spend [:maybe SpendModel]] [:taken [:? [:maybe Taken]]]] :string]})
  (Operation spend-page
    "Where tokens and wall clock went, on its own page under Operations: the window and subject
     kept in the URL, over the model's body."
    {:signature [:=> [:catn [:ctx :map] [:spend [:maybe SpendModel]] [:taken [:? [:maybe Taken]]]] :any]
     :delegates [shell spend-fragment]})
  (Operation recovery-page "Session recovery on its own page."
    {:signature [:=> [:catn [:ctx :map] [:recovery [:maybe :map]]] :any]
     :delegates [shell recovery-fragment]})
  (Operation slice-page "A slice nothing populates yet, pointing at the Legacy board."
    {:signature [:=> [:catn [:ctx :map] [:slice :keyword]] :any] :delegates [shell]})
  (Operation domain-page
    "The Domain slice: the focused project's vocabulary as fukan reads it from `main`, then fukan's
     explorer drawing it — or that fukan is still reading, with the page reloading until it is
     done, that there is no vocabulary or no `main`, or why fukan did not answer, with a way to
     ask again."
    {:signature [:=> [:catn [:ctx :map] [:answer :map] [:view :string]] :any]
     :delegates [shell readings person-key/guest-address]})
  (Operation structure-page
    "The Structure slice's Explore tab: fukan's explorer framed edge to edge, or why there is
     nothing to draw, beneath the slice's three tabs — Explore, Establish, Drain — and the start
     of an Explorer chat on the focused project."
    {:signature [:=> [:catn [:ctx :map] [:explorer :map] [:view :string]] :any] :delegates [shell person-key/guest-address]})
  (Operation establish-fragment
    "The Establish tab's list, patched by the poll: one row per Establish workstream of the
     focused project — its candidate pattern, its state as a chip, linking to its workstream — and,
     on a row whose proposal awaits the person, the proposal (the counterexample, or the pattern,
     edge cases, leveraged commits and counter) with Confirm and Reject with a reason; on an
     established row, the start of a drain from it. And what an act was refused for."
    {:signature [:=> [:catn [:establishes [:vector :map]] [:notice [:? [:maybe :string]]]
                 [:scope [:? [:maybe :string]]]] :string]})
  (Operation establish-page
    "The Structure slice's Establish tab: the Establish list, and the start of an Establish
     workstream on a candidate pattern."
    {:signature [:=> [:catn [:ctx :map] [:establishes [:vector :map]]] :any]
     :delegates [shell establish-fragment]})
  (Operation presentation-page
    "The Presentation slice: the focused project's catalog framed edge to edge through the
     dashboard's own forward, or a notice saying why there is nothing to frame."
    {:signature [:=> [:catn [:ctx :map] [:target :map]] :any] :delegates [shell person-key/guest-address]})
  (Operation development-page "Pages for working on the dashboard itself, one tile each."
    {:signature [:=> [:catn [:ctx :map]] :any] :delegates [shell]})
  (Operation not-found-page "The 404, in the chrome of a page that acts as `acting` says."
    {:signature [:=> [:catn [:acting [:maybe :map]]] :any] :delegates [shell]})
  (Operation drains-fragment
    "The drains index the poll patches, routed to the dashboard's drain routes."
    {:signature [:=> [:catn [:drains [:vector :map]] [:notice [:? [:maybe :string]]]
                 [:scope [:? [:maybe :string]]]] :string]
     :delegates [index]})
  (Operation drains-page
    "The Structure slice's Drain tab: the drains index, and below it, folded while any drain is
     open, the start of a drain, whose workstream source is a choice among the focused project's
     established Establish workstreams."
    {:signature [:=> [:catn [:ctx :map] [:drains [:vector :map]] [:established [:vector :map]]] :any]
     :delegates [shell drains-fragment start-form]})
  (Operation drain-fragment
    "One tab of one drain's page the poll patches, routed to the dashboard's drain routes. Every
     act it renders posts for this drain and tab, and is answered with this fragment."
    {:signature [:=> [:catn [:drain :map] [:tab :keyword] [:notice [:? [:maybe :string]]]] :string]
     :delegates [tab]})
  (Operation drain-page
    "One drain's page: its header — the exit criterion, what established it, when it was
     chartered, its recipe version, its phase steps and its next move — the tabs, and the tab the
     URL names, with the page signals its folds, filter and typed text are held in."
    {:signature [:=> [:catn [:ctx :map] [:drain [:maybe :map]] [:tab :keyword]] :any]
     :delegates [shell drain-fragment signals]}))

(Module ui-server
  "The dashboard's HTTP surface.

   HIDES which reads a request needs and in what scope it reads them, and how the gates and the
   side chats' unseen anchors are combined into the tally of what needs the person, by project
   and kind — counted once per request and handed to the page's chrome, which reads its counts,
   lists and drop-down marks from it — and which readings an Operations page shows are held
   between requests, how often each is renewed and how long that may take.

   `read-rail-daemon` is a named seam over the daemon reading so a test can stub it."
  (Claim a-page-runs-only-the-dashboards-scripts
    "No page of the dashboard, its catalog's included, loads a script from another origin, and each is answered with a policy that has a browser run no script but the dashboard's own files and the inline scripts its pages carry; every other answer of the dashboard's own runs nothing in a browser that opens it by itself."
    {:evidence "test" :reads [ui-server wrap-page-policy] :kind "guarantee" :source "judged"})
  (Operation wrap-page-policy
    "Wrap a handler so every page it answers carries the policy of what it may run, and any other
     answer one that lets it run nothing; an answer that carries a policy keeps its own."
    {:signature [:=> [:catn [:handler fn?]] fn?]})
  (Operation read-rail-daemon "The rail's daemon reading. A stubbing seam."
    {:signature [:=> [:catn] :map] :delegates [control/read-daemon-health]})
  (Operation derive-screen
    "Gather what the screen needs and derive it — the gate inbox's casualty card from the
     workstreams owed a revive, beside the gates and never among them. It refreshes no row and
     builds none: it draws the rows as held, and a project not held yet as loading. Without the
     board it reads only the gates read-gates answers: what Needs you and the rail badge render."
    {:signature [:=> [:catn [:view-state :any] [:opts [:? :map]]] Screen]
     :delegates [work/screen work/owed-revivals work/read-gates]})
  (Operation foreign-refusal
    "Why a request is not the dashboard's to answer, or nil: one under a name that is not its own,
     or one the browser says another origin's page sent. One under a guest's address is the guest's."
    {:signature [:=> [:catn [:req :map]] [:maybe :string]]
     :delegates [person-key/guest? preview/own-names preview/previewing? runtime/names]})
  (Operation wrap-own-pages
    "Wrap a handler so a request foreign-refusal names a reason for is refused with it before the
     handler sees it, and logged; one under a guest's address goes on as the guest's."
    {:signature [:=> [:catn [:handler :any]] :any]
     :delegates [foreign-refusal person-key/guest-asked]})
  (Operation wrap-slow-request-log
    "Wrap a handler so a request slower than the threshold leaves one line in the daemon log.
     The dashboard's own latency is otherwise unobservable after the fact."
    {:signature [:=> [:catn [:handler :any]] :any]})
  (Operation parse-findings-lines "A textarea of findings as items."
    {:signature [:=> [:catn [:s :string]] :any]})
  (Operation resolve-failure-msg "Why a gate action did not do what was asked."
    {:signature [:=> [:catn [:result :map]] :string]})
  (Operation page-routes
    "Every page handle-get renders to a browser — a parameterised one with how a concrete
     instance of it is found — and every route it answers that is not one, with why. Kept by
     hand beside handle-get; what a census measures."
    {:signature [:=> [:catn] :map] :delegates [work/newest-workstream]})
  (Operation handle-request
    "One request, routed: a guest's to its own app alone."
    {:signature [:=> [:catn [:req :map]] :map]
     :delegates [derive-screen parse-findings-lines resolve-failure-msg form posted
                 work/session-recovery
                 work/with-request-read
                 structure/ensure! structure/forward
                 domain/ensure! domain/forward
                 presentation/target presentation/forward
                 held/newest
                 control-release/standing control-release/standing-at control-release/update! control-release/last-update]})
  (Operation coalesce-polls
    "Wrap a handler so concurrent requests for the same polling fragment, reading the same parts
     of the request, share one computation of its response instead of each computing it."
    {:signature [:=> [:catn [:handler :any]] :any]})
  (Operation start!
    "Start the dashboard server. It calls handle-request, and the wrappers around it, through
     their vars on every request, so a definition evaluated at the REPL answers the next request."
    {:signature [:=> [:catn [:opts :map]] :any]
     :delegates [handle-request wrap-own-pages wrap-page-policy wrap-person-key wrap-slow-request-log coalesce-polls]})
  (Operation person-key-refusal
    "The refusal of a request that acts — anything but a read — without the clutch's dashboard key,
     as the header its own pages send, no cookie standing in for it, in nido's runtime, where a Job or a session reaches the dashboard's
     port; a key that cannot be read refuses every act; nil where it may go on. A read acts on nothing,
     though opening a chat's stream or an explorer can start its agent's container, held to
     its memory cap; no other read starts one. Pure."
    {:signature [:=> [:catn [:req :map] [:the-key [:maybe :string]]] [:maybe :map]]})
  (Operation wrap-person-key
    "Wrap a handler so a request that acts goes on only with the clutch's dashboard key, and
     /_enter with that key hands a browser the page that keeps it for the dashboard's origin."
    {:signature [:=> [:catn [:handler :any]] :any]
     :delegates [person-key-refusal runtime/ui-key]})
  (Operation stop! "Stop it."
    {:signature [:=> [:catn] :any]}))

(Module ui-tui
  "The terminal surface.

   One public entry, and everything else is private: the TUI is a rendering of the same screen
   the dashboard shows, so its internals are not a second model. The surface benchmark alone
   reaches two of those private renders through their vars, to time the TUI's board, detail and
   navigation, so they are its interface too."
  (Operation run-once "Run the TUI to completion."
    {:signature [:=> [:catn] :any]})
  (Operation board-rows "The spine board's rows, as foldable bands — what the benchmark times as
     the TUI's board."
    {:signature [:=> [:catn [:project :any] [:origin :any] [:collapsed [:? :any]] [:facet-filter [:? :any]]] :any]})
  (Operation environment-block "A workstream's environment panel body — what the benchmark times
     as the TUI's detail."
    {:signature [:=> [:catn [:project :any] [:ws-id :any]] :any]}))

(Module ui-dev
  "The development-environment lever: what a session's app is doing, and how to restart it.

   Separate from the work plane on purpose — restarting an app server is a fact about a machine,
   not a move on a workstream, and putting it in `work` would have made the work vocabulary
   answer questions about processes."
  (Operation set-app-state! "Record what a session's app is doing."
    {:signature [:=> [:catn [:instance-id :any] [:state :any] [:error-msg [:? :any]]] :any]})
  (Operation begin-act! "Mark an act on a workstream as running, unless one already is."
    {:signature [:=> [:catn [:k :any] [:state [:enum :resolving :resuming :stopping]]] :boolean]})
  (Operation clear-app-state! "Forget it."
    {:signature [:=> [:catn [:instance-id :any]] :any]})
  (Operation current-app-state "What a session's app was last reported doing."
    {:signature [:=> [:catn [:instance-id :any]] :any]})
  (Operation note-stopped! "Note that a stop of a session has just ended."
    {:signature [:=> [:catn [:project :project/id] [:session :any]] :any]})
  (Operation stopped-since? "Whether a stop of a session ended after a given moment."
    {:signature [:=> [:catn [:project :project/id] [:session :any] [:began :int]] :boolean]})
  (Operation pending-resolve-keys "The gate resolutions currently in flight."
    {:signature [:=> [:catn] :any]})
  (Operation pending-winddown-keys "The wind-downs currently in flight."
    {:signature [:=> [:catn] :any]})
  (Operation failed-ws-errors "The workstreams whose last action failed, and why."
    {:signature [:=> [:catn] :map]})
  (Operation dev-state-for "A session's dev-resource state. Pure derivation."
    {:signature [:=> [:catn [:wt-path :any] [:instance-id :any] [:registry :map] [:probe :any]
                            [:alive? :any] [:app-state-fn :any]] :map]})
  (Operation session-dev-state "The derived dev state for one session."
    {:signature [:=> [:catn [:project :project/id] [:ws-id [:maybe :string]] [:session :any]
                            [:registry [:? :map]]] :map]
     :delegates [dev-state-for]})
  (Operation ws-session-dev-states "Dev state for every session of a workstream."
    {:signature [:=> [:catn [:project :project/id] [:ws :map]] :map] :delegates [session-dev-state]})
  (Operation stop-session! "Bring one session down."
    {:signature [:=> [:catn [:project :project/id] [:session :any]] :any]})
  (Operation dev-action! "Run a dev-environment lever against a session."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:session :any]
                            [:action :keyword]] :any]
     :delegates [set-app-state!]}))

(Module ui-catalog
  "The component catalog: /_catalog, and the page that frames it beside the catalog chat.

   HIDES that nido's catalog is the library's catalog over nido's registry and stylesheet, and how
   it sits beside the catalog chat — the page around the frame, which owns the chat's open state,
   select mode and the marks on the scenes. The catalog's chrome, its selection and its picker are
   the library's; nothing here frames, labels or selects a scene."
  (Operation catalog-page
    "The catalog from its own query string: the library's catalog page over nido's registry, in
     the stylesheet every nido chrome emits."
    {:signature [:=> [:catn [:query-string [:maybe :string]]] :string]
     :delegates [lib/catalog-page registry assembled-stylesheet]})
  (Operation host-script "The script element of the page that frames the catalog."
    {:signature [:=> [:catn] :any]})
  (Operation chat-page
    "The catalog with its chat: the scene page in a frame beside the chat's side panel — closed,
     its toggle alone; open, the panel with Pick, which puts the frame into select mode, under the
     conversation's change bar, and the picks marked on the scenes. Reads nothing: the
     conversation, its change, where the frame points and whether it starts open are its caller's."
    {:signature [:=> [:catn [:transcript acp/Conversation] [:frame-src :string] [:view :map]
                            [:open? :boolean] [:change-bar :any]] :any]
     :delegates [lib/render lib/kit host-script]}))
