(ns nido.coordinator.report.ask
  "What asking a person a question is: one Ask shape every needs-you card is built in, and one
   registry entry per kind of question saying how its record yields that Ask.

   HIDES where each kind's question lives in its record. A blocker asks in `:needs` or `:questions`, a design
   decision in `:asks`, a design verdict in `:needs`, a phase gate in its exit criterion, and a
   triage verdict or a published PR in no field at all; the rest of nido reads an Ask and never
   which field a kind wrote. Adding a kind, or changing what one asks, is its entry here and its
   guidance addendum in `resources/asking/` — the generic flow, the work plane and the views name
   no kind.

   Pure: the caller hands `ask` the record the owed move's question lives in, the workstream's live
   intent, the actions the gate offers and any conductor note. It reads nothing; the guidance files
   are `nido.coordinator.report.ask-guidance`'s to read, by the addendum named here."
  (:require
   [clojure.string :as str]
   [malli.core :as m]
   [nido.coordinator.report :as report]))

;; ── the shape ───────────────────────────────────────────────────────────────

(def AskOption
  "One answer on offer. `:action`, when present, is the id of the gate action that gives it, so the
   card's branches and its buttons cannot disagree; an option without one is a choice the Ask's
   `:submit` sends with the other questions' choices. `:letter` is the record's name for it — what an
   answer is stored as, never what the card shows."
  [:map {:closed true}
   [:letter       :string]
   [:label        :string]
   [:summary      :string]
   [:consequence  {:optional true} :string]
   [:recommended? {:optional true} :boolean]
   [:action       {:optional true} :keyword]])

(def ^:private non-blank-string
  [:and :string [:fn {:error/message "never blank"} (complement str/blank?)]])

(def AskQuestion
  "One question of an Ask, in its parts: `:question` is its one sentence; `:context` what the answer
   depends on, in reading order; `:recommendation` the answer its writer supports, present only when
   the writer had one; `:after` what follows the answer; `:options` its branches, possibly none."
  [:map {:closed true}
   [:question       non-blank-string]
   [:context        [:vector :string]]
   [:recommendation {:optional true} non-blank-string]
   [:after          {:optional true} non-blank-string]
   [:options        [:vector AskOption]]])

