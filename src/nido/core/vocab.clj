(ns nido.core.vocab
  "nido's vocabulary on Murmur: the base relations the core's log holds, and how a path in them is
   read. HIDES how one fact is laid out as a row.

   Every base relation is a family of facts about one stream, keyed [ws tx i]: the stream, the
   log position of the transaction that recorded it — one command — and its place in that
   transaction. One key for every family is what lets the stream's facts be read back as one
   ordered history (a union of the families, folded in [tx i] order), which every reading of a
   stream's state is; what is unique within a family — a ledger entry's seq, a job's id — stays
   `decide`'s to refuse twice, as it is today. All are append-only: a fact is never retracted.

   Every row also names its family (:f), and `:fact` is their union: what the stream fold
   `:ws-state` reads, in [tx i] order, to hold each stream's state (`nido.core.fold`).

   `:tx-meta` is the exception, keyed by the command's key: one row per transaction naming the
   command it committed, its stream, when it committed, and, for a transaction the migration
   wrote, the last position in `core.db` it was translated from.

   An engine over the log derives the streams the readings read and lets one leave memory once it
   ended or was idle for a week (`nido.core.streams`), so a whole read of `:ws-state` answers those
   streams only. Every relation made from it, or from an entry or a record, holds each path as it is
   under the clutch's home: it is resolved where the row is made, by what the engine's host binds.

   A value too large to hold in a row — an entry's content, a record's body, a job's spec — is a
   :blob, kept as the EDN its value prints as (`blob-bytes`). A path the core reads is a :path,
   kept as written: relative to the clutch's home when under it, absolute otherwise;
   `nido.core.path/path-under` resolves one for a reader. A path inside a map or a blob keeps the
   {:home-relative …} form the old store wrote (`nido.platform.clutch/home-refs`)."
  (:require [clojure.edn :as edn]
            [nido.core.aspects :as aspects]
            [nido.core.derived :as derived]
            [nido.core.fold :as fold]
            [nido.core.path :as path]
            [nido.core.streams :as streams]))

(def ^:private stream-key
  ;; :f names the row's family, so the union of the families says what each row is
  {:ws :string :tx :int :i :int :f :keyword})

