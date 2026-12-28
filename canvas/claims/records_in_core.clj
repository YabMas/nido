(ns canvas.claims.records-in-core
  "The claims the records-into-core design (workstream ws-20261123-0ee6ff) commits nido to: one
   store per workstream, the core's. Each Claim's name is the claim's id, its docstring the
   statement, and its :reads the elements it is about."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.record.entry :refer [record-entry]]
            [canvas.coordinator.record.workstream :refer [record-workstream]]
            [canvas.coordinator.work :refer [coordinator-work]]
            [canvas.core.client :refer [core-client]]
            [canvas.core.domain :refer [core-domain]]
            [canvas.core.feed :refer [core-feed]]
            [canvas.core.local :refer [core-local]]
            [canvas.core.store :refer [core-store]]
            [canvas.core.writer :refer [core-writer]]
            [canvas.ui.surface :refer [ui-server ui-tui]]))

(Claim one-store-per-workstream
  "A workstream has one store, the core's: its identity, every work-record entry on its ledger and its coordination state are committed by core-writer from keyed commands core-domain decides, and read back from core-store; apart from the schema migrations core-store runs each time it is opened, the AccountingRows a writable open flushes from what a stop left pending, and an import's rewriting, in the store of a clutch carried from another machine, of the paths that move changed, made while it holds the store's lock and so while no core has it open [one-process-writes-the-store], nothing writes a row of the core database but core-writer."
  {:evidence "round" :owner core-writer :reads [core-writer canvas.core.writer/submit!] :kind "guarantee" :source "judged"})

(Claim one-store-per-workstream-no-other
  "record-workstream reads and writes a workstream's record only in the core, and nothing in src reads or writes it anywhere else but two benches, neither of which writes to the live core: the surface bench, whose measuring child is handed a snapshot of the records its parent read from it, in a home of its own that no person's process serves [record-reaches-core-through-client]; and the readings bench, which copies a clutch's whole store into a home of its own and measures on the copy."
  {:evidence "round" :owner record-workstream :reads [record-workstream canvas.coordinator.record.workstream/read-ws] :kind "guarantee" :source "judged"})

(Claim append-after-what-was-read
  "An entry is appended by an :append-entry command naming the newest seq its author read. core-domain numbers the entry one past that seq and refuses the command, changing nothing, when the workstream's ledger has moved since or the workstream has no identity; so no two entries of a ledger share a seq, and an entry is never numbered against a ledger its author did not read. A send-back (:send-back) is held to the same seq, by its own command. The exceptions are the core's own records of what was done to a unit's working copy (:record-rebase, :record-rebase-failed, and the :record-outcome that ends the core's own rebase Job) and of how a landing went (:end-landing, which adds the work record's close where it closes the workstream, :prepare-landing-again, :record-hand-landing, and the interruption entry core-domain adds to whichever command's commit ends or cuts short a landing attempt whose process reported no ending): they name no seq read, and core-domain numbers each one past the ledger's newest seq, the command's own entry included, in the step that decides it, so they too share no seq."
  {:evidence "round" :owner core-domain :reads [core-domain canvas.core.domain/decide] :kind "guarantee" :source "judged"})

(Claim checks-before-the-command
  "The cross-record checks an append must pass are made by record-workstream, holding the workstream's lock, against the ledger read from the core, before the :append-entry command is sent, and the seq the command names is that read's; the lock serialises nido's own multi-step writers, and whatever holds it, the core's refusal of a moved ledger is what keeps a check made against one ledger from being committed onto another."
  {:evidence "round" :owner record-workstream :reads [record-workstream canvas.coordinator.record.workstream/append-entry! canvas.coordinator.record.workstream/check-entry] :kind "guarantee" :source "judged"})

(Claim checks-before-the-command-core
  "core-domain checks of an :append-entry only what it can see in the one workstream: an identity, the shape of the entry and of the recipe binding it carries, its seq, that an append made under a review claim is made by the claim's holder, and that it is not an entry only its own command appends, as [rebase-entry-only-by-its-command] says of one such."
  {:evidence "round" :owner core-domain :reads [core-domain canvas.core.domain/decide] :kind "guarantee" :source "judged"})

