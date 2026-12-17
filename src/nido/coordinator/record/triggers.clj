(ns nido.coordinator.record.triggers
  "Per-project trigger config: schema, load, validate, find.

   See spec §Triggers."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [malli.core :as m]
   [nido.coordinator.record.session :as session]
   [nido.coordinator.record.state :as cstate]
   [nido.platform.clutch :as clutch]
   [nido.platform.io :as io]))

(def ^:private hh-mm #"^([01]\d|2[0-3]):[0-5]\d$")

(def ^:private weekdays #{:mon :tue :wed :thu :fri :sat :sun})

(def ^:private duration #"^\d+\s*[smh]$")

(defn- zone? [z]
  (try (some? (java.time.ZoneId/of (str z))) (catch Exception _ false)))

(def ScheduleSource
  "A :schedule source as a trigger declares it: one Cadence — daily at a local :at (\"HH:mm\"),
   weekly on :on days at :at, or every :every interval — each local time read in :zone, and at
   most one of the two missed-fire policies, :catch-up or :skip, under :missed. Stated here, where
   a trigger is read, so a malformed schedule is refused before an instance of it is started."
  [:and
   [:map {:closed true}
    [:type     [:= :schedule]]
    [:at       {:optional true} [:re hh-mm]]
    [:on       {:optional true} [:vector {:min 1} (into [:enum] (sort weekdays))]]
    [:every    {:optional true} [:re duration]]
    [:zone     {:optional true} [:fn zone?]]
    [:missed   {:optional true} [:enum :catch-up :skip]]
    [:max-late {:optional true} [:re duration]]
    [:poll     {:optional true} [:re duration]]]
   [:fn {:error/message "a :schedule source declares exactly one cadence: :at (with :on for weekly) or :every"}
    (fn [{:keys [at on every]}] (if every (and (nil? at) (nil? on)) (some? at)))]
   [:fn {:error/message "an :every or :poll interval is longer than zero"}
    (fn [source] (every? #(pos? (parse-long (re-find #"\d+" %))) (keep source [:every :poll])))]])

(def ^:private schedule-source-valid? (m/validator ScheduleSource))

(def Trigger
  [:and
   [:map {:closed true}
   [:name           keyword?]
   [:source         [:map [:type keyword?]]]
   ;; What a fire runs: a :skill's turn, or a :command — an argv the core runs as a run's one Job
   ;; on its command executor, in the project's directory, with no session and no agent. Exactly
   ;; one of the two; a :skill trigger renders :payload into its turn's prompt.
   [:skill          {:optional true} keyword?]
   [:command        {:optional true} [:vector {:min 1} string?]]
   [:payload        {:optional true} string?]
   ;; What each run of it is about before it reports anything: :main, the commit main@origin names
   ;; in the project's jj checkout as the run starts. Such a run starts only once that is read.
   [:subject        {:optional true} [:enum :main]]
   [:filter      {:optional true} [:map-of keyword? any?]]
   ;; ⚠ INERT, as :preprocess is: configured triggers carry it and a closed schema would reject
   ;; them, but nothing reads it — every event's id is the key a fire of it is admitted under.
   [:payload-key {:optional true} keyword?]
   [:agent       {:optional true} keyword?]
   ;; Opts this trigger's reactions into the retry rule (lane.reaction-retry): a reaction that
   ;; failed while its item did not change is attempted again with backoff, and past the cap put
   ;; to the person. true takes the defaults (5 attempts, 5m doubling, 2h ceiling).
   [:retry       {:optional true} [:or boolean?
                                   [:map {:closed true}
                                    [:attempts {:optional true} pos-int?]
                                    [:backoff  {:optional true} string?]
                                    [:ceiling  {:optional true} string?]]]]
   ;; REQUIRED, and :budget inside it is required too. A trigger is the place a
   ;; unit of autonomous work declares its brakes, and this schema used to
   ;; constrain neither whether they were declared nor what they contained — so
   ;; omitting :budget was not an error anywhere, and agent/launch! read the
   ;; resulting nil as infinite. brian's :plan-bug omitted it for months while a
   ;; comment above it asserted it ran nothing headlessly.
   ;;
   ;; Refused HERE rather than only at launch, because here nothing has been
   ;; spawned yet: a bad trigger fails when the config is read, not after a
   ;; session, a worktree and a database have been provisioned for it. The
   ;; launch-time refusal stays as the backstop for every caller that reaches an
   ;; agent without a trigger behind it.
   [:limits      [:map
                  [:budget string?]
                  [:max-failures {:optional true} pos-int?]]]
   [:priority       {:optional true} int?]
   [:priority-from  {:optional true} [:map [:property string?]]]
   [:session-profile {:optional true} keyword?]
   ;; The stage a fire's workstream is BORN at. `spawn/initial-stage` has always read it
   ;; — `(or (-> routed :trigger :workstream-stage) :triaging)` — but this map is closed
   ;; and did not carry it, so every stanza that declared it failed validation before the
   ;; reader ever ran. A default nothing could override is not a default.
   ;;
   ;; The described-intent leg is the first caller that needs it: its workstream has no
   ;; ticket to triage, and being born :triaging would put it in the intake queue asking
   ;; a person to classify a description they just typed.
   ;;
   ;; Constrained to the SAME closed vocabulary `workstream/create!` accepts, not to
   ;; keyword?: a typo, or an arc stage like :design, otherwise validated here, routed
   ;; normally, and threw only once the envelope had been drained — after the queue file
   ;; was deleted, so the request was gone and the tick took the throw with it.
   [:workstream-stage {:optional true} (into [:enum] (sort session/storable-stages))]
   ;; ⚠ INERT. The dispatch that ran these was deleted 2026-08-31 as dead code — nothing
   ;; called it and no path wrote the :preprocessing phase it was meant to run in. The key
   ;; stays because configured triggers still carry it and a closed schema would reject them;
   ;; it names preprocessors nobody runs until something is wired to read it again.
   [:preprocess     {:optional true} [:vector keyword?]]
   [:intake         {:optional true} [:enum :spawn :queue]]
   [:dry-run?       {:optional true} boolean?]
   [:enabled?       {:optional true} boolean?]
   [:uncapped?      {:optional true} boolean?]
   ;; A fire of this trigger is a run, not a workstream: one turn of the skill in a session of
   ;; its own, which writes only its run's artifacts and is over when the turn ends. For a skill
   ;; that keeps no record on a ledger — a run has none.
   [:run?           {:optional true} boolean?]
   [:max-in-flight  {:optional true} pos-int?]
   ;; The catalogue's exclusives every job of a fire requests (nido.core.job/exclusive), each a
   ;; template rendered on the fire's event as :payload is — `recovery/{{event/cause}}`, one per
   ;; cause. Unlike :max-in-flight, an exclusive is held as the catalogue says: by the job, or by
   ;; the workstream the job serves until it closes.
   [:exclusive      {:optional true} [:vector string?]]
   [:session-name-prefix {:optional true} string?]
   [:on-promote          {:optional true} [:map-of keyword? any?]]]
   [:fn {:error/message "a trigger runs exactly one of :skill and :command"}
    (fn [{:keys [skill command]}] (not= (some? skill) (some? command)))]
   ;; A queued fire is penned as a workstream, and a command has no ledger to be one on.
   [:fn {:error/message "a :command trigger is never queued: it starts as its event arrives"}
    (fn [{:keys [command intake]}] (not (and command (= :queue intake))))]
   [:fn {:error/message "a :skill trigger declares its :payload template"}
    (fn [{:keys [skill payload]}] (or (nil? skill) (string? payload)))]
   ;; A trigger on the :schedule source is kept only with a cadence and a missed-fire policy the
   ;; source can settle (ScheduleSource).
   [:fn {:error/message "a :schedule source declares one cadence and :catch-up or :skip"}
    (fn [{:keys [source]}] (or (not= :schedule (:type source)) (schedule-source-valid? source)))]])

(def TriggersFile
  [:map {:closed true}
   [:triggers [:vector Trigger]]])

(defn ^{:malli/schema [:=> [:cat :project/id] [:vector :Trigger]]}
  load-for-project
  "Read triggers.edn for a project. Returns a vector of trigger maps
   (possibly empty). Invalid entries are skipped with a stderr warning."
  [project]
  (let [path (cstate/triggers-path project)]
    (if (fs/exists? path)
      (let [raw (io/read-edn path)]
        (if (m/validate TriggersFile raw)
          (:triggers raw)
          (do
            (binding [*err* *err*]
              (.println ^java.io.PrintWriter *err*
                        (str "WARN: invalid triggers.edn for project " project
                             " — " (pr-str (m/explain TriggersFile raw)))))
            (->> (:triggers raw)
                 (filter #(m/validate Trigger %))
                 vec))))
      [])))

(defonce ^:private !builtins
  ;; (fn [project declared] -> triggers): the merge of a project's declared triggers with the
  ;; built-ins nido's code declares for it, as the process that holds them registered it.
  (atom nil))

(defn ^{:malli/schema [:=> [:cat fn?] :any]}
  register-builtins!
  "Register `f`, (fn [project declared] -> triggers), the merge of a project's declared triggers
   with the built-ins nido's code declares for it — the intake host's, registered as it loads — so
   a reader of triggers below it reads the ones the intake host runs (`effective`)."
  [f]
  (reset! !builtins f))

(defn ^{:malli/schema [:=> [:cat :project/id] [:vector :Trigger]]}
  effective
  "Every trigger `project` runs: those it declares (`load-for-project`), merged with the built-ins
   registered (`register-builtins!`); its declared ones alone in a process that registered none."
  [project]
  (let [declared (load-for-project project)]
    (if-let [f @!builtins] (vec (f project declared)) declared)))

(defn ^{:malli/schema [:=> [:cat [:vector :Trigger] :keyword] [:maybe :Trigger]]}
  find-by-name
  "Find a trigger in a loaded vector by :name. Returns nil if absent."
  [triggers name]
  (some #(when (= name (:name %)) %) triggers))

(def ^:private placeholder-re
  #"\{\{event/([^}]+)\}\}")

(defn ^{:malli/schema [:=> [:cat :string] [:or :string [:map [:home-relative :string]]]]}
  home-ref
  "How an event names `path`, a file of the home that fires it: {:home-relative <path under the
   home>}, which the home that renders the event resolves under itself (`render-payload`) — so an
   event carried into another clutch's home with what it names, by adopt or split, names it there.
   A path outside the home is answered as it is."
  [path]
  (let [root (str (fs/canonicalize (cstate/nido-root)))
        p    (str (fs/canonicalize (str path)))]
    (if (str/starts-with? p (str root "/"))
      {:home-relative (subs p (inc (count root)))}
      (str path))))

(defn- resolve-ref
  "Event value `v` as the home rendering it reads it: a `home-ref` under this home; a string with
   any path under a home this clutch's records can have been carried from rebased onto this one
   (`clutch/rehome`) — what an event written before `home-ref`, by the home adopt or split carried
   it out of, names; a path under another clutch's home, as a phoned-home message names its
   origin's, and anything else as it is — at any depth of the value, and within one that is wholly
   serialized data, as every reader of a record the clutch encodes reads it
   (`clutch/resolve-home-refs`)."
  [v]
  (clutch/resolve-home-refs (str (cstate/nido-root)) v))

(defn- lookup-path
  "Resolve a slash-delimited path like 'ticket/id' against an event map, a `home-ref` under the
   home rendering it."
  [event path]
  (let [ks (mapv keyword (str/split path #"/"))]
    (resolve-ref (get-in event ks))))

(def ^:private unfilled-placeholder
  "What a {{event/…}} the event carries no value for renders as.

   A blank cannot be told apart from a value that is genuinely empty or zero,
   and a payload template renders into the first message a session ever sees:
   `Coverage:  targets read this run` reads as a sentence missing a word, not
   as a number nobody supplied. `?` names the absence where the reader is."
  "?")

(defn ^{:malli/schema [:=> [:cat :string :map] :string]}
  render-payload
  "Replace {{event/path}} placeholders in template with values from event.
   A placeholder the event does not fill renders as `unfilled-placeholder`;
   `payload-problems` is what says the same thing to an operator."
  [template event]
  (str/replace template placeholder-re
               (fn [[_ path]]
                 (if-some [v (lookup-path event path)]
                   (str v)
                   unfilled-placeholder))))

(defn ^{:malli/schema [:=> [:cat :string :map] [:tuple :string [:map-of :string :string]]]}
  render-payload-paths
  "`render-payload` for text a later process acts on — a turn's instructions — kept in a record
   adopt or split can carry into another home before it runs: a placeholder whose value is wholly a
   path under this home renders as `{{path/<n>}}`, the path itself answered under `n` beside the
   text, as [text paths]. Kept as a whole value, the path is named home-relatively where it is
   stored and read under the home that reads it; the core's launch writes it into the text there."
  [template event]
  (let [root  (str (cstate/nido-root))
        paths (atom {})
        text  (str/replace template placeholder-re
                           (fn [[_ path]]
                             (if-some [v (lookup-path event path)]
                               (if (map? (clutch/home-refs root (str v)))
                                 (let [n (str (count @paths))]
                                   (swap! paths assoc n (str v))
                                   (str "{{path/" n "}}"))
                                 (str v))
                               unfilled-placeholder)))]
    [text @paths]))

(defn ^{:malli/schema [:=> [:cat :Trigger :map] [:vector :string]]}
  payload-problems
  "Pure. One sentence for each way this trigger's :payload template and the
   framework's contract for it disagree, given the event about to be rendered
   into it. Empty when they agree.

   The template is the one part of a trigger nothing else can hold to anything.
   It is read from ~/.nido/projects/<project>/triggers.edn, outside any repo,
   and names payload keys that ship with the code — so an adapter and the
   template that reads it can never land together, and a branch forked before a
   key was renamed asks for keys its own payload does not build. Both faults are
   otherwise silent: one loses a number, the other hands the skill its own name
   as an argument.

   Judged at FIRE, which is the only moment both halves exist: `load-for-project`
   runs on every daemon tick and has no event to check against."
  [{:keys [skill payload]} event]
  (let [prefix   (str "/" (name skill))
        unfilled (->> (re-seq placeholder-re payload)
                      (map second)
                      distinct
                      (remove #(some? (lookup-path event %))))]
    (cond-> []
      ;; The framework prepends "/<skill> " itself — see `runs/create-run!`, where
      ;; the contract is stated. A template that opens with the same token sends the
      ;; skill a second copy of its own name as its first argument.
      (= prefix (first (str/split payload #"\s" 2)))
      (conj (str "payload opens with " prefix ", which the framework prepends anyway"
                 " — the skill gets a second copy as its first argument"))

      (seq unfilled)
      (conj (str "payload asks for "
                 (str/join ", " (map #(str "{{event/" % "}}") unfilled))
                 ", which this event does not carry")))))

(defn ^{:malli/schema [:=> [:cat :string] [:vector :keyword]]}
  placeholder-keys
  "Return ordered vector of placeholder names from a trigger's :payload
   template. `{{event/url}}` → `:url`. Top-level keys only — slash-paths
   are not addressable from the form."
  [payload-template]
  (->> (re-seq #"\{\{event/([^}/]+)\}\}" payload-template)
       (map second)
       distinct
       (mapv keyword)))