(def families
  "Each base relation's own attributes, beside its key [ws tx i]."
  {;; a stream opened: a workstream created, a UnitOfWork started, a journal, loop, Session or
   ;; operator stream opened. :opening is the opening's own map (a UnitOfWork's without its
   ;; payload, which is :payload).
   :stream-opened   {:kind :keyword :identity [:maybe :map] :imported [:maybe :boolean]
                     :opening [:maybe :map] :payload [:maybe :blob] :spec [:maybe :blob]}
   ;; one identity attribute set; a nil value unsets it
   :ws-identity     {:attr :keyword :value :any}
   :ws-lifecycle    {:how :keyword :outcome [:maybe :keyword]}
   :conductor-input {:how :keyword :summary [:maybe :string] :arrival :any :by :any :seq [:maybe :int]}
   :ledger-entry    {:seq :int :kind :keyword :at :any :ext [:maybe :string] :row :map
                     :content :blob :step [:maybe :keyword] :unit [:maybe :string]
                     :onto [:maybe :string]}
   :record          {:seq :int :kind :any :body :blob}
   :loop-ended      {:status :keyword :at :any :rounds [:maybe :int]}
   :unit            {:unit :string :project :any :goal :any :trigger :any
                     :first-job [:maybe :blob] :limits [:maybe :map] :background [:maybe :boolean]
                     :adopted-cwd [:maybe :path]}
   :unit-end        {:unit :string :how :keyword}
   :unit-hold       {:unit :string :op :keyword :at :any}
   :unknown         {:unit :string :key :any :op :keyword :how :any}
   :landing         {:op :keyword :unit [:maybe :string] :pairs :any}
   :session-outcome {:unit :string :want :keyword :outcome :keyword :cwd [:maybe :path]
                     :writable [:vector :path] :session [:maybe :string] :detail :any
                     :why-kept [:maybe :string] :attempt [:maybe :string] :ready [:maybe :boolean]}
   :session-mark    {:unit :string :op :keyword :session [:maybe :string]}
   :main-noted      {:project :string :commit :string :observed-at :int :holding [:vector :string]}
   ;; what main holds of the claim the :design at seq :design states, as intake last found it: its
   ;; :standing, the :commits that can have landed it and, of one held or landed, its own words
   ;; (:generics). :main is the commit this was FIRST read at, which main may have left since without
   ;; changing it; for one :unread, the commit that could not be read, and :why
   :claim-on-main   {:design :int :standing :keyword :commits [:vector :string] :generics [:maybe :blob]
                     :main [:maybe :string] :why [:maybe :string] :looked-at :int}
   :job             {:job :string :origin :keyword :unit [:maybe :string] :spec [:maybe :blob]
                     :spec-cwd [:maybe :path] :rebase-onto :any :job-type :any :executor :any
                     :hears [:maybe [:vector :string]] :requests :any :timeouts :any :at :any
                     :owner [:maybe :map] :type :any :review [:maybe :map] :launcher [:maybe :map]
                     :opened-pos [:maybe :int]}
   :job-step        {:job :string :op :keyword :at :any :clock :any :call [:maybe :map]
                     :outcome :any :detail :any :actions-unknown [:maybe :boolean] :launched :any
                     :output [:maybe :blob] :exit :any}
   :attempt         {:job :string :attempt :int :op :keyword :at :any :enclosure :any :bound :any
                     :executor-state :any :reason :any :conversation :any :tokens :any :usage :any
                     :output [:maybe :blob]}
   :call-resolution {:job :string :how :keyword :body :blob}
   :operator-ask    {:ask :string :op :keyword :binds [:maybe [:vector :string]] :concerns :any
                     :content [:maybe :blob] :answer [:maybe :blob] :reason :any :by :any :at :any}
   :grant           {:grant :keyword :op :keyword :by :any :occurrence [:maybe :int]}
   :chat            {:message :string :from :keyword :text :string :images [:maybe [:vector :string]]
                     :job [:maybe :string]}
   :notice          {:notice :string :text :string}
   :review-claim    {:op :keyword :claim [:maybe :map]}
   :watch           {:watch :string :op :keyword :spec [:maybe :map] :replaces :any :how :any
                     :observed :any}
   ;; :chat and :dirs, and :moved on a :chat-enclosure, stand in logs from before nido's runtime,
   ;; where a chat could move between Sessions; nothing writes them now
   :session-down    {:at :any :measured [:maybe :map] :chat :any :dirs :any}
   :chat-enclosure  {:enclosure :any :at :any :moved [:maybe :map]}
   :chat-conversation {:conversation :string :at :any}
   :session-member    {:op :keyword :name :string :member [:maybe :map] :at :any}
   ;; a session a Session carries came up or went down, or was stopped again. :name is the
   ;; session's, as the workstream it works for lists it; :since the registration (`:registered-at`)
   ;; that came up, or was taken down. A family of its own, so a release before it folds it to nothing
   :session-presence  {:op :keyword :name :string :why :keyword :since [:maybe :string] :at :any}
   :operator-day    {:day :string :at :any :row :any}
   ;; the recipe a workstream runs, as its project's registry declared it when bound; :by is
   ;; :opened, :activated or :backfill
   :recipe-bound    {:qa :any :landing :any :by :keyword}
   ;; the release the clutch's core runs, recorded on `nido.core.domain/release-stream` at start
   :running-release {:release :string}
   ;; the landing queue (`nido.core.landing`): a change queued, its steps begun, admitted and ended,
   ;; its leaving the queue, and the question a landing interrupted too often puts to the person
   :landing-queue   {:op :keyword :unit [:maybe :string] :place [:maybe :int] :step [:maybe :keyword]
                     :onto [:maybe :string] :tip [:maybe :string] :commit [:maybe :string]
                     :by-hand [:maybe :boolean] :carries [:maybe :map] :words [:maybe :string] :outcome [:maybe :map]
                     :ask [:maybe :string] :content [:maybe :blob] :at :any}
   ;; what main took that no core upgrade had put the services onto, and how an upgrade went: paid,
   ;; failed, or a try that started none, the :tries-th in a row, put off until :retry-at
   :landing-upgrade {:op :keyword :commit [:maybe :string] :dashboard-only [:maybe :boolean]
                     :commits [:maybe [:vector :string]] :tries [:maybe :int] :retry-at [:maybe :int]
                     :words [:maybe :string] :at :any}
   ;; one project's whole trigger set as the intake host loaded it, recorded on
   ;; `nido.core.domain/triggers-stream` when it changed: {:name :enabled?}, and :schedule, the
   ;; cadence, of one a :schedule fires
   :triggers-loaded {:project :string :triggers [:vector :map]}
   ;; the session a unit's :up ran under, as the provisioner named it to the session verb
   :session-name    {:unit :string :name :string}})

