(ns canvas.claims.qa-walk-report
  "The claims the qa-walk-report design (workstream ws-20261127-130cb7, design at ledger entry 25)
   commits nido to: the QA report derived on read from the walks the QA reading names, the landing
   brief carrying it as text and as the Notion body /land sends, the QA screenshot root owned by
   the record layer, the dashboard drawing QA plans and walks and the Land row's QA line, and the
   docs and the test that hold the rendering. The report, the brief and its Notion layout now
   stand as canvas.claims.qa-walk-supersede restates them, a superseded walk shown. Each Claim's name is the claim's id, its docstring
   the statement, and its :reads the elements it is about."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.reading.standing :refer [qa*]]
            [canvas.coordinator.record.workstream :refer [record-workstream]]
            [canvas.coordinator.work :refer [coordinator-work]]
            [canvas.core.images :refer [core-images]]
            [canvas.tasks.nido-workstream :refer [nido-workstream show*]]
            [canvas.ui.surface :refer [ui-server ui-views]]))

(Claim reading-names-earlier
  "The QA reading also names, as :earlier, the seqs of its plan's walks recorded before the newest build; what such a walk found never enters its state, which is exactly as [newest-walk-decides] states it — a walk that cannot be read, before that build or after it, makes the reading :owed, since what it walked is not known."
  {:evidence "round" :owner qa* :reads [qa*] :kind "guarantee" :source "judged"})

(Claim one-report-two-forms
  "The brief's text that show* prints and the Notion callout body a nido-workstream verb prints for /land are both rendered in nido-workstream from the same brief and QA report, so the two say the same steps, outcomes, notes and caveats; /land sends the verb's body and composes no brief text of its own."
  {:evidence "round" :owner nido-workstream :reads [show* nido-workstream] :kind "guarantee" :source "judged"})

(Claim screenshots-owned-by-record
  "record-workstream alone names the QA screenshot root, and keeps and fetches screenshots through core-images; every keeping, pre-append digest check and fetch of a QA screenshot goes through keep-screenshot! and screenshot. The verbs that carry a clutch (tasks.nido-clutch) carry its image stores, qa/screenshots among them, by root instead: split through core-images, export and import as the files they are, unchanged."
  {:evidence "round" :owner record-workstream :reads [record-workstream canvas.coordinator.record.workstream/keep-screenshot! canvas.coordinator.record.workstream/screenshot] :kind "guarantee" :source "judged"})

(Claim dashboard-draws-walks
  "ui-views draws a :qa-plan entry as its sections and numbered steps and a :qa-walk entry as its caveats and one row per step — outcome mark, step number and action, note, and its screenshots as thumbnails each opening the full image. Both cards are report markup ui-views writes itself, as every record card is: they write no control element (button, input, textarea, select, meter) and no inline style, which nido.ui.controls-test holds to the house set."
  {:evidence "round" :owner ui-views :reads [ui-views canvas.ui.surface/workstream-pane] :kind "guarantee" :source "judged"})

(Claim dashboard-draws-walks-hydrated
  "The work plane hydrates an opened :qa-walk report with its cited plan's steps and whether the reading counts it, and fetches a screenshot by digest with its kept media type."
  {:evidence "round" :owner coordinator-work :reads [coordinator-work canvas.coordinator.work/latest-report canvas.coordinator.work/qa-screenshot] :kind "guarantee" :source "judged"})

(Claim dashboard-draws-walks-served
  "ui-server serves a screenshot by digest through the work plane, as the type its bytes' own signature names and never as the one kept beside them, which nothing holds to be true. It serves only the image types a chat takes; anything else kept there, an SVG or a page among it, is answered 404 as if nothing were kept, and a browser that opens an answer by itself runs nothing of it."
  {:evidence "round" :owner ui-server :reads [ui-server canvas.ui.surface/page-routes] :kind "guarantee" :source "judged"})

(Claim land-rung-shows-qa
  "The Land rung carries the QA reading's state and, when a QA report exists, the seqs of every walk the report is built from — its counted walks and its earlier walks that did not pass — with the report's tally."
  {:evidence "round" :owner coordinator-work :reads [coordinator-work canvas.coordinator.work/workstream-qa] :kind "guarantee" :source "judged"})

(Claim land-rung-shows-qa-drawn
  "The workstream pane draws the Land rung's QA as one line giving the report's tally, from which each walk it names opens as its entry, so the workstream page and the Needs you pane, which draw that pane, both show what the brief will report."
  {:evidence "round" :owner ui-views :reads [ui-views canvas.ui.surface/workstream-pane] :kind "guarantee" :source "judged"})

(Claim docs-match-report
  "docs/reference/qa-brief.md describes the report section, its Notion layout and how failed, blocked and earlier walks and several walks show, and replaces 'never claim something was tested' with: only a recorded walk says what was tested, and the report is rendered from it, never written; /land §6 sends the verb's body; /review-queue §3 judges a brief carrying a report by the same four tests, keeps its report whole when it keeps or corrects the brief, and writes or restyles a brief with no report, since it has no walk to render one from."
  {:evidence "round" :owner nido-workstream :reads [nido-workstream] :kind "guarantee" :source "judged"})

(Claim report-tested
  "A test run by `bb nido:test` renders the landing brief for a plan with two walks — one with a :fail result recorded before the newest build, one passing after it — and asserts the report shows them as docs/reference/qa-brief.md states; the change lands with `bb nido:test` passing, nido.ui.controls-test included."
  {:evidence "round" :owner nido-workstream :reads [nido-workstream] :kind "guarantee" :source "judged"})
