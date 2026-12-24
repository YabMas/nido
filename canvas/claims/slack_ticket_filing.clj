(ns canvas.claims.slack-ticket-filing
  "The claims the Slack ticket-filing design commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.report :refer [coordinator-report]]
            [canvas.coordinator.work :refer [coordinator-work apply! conclude!]]
            [canvas.integration.notion :refer [notion-client]]))

(Claim product-page-has-no-analysis
  "The body filing writes for a proposal carrying :product, from conclude! or apply!, is one callout block holding the :product sections and the Slack source link. It contains no technical field's text (:problem, :root-cause, :fix, :request, :proposed-change, :rationale, :watch-out) and no value it also wrote as a property (title, type, priority, status, lifecycle, app domain); what a :product section may hold is bounded by one-text-per-reader. Accepting the proposal leaves that callout as filed and adds the technical text to the same page beside it, inside its Engineering notes & history toggle."
  {:evidence "round" :owner coordinator-work :reads [conclude! apply!] :kind "guarantee" :source "judged"})

(Claim filed-for-verification
  "Filing a proposal carrying :product creates one page at Status \"Needs verification\", Lifecycle \"Development\", App Domain set to the proposal's :app-domain and Ball Holder set to report/owner->user-id :jaap, add-ref!s its BR to the workstream as :notion, and posts the page URL as a reply in the reported message's thread, recording on the slack-keyed ticket record that the link is posted once Slack answers {:ok true}. On a filed workstream with no link recorded, conclude! posts it then, before and after the proposal is accepted, and so does apply! as it accepts, so a failed link-back is retried by the next call."
  {:evidence "round" :owner coordinator-work :reads [conclude! apply!] :kind "guarantee" :source "judged"})

(Claim filed-at-most-once
  "No slack-keyed workstream gets a second Notion page, whichever era its proposal is from. Every Slack filing — conclude!'s, apply!'s, and apply!'s for a pre-change proposal — creates only when the workstream has no :notion ref, records a filing-started mark on the slack-keyed ticket record before it calls create, and clears it only when Notion answers with a definite error; a mark with no ref makes every filing refuse with an error naming the interrupted filing, leaving the gate parked for a person to check Notion."
  {:evidence "round" :owner coordinator-work :reads [conclude! apply!] :kind "guarantee" :source "judged"})

(Claim doubt-replies-and-files-nothing
  "conclude! on a :doubt proposal posts one threaded reply that opens with the Slack mention of report/owner->slack-id :jaap followed by the doubt, and creates no page; apply! refuses a :doubt proposal, so a doubt is overridden only by a reply that yields a product proposal. Jaap's words, given as the gate's Reply, reach the workstream through the core: they answer the question it holds open, or are posted to the workstream's conductor when it holds none."
  {:evidence "round" :owner coordinator-work :reads [conclude! apply!] :kind "guarantee" :source "judged"})

(Claim one-text-per-reader
  "A ProposedTicket written from now on holds exactly one of :product and :doubt, a :product proposal also holds an :app-domain from report/AppDomain, and report refuses to accept a :product section containing a backtick, a path with a source-file extension that report lists or a name:number coordinate; report renders the product text and the technical text separately; the gate card shows both, the page filed for a :product proposal shows the product text in its body and the technical text only inside its engineering-notes toggle, which filing appends to. A proposal written before this change carries neither, still reads, and is filed as pre-change-proposal-filed-as-written says."
  {:evidence "round" :owner coordinator-report :reads [coordinator-report] :kind "guarantee" :source "judged"})

(Claim notion-triage-stands-down
  "Once filing has recorded its page as a :notion ref of the workstream holding the unaccepted proposal — written before conclude! or apply! returns — tickets/gate-decision answers :skip-active for that BR, so :triage-new spawns no /triage-bug for it: status-of, which reads that workstream's ledger and the core's units and stores nothing, answers :awaiting-input from the unaccepted verdict, and :investigating while a unit a fire of an investigating skill opened on that workstream itself is still open — both of which the gate skips as owned. A ticket split off a thread has a workstream of its own, on which its triage opened no unit, so it is :awaiting-input from its filing on, whether or not the thread's triage unit is still open: its analysis waits for a person already. Accepting makes it :triaged, or :planning once it is put in progress, which the gate skips too. The one gap is the window between Notion creating the page and that ref being written, which Jaap accepted at entry 55."
  {:evidence "round" :owner coordinator-work :reads [conclude! coordinator-work] :kind "guarantee" :source "judged"})

(Claim pre-change-proposal-filed-as-written
  "apply! accepts a proposal holding neither :product nor :doubt, the shape the read schema admits from before this change, as it was accepted when written: it files one page at Status \"Not started\" whose body is report->markdown of the proposal, add-ref!s its BR to the workstream as :notion, posts the page URL in the thread best-effort and completes the slack-keyed ticket record, its create guarded as filed-at-most-once says."
  {:evidence "round" :owner apply! :reads [apply!] :kind "guarantee" :source "judged"})

(Claim adapter-knows-no-proposal
  "The Notion adapter builds blocks from titled sections (a heading and paragraphs or list items) and knows nothing of ProposedTicket; which sections a proposal yields is decided in report."
  {:evidence "round" :owner notion-client :reads [notion-client] :kind "guarantee" :source "judged"})

(Claim slack-ids-one-source
  "Slack member ids for owners are defined once, in report's owner->slack-id beside owner->user-id, and every mention nido posts resolves through it."
  {:evidence "round" :owner coordinator-report :reads [coordinator-report] :kind "guarantee" :source "judged"})
