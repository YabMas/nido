(ns canvas.platform.clutch
  "Self-spec: `nido.platform.clutch` — which clutches exist on this machine, and which one a
   process acts for.

   A clutch is one nido instance running a group of related projects, with a home of its own,
   derived from its name: <machine directory>/homes/<name>, inside the machine directory so it
   shares its filesystem — where ~/.nido is a volume of its own, adopt and split move a home's
   files by renaming them. The machine directory is ~/.nido unless NIDO_MACHINE names another, as a
   test run's does; it lists the machine's clutches in clutches.edn and holds their homes under
   homes/, beside what is the host's rather than any one clutch's. Everything that names an instance
   to the machine — its home, its port band, its credential names, the Slack sources it owns — is
   derived here from the clutch, so no other module knows there is more than one. This module is the
   only reader of NIDO_HOME and NIDO_MACHINE.

   On the floor, and plain Clojure, because the core's JVM reads its home through it as well as
   bb does."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.vocab.code.module :refer [Module]]))

(Kind Band
  "A clutch's port band, the one way a band is written: [lo hi], both ends in it. clutches.edn,
   clutches, register!, check-registration! and platform-process's reserve-band! all take or
   answer a Band, so the band a child is registered with is exactly the ports its parent's ledger
   holds for it. Its first port, lo, is the clutch's dashboard's."
  [:tuple :int :int])

(Module platform-clutch
  "The machine's clutches, and the one this process acts for."
  {:child [Band]}
  (Operation machine-dir
    "The current machine directory, which every clutch on the host shares: NIDO_MACHINE, else
     ~/.nido."
    {:signature [:=> [:catn] :string]})
  (Operation clutches-file
    "A machine directory's clutches.edn, its list of clutches — {:mothership <name>
     :clutches [{:name :band}] :sources {<source> <clutch name>}}, the mothership named once
     rather than marked on each clutch, each source keyed once so it cannot have two owners, and
     no home stored: each is derived from the name. The current machine directory's
     unless given another."
    {:signature [:function
                 [:=> [:catn] :string]
                 [:=> [:catn [:machine :string]] :string]]})
  (Operation clutches
    "Every registered clutch: {:name :home :band <Band> :mothership? bool}, its
     :home derived by home-of and its :mothership? whether clutches.edn names it the mothership."
    {:signature [:=> [:catn] [:sequential :map]]
     :delegates [clutches-file home-of]})
  (Operation home-of
    "The home of a named clutch in a machine directory: <machine directory>/homes/<name>, the one
     way a home is derived — by clutches, and by adopt, split and every verb that makes a machine
     directory of its own for a child."
    {:signature [:=> [:catn [:machine :string] [:name :string]] :string]})
  (Operation current
    "The clutch this process acts for: the registered one whose home NIDO_HOME names, else the
     one whose home holds the working directory, as [:clutch <clutch>]. When none resolves it
     answers, as data, [:refused {:why :clutches}], naming why and listing the clutches. On a
     machine not yet adopted (no clutches.edn) it answers [:legacy <home>], the home today's
     resolution gives."
    {:signature [:=> [:catn] [:or [:tuple [:enum :clutch] [:map [:name :string] [:home :string]
                                                            [:band Band] [:mothership? :boolean]]]
                                  [:tuple [:enum :legacy] :string]
                                  [:tuple [:enum :refused] [:map [:why :string]
                                                                 [:clutches [:sequential :map]]]]]]
     :delegates [clutches]})
  (Operation remove-machine!
    "Remove a machine directory and what the list's writers keep beside it — a temp file a write cut
     short left, and last the lock file — holding the list's lock, for a verb removing the machine
     directory it made for a child."
    {:signature [:=> [:catn [:machine :string]] :any]})
  (Operation name-refusal
    "Why no clutch of a name stands beside those of the names given: one's name is the other's followed
     by -…, so what the runtime holds under the longer one's is the shorter one's by its name too. Pure."
    {:signature [:=> [:catn [:name :string] [:others [:sequential :string]]] [:maybe :string]]})
  (Operation check-registration!
    "Refuse a clutch request as register! would, against a machine directory's list as it stands,
     changing nothing — for a verb that must know its clutch will be taken before it does anything
     it cannot undo."
    {:signature [:function
                 [:=> [:catn [:clutch :map]] :any]
                 [:=> [:catn [:clutch :map] [:machine :string]] :any]]})
  (Operation ensure-registered!
    "The clutch registered under a name in a machine directory's list, whatever band it was
     registered with, else the one register! registers now — what bringing a clutch up in nido's
     runtime makes sure of before any of its containers resolves its home."
    {:signature [:=> [:catn [:clutch :map] [:machine :string]] :map]
     :delegates [register!]})
  (Operation register!
    "Add a clutch to a machine directory's clutches.edn — the current one unless given another,
     as a verb gives the machine directory it made for its child, with a band reserve-band!
     answered — refusing a name already listed
     there or one name-refusal refuses beside a listed one, a band sharing a port with another clutch's there, or a Slack source owned there by a
     clutch other than the current one; every other source it is given — one no clutch owns there,
     or one the current clutch owns — becomes the registered clutch's in the same write, as its one
     owner. The first clutch a machine directory registers is named its
     mothership; a later one never is."
    {:signature [:function
                 [:=> [:catn [:clutch :map]] :map]
                 [:=> [:catn [:clutch :map] [:machine :string]] :map]]
     :delegates [clutches clutches-file]})
  (Operation child-env
    "The environment that makes a child act for a clutch — the current one unless given one, or
     the legacy home's path: its home as NIDO_HOME and, for a registered clutch, the machine
     directory registering it as NIDO_MACHINE. The one place a home is handed on."
    {:signature [:function [:=> [:catn] [:map-of :string :string]]
                           [:=> [:catn [:c [:or :map :string]]] [:map-of :string :string]]]
     :delegates [current]})
  (Operation shell-env
    "An environment child-env answers, as a shell prefix of single-quoted assignments."
    {:signature [:=> [:catn [:env [:map-of :string :string]]] :string]})
  (Operation rehoming
    "How a value written under another home is read under the current clutch's, and the homes it is
     rebased from, both of one reading of the machine's list. A function rebasing a value written before records named their home's files home-relatively — a
     string that is wholly a path under a home the
     current clutch's records can have been carried from: the machine directory, the legacy home
     adopt moved, or a clutch registered before the current one, which split may have moved them
     out of — onto the current clutch's home. Only a whole value is rebased: a path inside a longer
     text, a diagnosis or a prompt, is kept as written, and a path under any other home, another
     clutch's evidence, is answered as it is. It rebases nothing before adoption or for a process
     acting for no clutch."
    {:signature [:=> [:catn] [:map [:rehome fn?] [:origins [:vector :string]]]]
     :delegates [current]})
  (Operation rehomer
    "The rebasing function alone."
    {:signature [:=> [:catn] fn?]
     :delegates [rehoming]})
  (Operation rehome
    "A value as rehomer answers it."
    {:signature [:=> [:catn [:text [:maybe :string]]] [:maybe :string]]
     :delegates [rehomer]})
  (Operation home-refs
    "A value with every string in it that is wholly a path under `home` replaced by
     {:home-relative <path under home>} — how a record a clutch keeps names its own home's files,
     so adopt or split can carry it whole into another home and it names them there. A string that is
     wholly EDN data exactly as nido writes
     data as text (pr-str or pprint) — a typed ledger entry's body — is a value too: encoded within
     and written again in the same form only where something in it changed, so resolving it gives
     back the text that was written. A string inside prose is kept as written."
    {:signature [:=> [:catn [:home :string] [:x :any]] :any]})
  (Operation resolve-home-refs
    "The inverse of home-refs under the home that reads the value: each {:home-relative …} becomes
     the path under `home`, and a string written before the encoding that is wholly a path under a
     home this clutch's records can have been carried from is rebased by rehomer — within a string
     that is wholly serialized EDN data as well; a reader resolving many values passes the
     rehomer it made once."
    {:signature [:function [:=> [:catn [:home :string] [:x :any]] :any]
                 [:=> [:catn [:home :string] [:x :any] [:rehome fn?]] :any]]
     :delegates [rehomer]})
  (Operation mothership
    "Where the current machine's mothership lives: [:here <clutch>] when this machine registers
     it, [:remote {:host :home}] when clutches.edn records it on another machine — reached by
     :host over ssh, its home :home there, and then no clutch listed here is the mothership — and
     nil on a machine not yet adopted."
    {:signature [:=> [:catn] [:maybe [:or [:tuple [:enum :here] :map]
                                          [:tuple [:enum :remote] [:map [:host :string] [:home :string]]]]]]
     :delegates [clutches-file home-of]})
  (Operation remotes
    "The machines whose clutches phone the mothership this machine registers, each {:host <ssh
     host> :machine <its machine directory there>}, as clutches.edn lists them."
    {:signature [:=> [:catn] [:sequential [:map [:host :string] [:machine :string]]]]
     :delegates [clutches-file]})
  (Operation add-remote!
    "Record in a machine directory's clutches.edn — the current one unless given another — a
     machine whose clutches phone this machine's mothership; refused where it registers no
     mothership. Adding one already listed changes nothing."
    {:signature [:function
                 [:=> [:catn [:remote :map]] [:sequential :map]]
                 [:=> [:catn [:remote :map] [:machine :string]] [:sequential :map]]]
     :delegates [clutches-file]})
  (Operation move-away!
    "Record in a machine directory's clutches.edn that a clutch no longer lives on this machine:
     it leaves the list with the Slack sources it owned, and its name is kept as departed — never
     registered again, its home still one rehomer rebases from. Moving the mothership names where
     it lives now. Its home is left on disk."
    {:signature [:function
                 [:=> [:catn [:name :string] [:to [:maybe :map]]] :map]
                 [:=> [:catn [:name :string] [:to [:maybe :map]] [:machine :string]] :map]]
     :delegates [clutches-file]})
  (Operation relocator
    "A function answering a string with every path under a key of a relocation ({old directory →
     new directory}) named under that key's directory instead, wherever in the string it is
     written — how a clutch carried to another machine comes to name that machine's checkouts and
     home. A key matches only as whole path components, the longest first: a name goes on through
     every character a file name written as a path may hold, and ends at prose punctuation. A file URL's path is one, and there alone a key is matched as a URL writes it; never one of a URL that names a host."
    {:signature [:=> [:catn [:moves [:map-of :string :string]]] fn?]})
  (Operation written-forms
    "Every way relocator finds the directories of a relocation written, a URL's among them: what a
     search of a store looks for to find all it would change. Pure."
    {:signature [:=> [:catn [:moves [:map-of :string :string]]] [:vector :string]]})
  (Operation claim-source!
    "Make a Slack source — a channel, or a Slack app's Socket Mode intake — the current clutch's
     in clutches.edn, refusing one another clutch owns. An intake host claims an enabled trigger's
     Slack source through it before starting the source."
    {:signature [:=> [:catn [:source :map]] :map]
     :delegates [current clutches clutches-file]}))