(def declaration
  "The vocabulary's declaration, as `nido.libraries.murmur.vocab/vocabulary` checks it."
  {:base (assoc (update-vals families (fn [attrs] {:key [:ws :tx :i] :attrs (merge stream-key attrs)
                                                   :append-only true}))
                :tx-meta {:key [:cmd] :attrs {:cmd :string :tx :int :ws :string :at [:maybe :int]
                                              :src-pos [:maybe :int]}
                          :append-only true})
   :derived
   (merge
    {;; every fact of every stream, as one relation keyed as each family is
     :fact     {:union (vec (sort (keys families))) :key [:ws :tx :i]}
     ;; a stream's state: its facts folded in order (`nido.core.fold`); decide reads the
     ;; accumulator, a subscriber the head, and the readings the view (`nido.core.aspects`), whose
     ;; paths, as everywhere in it, are as the log keeps them
     :ws-state {:group [:ws] :key [:ws :part] :reads {:facts {:rel :fact}}
                :fold {:init nil :add `fold/add :extract `aspects/extract :order `fold/order
                       :touches `aspects/touches}}}
    ;; and what is read of them (`nido.core.derived`), where every path is as it is under this home
    derived/relations)
   ;; which streams an engine over the log derives, and when one leaves its memory; the log itself
   ;; holds every stream whatever they say
   :admission {:attr :ws :admits `streams/read?}
   :residency {:ends `streams/ends :clock `streams/clock :idle-ms (* 7 24 60 60 1000)}
   :path-resolver `path/path-under})

(def entry-reader
  "The var a relation's function reads a ledger entry's parse through, for whoever steps or reads the
   relations to bind; its namespace holds the parser, so that namespace's code key names what was
   parsed. The core names it, as it names every reading, and requires it nowhere."
  'nido.coordinator.reading.entry/*read*)

(defn ^{:malli/schema [:=> [:cat :any] [:maybe :string]]} kept-path
  "A path as a :path attribute keeps it, from the value the old store wrote: {:home-relative r}
   becomes r (\".\" for the home itself), an absolute path stays as it is; nil stays nil."
  [v]
  (cond (nil? v) nil
        (and (map? v) (string? (:home-relative v))) (let [r (:home-relative v)] (if (= "" r) "." r))
        (string? v) v
        :else (throw (ex-info (str "not a path: " (pr-str v)) {:value v}))))

(defn ^{:malli/schema [:=> [:cat :any] :any]} blob-bytes
  "The bytes a :blob holding `v` keeps: the EDN `v` prints as."
  [v]
  (.getBytes ^String (binding [*print-length* nil *print-level* nil *print-namespace-maps* false]
                       (pr-str v))
             "UTF-8"))

(defn ^{:malli/schema [:=> [:cat :any] :any]} blob-value
  "The value the bytes of a :blob hold: the inverse of `blob-bytes`."
  [bs]
  (edn/read-string (String. ^bytes bs "UTF-8")))
