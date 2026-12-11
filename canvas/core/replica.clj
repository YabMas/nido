(ns canvas.core.replica
  "Self-spec: `nido.core.replica`, this process's copy of what the core holds."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]
            [canvas.core.api :as api]
            [canvas.core.client :as client]))

(Module core-replica
  "This process's one copy of the core's streams: each committed state beside its stamp, the
   position of the commit that last moved it, and the newest entry contents a reader asked for. Every
   reader in the process reads through it; nothing else keeps a copy of a stream.

   HIDES when the copy may answer without asking the core — by one rule, never by time: a state
   held at stamp s answers unless this process wrote that stream at a position above s, and the
   feed is followed and caught up, or the reader's view already asked the core for its stamp;
   otherwise the stamp is asked and the state read again only when it moved. A process reads its
   own writes because it wrote them; nothing is dropped by hand."
  (Operation state
    "One stream's committed state as the core holds it, or nil when it holds no such stream —
     from the copy by the rule, else asked; asked always when fresh is asked for."
    {:signature [:=> [:catn [:k :string] [:opts [:? :map]]] [:maybe :map]]
     :delegates [client/stamp client/state client/wrote client/core-identity client/value!]})
  (Operation project
    "Every stream of a project as the core holds it, with the newest entry of named kinds of each:
     from the copy by the rule, else brought to the core's stamps — one stamps request, then only
     what moved, one bulk read past a bound."
    {:signature [:=> [:catn [:project :any] [:newest-of [:sequential :keyword]]] :map]
     :delegates [state client/stamps client/state client/project-states client/entry-contents
                 client/writes client/core-identity client/value!]})
  (Operation within
    "Run a function inside a view: a stream or project whose stamp was asked in its extent answers
     from the copy for the rest of it, unless this process writes it meanwhile."
    {:signature [:=> [:catn [:f fn?]] :any]})
  (Operation derived
    "A value derived from every stream under a key prefix, held beside the newest stamp under it:
     answered held inside a view that asked that stamp, else derived again only when it moved."
    {:signature [:=> [:catn [:prefix :string] [:f fn?]] :any]
     :delegates [client/prefix-stamp client/writes client/core-identity]})
  (Operation traced
    "Call a function, answering what it answered with what it read: every stream at the stamp it
     read it at, every project or prefix read whole, and every outside input it observed."
    {:signature [:=> [:catn [:f fn?]] [:tuple :any :map]]})
  (Operation moved?
    "Whether anything a trace read has moved since: a stamp, or an outside input that reads
     otherwise now or cannot be read again here."
    {:signature [:=> [:catn [:reads :map]] :boolean]
     :delegates [client/stamp client/prefix-stamp client/core-identity client/value!]})
  (Operation outside!
    "Name the reader of a kind of outside input, so any process can read one again."
    {:signature [:=> [:catn [:kind :keyword] [:read fn?]] :keyword]})
  (Operation on-commit!
    "Call a listener with the stream key of every commit the feed delivers live, and with nil when a
     catch-up ends."
    {:signature [:=> [:catn [:id :any] [:f [:maybe ifn?]]] :any]})
  (Operation touches?
    "Whether a commit to any of some stream keys can have moved what a trace read."
    {:signature [:=> [:catn [:reads :map] [:ks [:set :any]]] :boolean]})
  (Operation outside-changed!
    "Tell the commit listeners that outside inputs of one kind may read otherwise now."
    {:signature [:=> [:catn [:kind :keyword]] :any]})
  (Operation saw!
    "Note in a trace an outside input a call was handed rather than read, so moved? reads it again."
    {:signature [:=> [:catn [:k [:vector :any]] [:v :any]] :any]})
  (Operation once
    "Read a value once per view, untraced: an outside input many readers share."
    {:signature [:=> [:catn [:k :any] [:f fn?]] :any]})
  (Operation observed
    "Read an outside input by its named reader, for a trace: once per view."
    {:signature [:=> [:catn [:k [:vector :any]]] :any]})
  (Operation follow!
    "Follow the core's feed into the copy on a background thread, from the last position held,
     reconnecting whenever the connection ends; nothing for an in-process core."
    {:signature [:=> [:catn [:opts [:? :map]]] :nil]
     :delegates [receive! api/connect api/subscribe api/next-message api/disconnect
                 client/local? client/read-socket client/core-identity]})
  (Operation receive!
    "Apply one feed message to the copy, and call what a live message or the end of a catch-up
     owes; answers whether the connection is caught up after it."
    {:signature [:=> [:catn [:m :map] [:opts :map] [:caught-up? :boolean]] :boolean]}))