(Claim entries-immutable-by-seq
  "An entry's content is carried by the :entry-appended event that appends it, and no command rewrites or removes an entry; a workstream's state holds only its ledger's index rows, so the feed carries no entry content."
  {:evidence "round" :owner core-domain :reads [core-domain canvas.core.domain/decide canvas.core.domain/evolve] :kind "guarantee" :source "judged"})

(Claim entries-immutable-by-seq-stored
  "core-store keeps an entry's content content-addressed in its blob store, put before the transaction that appends the entry, and the transaction records the content's digest under its workstream and seq, so the entry it answers by seq is the content that digest names and never changes."
  {:evidence "round" :owner core-store :reads [core-store canvas.core.store/commit! canvas.core.store/entry-contents] :kind "guarantee" :source "judged"})

(Claim entries-immutable-by-seq-read
  "A reader asks the core for an entry's content by seq, and, an entry never changing, may keep it for as long as it runs."
  {:evidence "round" :owner record-entry :reads [record-entry canvas.coordinator.record.entry/text canvas.coordinator.record.entry/prime!] :kind "guarantee" :source "judged"})

(Claim identity-in-the-core
  "A workstream's identity — project, creation time, external refs, intake payload, facets and generated title — is created by a :create-workstream command, refused when the core already holds the workstream; changed only by :revise-identity, and then only in its refs, intake, facets and title; and ended by :discard-workstream, refused while it has an open unit or an active turn — a merged or retracted unit and an ended turn do not hold it."
  {:evidence "round" :owner core-domain :reads [core-domain canvas.core.domain/decide] :kind "guarantee" :source "judged"})

(Claim identity-in-the-core-read
  "read-ws answers the identity and index the core holds, and nil for a workstream it holds none for or has discarded."
  {:evidence "round" :owner record-workstream :reads [record-workstream canvas.coordinator.record.workstream/read-ws] :kind "guarantee" :source "judged"})

(Claim record-reaches-core-through-client
  "Which core answers is decided in core-client alone: the Record band and the work plane's core client reach the core only through it, over the daemon's socket. A process whose daemon does not answer is told so by an error naming it, never served from files or from a second store; the processes core-client answers from an in-process core, over the same core-domain, are the bb test suite and the surface bench's measuring child, each over a nido home of its own that no person's process serves. The in-process core opens no database, so core-client and the Record band load under bb; the measuring child's core holds, in its own memory, states planted as committed: the project's workstreams its parent read from the live core through core-client, and the bench's synthetic ones. In a process whose core-client answers in-process, the work plane reads what it holds from core-client rather than from a feed."
  {:evidence "round" :owner core-client :reads [core-client canvas.core.client/request! canvas.core.client/use-local! canvas.core.client/local?] :kind "guarantee" :source "judged"})

(Claim records-read-from-core
  "An entry is never rewritten, so its content, once a process has read it, answers that process's later reads from memory while its bounded cache holds it: reading one costs at most one content request, which brings every entry of that ledger of the same kind not yet held, and a content held is never asked for again; the dashboard, the TUI and nido:workstream:show take an entry's content through it and a workstream's record from read-ws."
  {:evidence "round" :owner record-entry :reads [record-entry canvas.coordinator.record.entry/text canvas.coordinator.record.entry/prime!] :kind "guarantee" :source "judged"})

(Claim records-read-from-core-sweep
  "A project's sweep reads the project through the replica once, every row of it folded from that one reading: it asks the core for the project's stamps, unless the feed this process follows is caught up, then for the states of the workstreams whose stamp moved — each on its own when they are few, all in one bulk request when they are many — so the requests it makes for states are bounded whatever the project's size, and one that finds nothing moved asks for none, save for the newest closures whose words this process has not read yet: those it asks for one by one when they are few, and in one bulk request, which carries the states with them, when they are many, and holds from then on, and save, where it asks for no stamps, for the workstreams this process wrote itself and the feed has not yet delivered, each asked for on its own, however many this process wrote; the board's held rows are keyed on the ledger's stamp as the core holds it [row-follows-own-stamp], and which workstreams it holds rows for on that same reading, project-records [refresh-paths]."
  {:evidence "round" :owner coordinator-work :reads [coordinator-work canvas.coordinator.work/sweep! canvas.coordinator.work/refresh-list!] :kind "guarantee" :source "judged"})
