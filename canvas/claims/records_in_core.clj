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
  "A workstream has one store, the core's: its identity, every work-record entry on its ledger and its coordination state are committed by core-writer from keyed commands core-domain decides, and read back from core-store; apart from the schema migrations core-store runs each time it is opened, the AccountingRows a writable open flushes from what a stop left pending, and core-store's move-workstreams!, which nido:clutch:split runs while neither clutch's core runs, nothing writes a row of the core database but core-writer."
  {:evidence "round" :owner core-writer :reads [core-writer canvas.core.writer/submit!] :kind "guarantee" :source "judged"})

(Claim one-store-per-workstream-no-other
  "record-workstream reads and writes a workstream's record only in the core, and nothing in src reads or writes it anywhere else."
  {:evidence "round" :owner record-workstream :reads [record-workstream canvas.coordinator.record.workstream/read-ws] :kind "guarantee" :source "judged"})

(Claim append-after-what-was-read
  "An entry is appended by an :append-entry command naming the newest seq its author read. core-domain numbers the entry one past that seq and refuses the command, changing nothing, when the workstream's ledger has moved since or the workstream has no identity; so no two entries of a ledger share a seq, and an entry is never numbered against a ledger its author did not read. A send-back (:send-back) and a generation's opening (:open-generation) are held to the same seq, by their own commands. The exception is the core's own records of what it did to a unit's working copy (:record-rebase and :record-rebase-failed): they name no seq read, and core-domain numbers each one past the ledger's newest seq in the step that decides it, so they too share no seq."
  {:evidence "round" :owner core-domain :reads [core-domain canvas.core.domain/decide] :kind "guarantee" :source "judged"})

(Claim checks-before-the-command
  "The cross-record checks an append must pass are made by record-workstream, holding the workstream's lock, against the ledger read from the core, before the :append-entry command is sent, and the seq the command names is that read's; the lock serialises nido's own multi-step writers, and whatever holds it, the core's refusal of a moved ledger is what keeps a check made against one ledger from being committed onto another."
  {:evidence "round" :owner record-workstream :reads [record-workstream canvas.coordinator.record.workstream/append-entry! canvas.coordinator.record.workstream/check-entry] :kind "guarantee" :source "judged"})

(Claim checks-before-the-command-core
  "core-domain checks of an :append-entry only what it can see in the one workstream: an identity, the shape of the entry and of the recipe binding it carries, its seq, that an append made under a review claim is made by the claim's holder, and that it is not a :generation, which only its own command opens."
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
  "Which core answers is decided in core-client alone: the Record band and the work plane's core client reach the core only through it, over the daemon's socket. A process whose daemon does not answer is told so by an error naming it, never served from files or from a second store; the processes core-client answers from an in-process core, over the same core-domain, are the bb test suite and the surface bench's measuring child, each over a nido home of its own that no person's process serves. The in-process core opens no database, so core-client and the Record band load under bb; the measuring child's core holds, in its own memory, the project's workstreams its parent read from the live core through core-client, planted as committed, and the bench's synthetic workstreams, planted as commands. In a process whose core-client answers in-process, the work plane reads what it holds from core-client rather than from a feed."
  {:evidence "round" :owner core-client :reads [core-client canvas.core.client/request! canvas.core.client/use-local! canvas.core.client/local?] :kind "guarantee" :source "judged"})

(Claim records-read-from-core
  "An entry's content is asked of the core once per ledger by the process that first reads it and kept for as long as it runs, so only a process's first reading of a ledger, or a ledger that moved since, costs a content request; the dashboard, the TUI and nido:workstream:show take an entry's content through it and a workstream's record from read-ws."
  {:evidence "round" :owner record-entry :reads [record-entry canvas.coordinator.record.entry/text canvas.coordinator.record.entry/prime!] :kind "guarantee" :source "judged"})

(Claim records-read-from-core-sweep
  "A project's sweep reads no state of the core while its feed-backed view is current [refresh-paths], only the entry contents its readers ask for that it does not hold — one request each, or one bulk read of the project when more than a hundred are missing; otherwise it reads the core's stamps of every workstream of the project in one request, then only the workstreams whose stamp moved since its copy — one request each, or, when more than a hundred moved, one bulk read of the whole project's states — and the newest entry contents its readers ask for; the board's held rows are keyed on the ledger's stamp as the core holds it [row-follows-own-stamp], and which workstreams it holds rows for on the project's one read of the core, project-records [refresh-paths]."
  {:evidence "round" :owner coordinator-work :reads [coordinator-work canvas.coordinator.work/sweep! canvas.coordinator.work/refresh-list!] :kind "guarantee" :source "judged"})