(def ^:private one-line
  [:and non-blank-string
   [:fn {:error/message "one line"} #(not (re-find #"\R" %))]])

(defn- on-one-line
  "`s` with every run of whitespace a line break is in made one space."
  [s]
  (str/replace s #"\s*\R\s*" " "))

(def AnswerDoes
  "What giving one of the gate's actions does: what it records, and whom it resumes."
  [:map {:closed true}
   [:action :keyword]
   [:label  :string]
   [:does   :string]])

(def Ask
  "What a person is asked at one gate. `:question` is its one-line headline, what a list row
   previews; `:questions` are what the card asks, one at a time, in order — one for most kinds, one
   per defect on a triage verdict; `:submit` is the gate action that sends the choices made across
   questions, present exactly when some option has no action of its own; `:answer-does` has one
   entry per action the gate offers; `:goal` is the workstream's live intent, done-whens in the
   intent's order; `:note` is a conductor's escalation riding on the owed move."
  [:map {:closed true}
   [:kind        :keyword]
   [:question    one-line]
   [:questions   [:vector {:min 1} AskQuestion]]
   [:submit      {:optional true} :keyword]
   [:answer-does [:vector AnswerDoes]]
   [:goal        {:optional true} [:map {:closed true}
                                   [:goal :string]
                                   [:done-when [:vector :string]]]]
   [:note        {:optional true} :string]])

;; ── what an action does ─────────────────────────────────────────────────────

(defn- lettered
  "The letter an `<prefix>-<letter>` action id stands for, or nil."
  [prefix id]
  (some #(when (= id (keyword (str prefix "-" (str/lower-case %)))) %) report/option-letters))

(defn- does
  "What giving action `a` does, in the person's terms. Read off the action's id, kind and `:answers`
   — the resolver the gate says it reaches where one id has several — never off the kind of
   question: the same button does the same thing on every card.

   A lettered action is worded without its letter, so every option on one gate does the same thing
   in the same words and the card can say it once beneath them, rather than once per option."
  [{:keys [id kind answers]}]
  (or
   (when (lettered "option" id)
     (str "Choosing an answer records it. A session parked on the question resumes with it; "
          "otherwise it waits on the ledger for whoever takes the workstream up next."))
   (case id
     :assert-gate  "Records what you observed as the gate's evidence and opens the next phase."
     :approve-claim  (str "Makes the claim part of the project's design. The coordinator then "
                          "proposes a recipe, which comes to you as well.")
     :approve-recipe "The coordinator plans the drain's slices by this recipe."
     :close-drain    "Ends the drain. Its coordinator runs no more."
     :apply        (case answers
                     :proposal  "Accepts the proposal and files it as a ticket."
                     :questions (str "Accepts the triage verdict with the fixes you chose and writes it to "
                                     "the ticket; a question you left open is left to whoever builds it.")
                     "Accepts the triage verdict and writes it to the ticket, leaving the fix's direction open.")
     :answer-questions (str "Records your answer to each question — a choice, your words, both, or left open. "
                            "A session parked on them resumes with every answer; otherwise they wait on "
                            "the ledger for whoever takes the workstream up next.")
     :defer        (str "Accepts the triage verdict and writes it to the ticket, leaving every question "
                        "open for whoever builds it.")
     :dismiss      "Dismisses the workstream from the board; Restore brings it back."
     :done         "Marks the workstream done and stops its sessions."
     :drop         "Drops the workstream off the queue."
     :promote      "Starts implementing the workstream in a session of its own."
     :restore      "Puts the workstream back on the triage queue."
     :try-again    (str "Keeps your Land: nido clears the refusal — rebasing onto main, re-running the "
                        "tests and checks — and lands again, asking you once more only after three more refusals.")
     :send-back    (str "Sends the work back for rework: your Land is spent, and the workstream goes back "
                        "to being built and reviewed.")
     ;; `:answers` names the resolver the words reach when it is not a parked agent's resume.
     :reply        (case answers
                     :ledger    (str "Records your words on the ledger as the blocker's answer. Nobody "
                                     "is resumed: whoever takes the workstream up next reads it there.")
                     :conductor (str "Records your words as the answer to the conductor's escalation; "
                                     "the conductor reads it on its next pass.")
                     (if (= :resume kind)
                       "Sends your words to the parked session, which resumes with them."
                       "Records your words as the answer."))
     nil)
   "Acts on the workstream as its label says."))

(defn- answer-does
  [actions]
  (mapv (fn [{:keys [id label] :as a}]
          {:action id :label (str label) :does (does a)})
        actions))

(defn- branches
  "Lettered branches of a record, as options tied to the gate's `<prefix>-<letter>` actions. A
   branch the gate offers no action for is left out: an option nobody can give is not on offer."
  [prefix actions items ->option]
  (let [offered (into #{} (map :id) actions)]
    (vec (keep-indexed
          (fn [i item]
            (let [l (report/option-letter i)
                  id (when l (keyword (str prefix "-" (str/lower-case l))))]
              (when (and id (offered id))
                (merge {:letter l :action id} (->option item)))))
          items))))

;; ── the kinds ───────────────────────────────────────────────────────────────

(defn- non-blank [& xs] (vec (remove #(or (nil? %) (str/blank? (str %))) xs)))

(def ^:private grant-phrases
  "What choosing an option that grants a kind hands the seat, as the card says it."
  {:intent "the seat writes the goal amendment itself"})

(defn- blocker-option
  "A blocker's option as the card shows it. What picking it does beyond answering — handing the
   seat an act — is said beside the consequence: the person should see it before they pick it.
   An :approves-design or a grant to land an older blocker carries is not said, because picking it
   approves and lands nothing."
  [{:keys [label summary consequence recommended? grants]}]
  (let [granted (when-let [phrases (seq (keep grant-phrases grants))]
                  (str "Choosing this, " (str/join " and " phrases) "."))
        said    (str/join " " (remove str/blank? [consequence granted]))]
    (cond-> {:label label :summary (str summary)}
      (not (str/blank? said)) (assoc :consequence said)
      recommended?            (assoc :recommended? true))))

(defn- direction-option
  "A triage direction as a choice of its question: answered by Accept, so it carries no action."
  [i {:keys [label shape effort]}]
  (when-let [l (report/option-letter i)]
    (cond-> {:letter l :label (if (str/blank? label) l label) :summary (str shape)}
      effort (assoc :consequence (str "Effort: " (report/effort-label effort))))))

(defn- triage-question
  [{:keys [question context recommendation after directions]}]
  (cond-> {:question (if (str/blank? question) "Which fix should be built?" (str/trim question))
           :context  (non-blank context)
           :options  (vec (keep-indexed direction-option directions))}
    (not (str/blank? recommendation)) (assoc :recommendation recommendation)
    (not (str/blank? after))          (assoc :after after)))

(def ^:private registry
  "One entry per move a person owes. `:record` picks the record the move's question lives in, from
   the gate's report, the record of each format the work plane handed (`newest` of a format) and
   the gate's actions; `:question` reads it for the Ask's headline. A kind asking one question
   gives its `:context` and `:options` (with the actions, for options); one asking it in parts, or
   asking several, gives `:questions` instead, and `:submit` when its choices are sent together.
   `:guidance` names the addendum in resources/asking/ its authors are briefed with. `:generic`
   answers for anything unregistered."
  {:answer-blocker
   {:guidance  "answer-blocker"
    ;; The gate's report IS the owed blocker: the work plane hands the buried one when later
    ;; records covered it, because which blocker is owed is the position's to say.
    ;; One question per question it asks (`report/blocker-questions`). A single one is answered
    ;; by its own option buttons; several are answered together by :answer-questions, their
    ;; options only choices — so the headline a row previews is the first question.
    :record    (fn [report _ _] report)
    :question  (fn [r] (:question (first (report/blocker-questions r))))
    :questions (fn [{:keys [after] :as r} actions]
                 (let [qs (report/blocker-questions r)]
                   (if (next qs)
                     (vec (map-indexed
                           (fn [i {:keys [question context recommendation options]}]
                             (cond-> {:question question :context context
                                      :options  (vec (keep-indexed
                                                      (fn [j o] (when-let [l (report/option-letter j)]
                                                                  (assoc (blocker-option o) :letter l)))
                                                      options))}
                               recommendation                           (assoc :recommendation recommendation)
                               (and (= i (dec (count qs))) (not (str/blank? after))) (assoc :after after)))
                           qs))
                     [(-> (first qs)
                          (dissoc :id)
                          (assoc :options (branches "option" actions (:options (first qs)) blocker-option)))])))
    :submit    (fn [r actions]
                 (when (and (next (report/blocker-questions r))
                            (some #(= :answer-questions (:id %)) actions))
                   :answer-questions))}

   :assert-gate
   {:record   (fn [_ _ actions] {:criterion (some :criterion actions)})
    :question (fn [{:keys [criterion]}]
                (str "Have you observed this on the running system: " (or criterion "the phase's exit criterion") "?"))
    :context  (fn [{:keys [claim]}]
                (non-blank (when claim (str "This phase claims: " claim))))}

   :accept-triage
   ;; Owed over a Notion triage or a Slack proposal alike (`standing/verdict-kinds`): the record is
   ;; whichever of the two the work plane handed, the newer when it handed both.
   {:record   (fn [_ newest _]
                (last (sort-by #(or (:seq %) 0)
                               (keep newest [:triage-report :proposed-ticket :proposed-tickets]))))
    :question  (fn [{:keys [format title doubt]}]
                 (case format
                   :proposed-ticket  (str "File “" title "” as a ticket?")
                   :proposed-tickets (if doubt
                                       (str "The triage doubts “" title "” is a problem — reply to override it, or dismiss it?")
                                       (str "File the tickets proposed from “" title "”?"))
                   (str "Accept the triage of “" title "”?")))
    ;; A proposal is one option-less question, answered by Apply. A verdict that asks nothing is
    ;; asked as its own acceptance, over its determination; one that asks is asked as its
    ;; questions, the verdict's summary leading the first.
    :questions (fn [{:keys [format summary determination ticket-type priority doubt tickets] :as r} _]
                 (let [question ((get-in registry [:accept-triage :question]) r)]
                   (case format
                     :proposed-ticket
                     [{:question question
                       :context  (into (non-blank (str "Proposed " (or ticket-type "ticket")
                                                       (when priority (str ", priority " priority)) ".")
                                                  doubt)
                                       (keep (fn [{:keys [heading text]}]
                                               (when-not (str/blank? text) (str heading ": " text))))
                                       (concat (report/product-sections r) (report/analysis-sections r)))
                       :options  []}]

                     :proposed-tickets
                     [{:question question
                       :context  (non-blank doubt
                                            (when (seq tickets)
                                              (str "Proposed: " (str/join "; " (map #(-> % :ticket :title) tickets)) ".")))
                       :options  []}]

                     (let [verdict (non-blank (when determination (str "Determination: " (name determination) "."))
                                              summary)
                           qs      (mapv triage-question (report/triage-questions r))]
                       (if (seq qs)
                         (update-in qs [0 :context] #(into verdict %))
                         [{:question question :context verdict :options []}])))))
    :submit    (fn [{:keys [format] :as r} actions]
                 (when (and (= :triage-report format)
                            (some (comp seq :directions) (report/triage-questions r))
                            (some #(= :apply (:id %)) actions))
                   :apply))}

   ;; The third refusal in a row of a landing the person's Land granted: the record is the refusal
   ;; that placed it, carrying the refusals in a row (`board/ledger-gate`), each quoted in its words.
   :answer-refusal
   {:record   (fn [report _ _] report)
    :question (fn [{:keys [refusal]}]
                (str "nido could not land this after " (or (:in-a-row refusal) 3)
                     " refusals in a row — try again, or send it back for rework?"))
    :context  (fn [{:keys [refusal]}]
                (apply non-blank (map #(str "Refused: " (:words %)) (:row refusal))))}

   ;; A drain's moves: its claim (the :design, with the claim in the words main or the held design
   ;; states it, `work/ledger-gate`), its recipe proposal, its close (over its census).
   :approve-claim
   {:record   (fn [report _ _] report)
    ;; With several commits on main that could be it, no button can say which: the card asks for it.
    :question (fn [{:keys [candidates]}]
                (if (seq candidates)
                  "Say which commit holds this drain's claim"
                  "Approve this drain's claim as the project's design?"))
    :context  (fn [{:keys [claim candidates drain summary] :as record}]
                (-> (if (seq candidates)
                      [(str "Main holds " (count candidates) " commits that could be the claim: "
                            (str/join ", " (map #(subs % 0 (min 12 (count %))) candidates))
                            ". Nido cannot tell which one is meant, so approve the right one on the command line:")
                       (str "```\nnido drain:claim :project " (name (:project drain)) " :drain " (:ws-id drain)
                            " :design " (:seq record) " :commit <commit>\n```")]
                      (mapv (fn [{:keys [says held-by]}] (str "“" says "” — held by " held-by ".")) claim))
                    (conj summary)))}

   :approve-recipe
   {:record   (fn [report _ _] report)
    :question (fn [_] "Approve the recipe proposed for this drain?")
    :context  (fn [{:keys [reason]}] (non-blank reason))}

   :close-drain
   {:record   (fn [report _ _] report)
    :question (fn [_] "Nothing is left to drain. Close this drain?")
    :context  (fn [_] [])}

   :generic
   {:record   (fn [report _ _] report)
    :question (fn [{:keys [title summary needs]}]
                (or (not-empty needs) (not-empty title) (not-empty summary)
                    "This workstream is waiting on you."))
    :context  (fn [_] [])}})

(defn ^{:malli/schema [:=> [:cat] [:vector :keyword]]}
  kinds
  "The kinds of question registered, :generic among them."
  []
  (vec (sort (keys registry))))

;; ── asking ──────────────────────────────────────────────────────────────────

(defn- goal-of [{:keys [goal done-when]}]
  (when (and (string? goal) (not (str/blank? goal)))
    {:goal goal :done-when (vec (filter string? done-when))}))

(def ^:private Inputs
  [:map
   [:report  [:maybe :map]]
   [:entries [:vector :map]]
   [:actions [:vector [:map [:id :keyword]]]]
   [:intent  {:optional true} :map]
   [:note    {:optional true} :string]])

(defn- answers-coherent?
  "Every action an Ask names is one its gate offers, and an Ask answers in one mode: without
   `:submit` every option carries its own action; with one, no option does and `:submit` sends the
   choices — a question without options answered on the card in words. An option nothing can send is not on offer, and a
   mix would leave a reader to work out which buttons answer and which only choose."
  [{:keys [questions submit]} actions]
  (let [offered (into #{} (map :id) actions)
        options (mapcat :options questions)]
    (and (every? offered (keep :action options))
         (if submit
           (and (not-any? :action options) (offered submit))
           (every? :action options)))))

(defn- build
  "The Ask `entry` yields for kind `k`, or nil when what it yields is not one."
  [k entry {:keys [report entries actions intent note]}]
  (let [newest    (fn [fmt] (last (filter #(= fmt (:format %)) entries)))
        record    (or ((:record entry) report newest actions) {})
        q         (str/trim (str ((:question entry) record)))
        questions (if-let [f (:questions entry)]
                    (f record actions)
                    [{:question q
                      :context  ((:context entry) record)
                      :options  (if-let [f (:options entry)] (f record actions) [])}])
        submit    (when-let [f (:submit entry)] (f record actions))
        out       (cond-> {:kind        k
                           :question    (on-one-line q)
                           :questions   (vec questions)
                           :answer-does (answer-does actions)}
                    submit                        (assoc :submit submit)
                    (goal-of intent)              (assoc :goal (goal-of intent))
                    (not (str/blank? (str note))) (assoc :note note))]
    (when (and (m/validate Ask out) (answers-coherent? out actions)) out)))

(defn ^{:malli/schema [:=> [:cat :keyword [:map
                                           [:report [:maybe :map]]
                                           [:entries [:vector :map]]
                                           [:actions [:vector [:map [:id :keyword]]]]
                                           [:intent {:optional true} :map]
                                           [:note {:optional true} :string]]]
                       :Ask]}
  ask
  "The Ask for one gate. `kind` is the move a person owes; `inputs` is {:report <the gate's report —
   the owed blocker when one is owed> :entries <one record of each format a question can live in —
   for the format the owed move was placed on, that record, else the newest> :actions <the gate's
   action descriptors> :intent <the live intent> :note <a conductor's escalation on the owed move>}.

   The one place an Ask is made, and the one place it is checked: what a kind's entry yields that
   is not an Ask, like an unregistered kind, answers through the generic entry instead, so a kind
   whose record is malformed still asks something rather than costing the inbox its card."
  [kind inputs]
  (let [inputs (update inputs :entries #(vec (or % [])))]
    (when-not (m/validate Inputs inputs)
      (throw (ex-info "Not ask's inputs" {:kind kind :explain (m/explain Inputs inputs)})))
    (or (when-let [entry (get registry kind)] (build kind entry inputs))
        (build :generic (:generic registry) inputs)
        (throw (ex-info "No Ask could be built" {:kind kind})))))

;; ── guidance ────────────────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :keyword] [:maybe :string]]}
  addendum
  "The name of the guidance addendum an author of a `kind` question is briefed with beside the
   generic asking guidance (`nido.coordinator.report.ask-guidance`), or nil. `:escalation` and
   `:design-question` are kinds here though no move is owed for either: the first is the
   conductor's own way of asking, the second a design round's, whose question reaches the person as
   the blocker the driver parks on it."
  [kind]
  (or (get-in registry [kind :guidance])
      ({:escalation "escalation" :design-question "design-question"} kind)))
