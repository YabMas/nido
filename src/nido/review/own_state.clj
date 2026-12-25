(ns nido.review.own-state
  "What a claim's own state is, read off its row in a fabric reading: the one place that says what
   fukan's reasons for a claim being due do and do not tell.

   fukan's list of them (`:why`) is not complete. It always names a compound claim, a broken or
   failed one, a finding, a premise not met and a computed claim no rule answers. The other three it
   names only where none of those stands: `:no-valid-evidence`, `:argument-not-met` and
   `:unaccepted`. So a claim due for a finding alone may never have been judged, and an assumption
   due for one may not be accepted. Whoever needs either asks here, never the list.")

(def ^:private open-reasons
  "The reasons that leave a claim open rather than wrong. Any other wants the claim, what it reads,
   or something nido does not know changed."
  #{:no-valid-evidence :unaccepted :rebutted :argument-not-met :premise-not-met})

(def ^:private lifted-by-argument
  "The reasons a met argument answers, by fukan's rule for a claim met: it stands in for a verdict, a
   rule's answer or an acceptance, and never answers a finding, a compound statement or a broken
   assumption. A reason not named here is taken as one nothing answers."
  #{:no-valid-evidence :unanswered :unaccepted :argument-not-met :premise-not-met})

(def ^:private lifted-by-acceptance
  "The reasons the person's acceptance of an assumption answers: what a met argument does, and the
   findings accepted with it."
  (conj lifted-by-argument :rebutted))

(defn- lifted?
  "Whether `reasons` answers every reason in `because`. Evidence that a claim fails (`:failed`) keeps
   no claim from being met by other means, but a computed claim's rule failing (`:computed`) does."
  [reasons because computed]
  (every? #(or (reasons %) (and (= :failed %) (not computed))) because))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] [:set [:enum :verdict-holds :awaits-verdict :awaits-acceptance :acceptance-lifts :argument-lifts]]]}
  own-state
  "What stands of the claim a reading's `row` describes, itself, whatever its premises lack:

   - `:verdict-holds` — its newest judgement valid on the tree read holds, whether or not a finding
     stands against it. Read off the ledger (`:passed`, `envision/with-unruled`), so a reading the
     ledger was not put beside answers it of nothing.
   - `:awaits-verdict` — it is due, and a judge's verdict that it holds would make it live: a
     guarantee or a requirement, neither wrong nor computed, whose element is built. One a finding
     stands against is among them, since that verdict answers the finding.
   - `:awaits-acceptance` — it is due, and an assumption whose acceptance is the person's to give: a
     finding stands against it, or nobody accepted it and no argument could still meet it. Said
     whatever else is wrong with it, since acceptance answers neither a compound statement nor a
     broken one: whoever asks whether accepting it is enough reads its reasons too. That nobody
     accepted it is read off the ledger (`:unaccepted`, `envision/with-unruled`), and, where the
     ledger was not put beside the reading, off reasons that leave it open. One an argument is made
     for then waits on the argument, but a world assumption (`:species` `:assumption`) no argument
     meets.
   - `:acceptance-lifts` — it is due, and the person's acceptance would make it live as it stands.
   - `:argument-lifts` — it is due, and an argument for it that is met would make it live as it
     stands: never a world assumption, nor one a finding stands against."
  [{:keys [status why assumption computed species instance-of realized passed unaccepted]}]
  (let [b     (set (map :because why))
        open? (and (= :due status) (every? open-reasons b))]
    (cond-> #{}
      passed
      (conj :verdict-holds)

      (and open? (not assumption) (not computed) (not (and instance-of (false? realized))))
      (conj :awaits-verdict)

      (and (= :due status) assumption
           (or (b :rebutted) unaccepted
               (and open? (or (= :assumption species) (not (or (b :argument-not-met) (b :premise-not-met)))))))
      (conj :awaits-acceptance)

      ;; fukan names no reason for a world assumption whose own rule fails, so a computed one is
      ;; not said to be lifted
      (and (= :due status) assumption (not (and computed (= :assumption species)))
           (lifted? lifted-by-acceptance b computed))
      (conj :acceptance-lifts)

      (and (= :due status) (not= :assumption species) (lifted? lifted-by-argument b computed))
      (conj :argument-lifts))))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] :boolean]}
  finding-alone?
  "Whether a finding is all that keeps the claim `row` describes from being live: the newest judgement
   valid on the tree read holds, given under the judge's rule (not `:unruled`), and it is due all the
   same with nothing wrong with it."
  [row]
  (let [s (own-state row)]
    (boolean (and (s :verdict-holds) (s :awaits-verdict) (not (:unruled row))))))
