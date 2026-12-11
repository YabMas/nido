(ns nido.review.prompts
  "Prompt text for the review loop's codex + claude stages."
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]     ; used by warden-prompt / fix-prompt (Tasks 5–6)
   ;; For `seam-closure` only. The three ways a seam can be closed are a fact
   ;; about the record's schema, which lives there; rendering them here in a
   ;; second `case` would drop a fourth closure kind silently on whichever side
   ;; was not edited.
   [nido.coordinator.report :as report]
   [nido.coordinator.report.model :as claim-model]
   [nido.review.loop :as loop]))

(defn ^{:malli/schema [:=> [:cat :int] :string]}
  repairs-phrase
  "`n` repairs in words, as the warden and the gate both say a count of them."
  [n]
  (case n
    1 "one repair"
    2 "two repairs"
    3 "three repairs"
    (str n " repairs")))

(def review-prompt
  "codex review-guidelines prompt (lifted from codex's review template)."
  (slurp (io/resource "review/review_prompt.md")))

(defn- brief-field
  [label v]
  (when-not (str/blank? (str v))
    (str label ": " v "\n")))

(defn ^{:malli/schema [:=> [:cat :map] :string]}
  layer-brief-block
  "The bounding preamble for a review aimed at ONE layer of a stack, built from
   that layer's `/stack` §5 brief. nil when there is no brief — a whole-stack
   review is not bounded by one, and saying nothing is better than saying
   \"no brief\", which reads as an instruction to go wide.

   `Out of scope` is the field that makes bounded review work: without it every
   reviewer re-derives the whole change and the stack's benefit is lost. It is
   stated as a prohibition here rather than as context, because a reviewer given
   it as context flags the item anyway and lets the reader sort it out.

   `Verify` is stated as evidence for the same reason. The reviewer works under
   a read-only sandbox and cannot execute a test, so a Verify field naming a
   test namespace is discharged by READING it — each assertion the layer left
   standing, held against what the layer changed. Phrase it as checks to run
   and a reviewer with the contradicted assertion open in front of it reports
   nothing: it has no reading of an instruction it cannot carry out."
  [{:keys [subject mode claims verify lane out-of-scope deviations]}]
  (when (or claims verify out-of-scope)
    (str
     "THIS REVIEW IS BOUNDED TO ONE LAYER OF A STACKED CHANGE.\n\n"
     (brief-field "Layer" subject)
     (brief-field "Review mode" (some-> mode name))
     (brief-field "Claims" claims)
     (brief-field "Verify" verify)
     (brief-field "Lane" lane)
     (brief-field "Out of scope" out-of-scope)
     "\nHow to use this:\n"
     "- Review ONLY what this layer changes. The range below is its whole diff.\n"
     "- Out of scope is a PROHIBITION, not context. Do not flag those items —\n"
     "  they belong to another layer or another ticket, and someone has already\n"
     "  decided where. Flagging them re-derives the whole change, which is the\n"
     "  cost this layering exists to avoid.\n"
     "- Claims is what this layer asserts about itself, and CHECKING IT IS\n"
     "  YOURS. A finding that shows a claim is FALSE is the most valuable thing\n"
     "  you can return — say plainly which claim, and what you saw that\n"
     "  contradicts it. The commonest case is the sharp one: a layer labelled\n"
     "  `mechanical` with a site that got special handling is not mechanical,\n"
     "  and that is a real decision smuggled into a diff a reviewer was about\n"
     "  to skim.\n"
     "- If you CANNOT check a claim from this diff alone, say so and say which\n"
     "  claim. Do not guess, and do not go looking above — you cannot see up\n"
     "  there, and a claim that needs the layer above to verify was written at\n"
     "  the wrong altitude. That is itself the finding, and it is one only you\n"
     "  can make: nobody else is holding this claim against this diff.\n"
     "- Verify names the concrete checks this layer should pass, and the test\n"
     "  namespaces it names are EVIDENCE you must read rather than background.\n"
     "  Read each at <head> and hold every assertion still standing there\n"
     "  against what this layer changed — you cannot run them, so that reading\n"
     "  is the whole discharge. An assertion this layer UPDATED is the author\n"
     "  keeping its own brief true; one it contradicted and left standing is a\n"
     "  finding, and it goes red the moment anybody runs it.\n"
     "- A `mechanical` layer asserts uniformity: your job is to find the one\n"
     "  place that got special handling, not to reopen the decision. A\n"
     "  `judgment` layer owns a decision: weigh it.\n\n"
     ;; The claim is the thing this reviewer is told to attack, so a claim
     ;; already known to be too strong is the defect it is most likely to find —
     ;; and a `deviation` is precisely the ruling that this one is not going to
     ;; be repaired. Withheld, the reviewer spends the round rediscovering it and
     ;; the warden spends another settling it again.
     (when (seq deviations)
       (str "WHERE THIS CLAIM IS ALREADY KNOWN NOT TO HOLD\n\n"
            "A previous run found each of these, and it was decided the claim\n"
            "was overstated rather than that the code was wrong. Both are kept:\n"
            "the claim says what was intended, these say what happened. They are\n"
            "SETTLED — do not report them again.\n\n"
            (->> deviations (map #(str "- " % "\n")) (apply str))
            "\n"
            "A defect these do not cover is still yours, including one in the\n"
            "same area. Say what is different about it.\n\n")))))

(def ^:private fixer-account-chars
  "How much of a fixer's own account a reader is shown, PER FINDING the fixer was
   handed.

   Enough for the summary a fixer ends on — what it changed, and what it could
   not check — and short of the transcript some end on instead. The whole text
   is on the fix row in the loop's report either way, so the cap costs a reader
   nothing and bounds a prompt that is otherwise sized by however talkative one
   agent was.

   Per handed finding rather than per account, because an account's length is
   set by how much the fixer was asked to do: a batch of three findings is three
   repairs to describe, and a flat budget spends the same characters on it as on
   one. Held flat, every account of one run — seven of them, 2001 to 3251 chars
   — was over the cap."
  1200)

(def ^:private min-section-chars
  "The smallest budget worth cutting a section into, and so the cap on how many
   sections one account is cut into.

   A cut section is a head, an elision marker and a tail. Below about this much
   there is no room for a sentence at either end, and the marker — which is not
   account text and is not paid for out of the budget — costs more than the
   fragments it separates. So a budget serves at most `budget` /
   `min-section-chars` sections, and adjacent sections past that are grouped and
   cut as one: a shorter account read in whole treatments beats a longer one
   read in fragments."
  300)

(defn- cut-middle
  "`s` reduced to `budget` characters by removing its MIDDLE.

   The elision says how much it dropped, so a reader can tell a whole text from
   a cut one and knows the two halves it is holding are not adjacent."
  [s budget]
  (if (<= (count s) budget)
    s
    (let [half (quot budget 2)]
      (str (subs s 0 half)
           "\n  …[" (- (count s) (* 2 half)) " chars elided]…\n  "
           (subs s (- (count s) half))))))

(def ^:private section-opener
  "A line that opens a new section of an account: a markdown heading, a numbered
   item, or a bold lead-in — the three ways a fixer marks off one repair's
   treatment from the next.

   A BULLET is deliberately not one. A list under a heading is a single
   treatment, and splitting at every bullet hands each item a share too small to
   hold a sentence."
  #"^\s{0,3}(?:#{1,6}\s|\d{1,2}[.)]\s|\*\*\S)")

(defn- account-sections
  "`account` split at each `section-opener` line. Text before the first one is a
   section too — the summary an account opens with."
  [account]
  (->> (str/split-lines account)
       (reduce (fn [secs line]
                 (if (or (empty? secs) (re-find section-opener line))
                   (conj secs [line])
                   (update secs (dec (count secs)) conj line)))
               [])
       (mapv #(str/join "\n" %))))

(defn- merge-adjacent
  "`secs` merged into at most `k` groups of adjacent sections, near-equal in
   count. The identity when there are already `k` or fewer."
  [secs k]
  (if (<= (count secs) k)
    secs
    (->> secs
         (map-indexed (fn [i s] [(quot (* i k) (count secs)) s]))
         (partition-by first)
         (mapv #(str/join "\n" (map second %))))))

(defn- section-budgets
  "`budget` split across sections of lengths `lens`, so that no section is cut
   while another keeps more than its equal share: one that already fits its
   share is kept whole and returns the difference to the sections that do not.

   Equal shares rather than proportional ones, because the long section of an
   account is the transcript and the short ones are the conclusions. Sizing a
   share by the text it is cutting spends the budget on exactly the part this
   cut exists to drop."
  [lens budget]
  (loop [budgets (vec lens)
         open    (set (range (count lens)))
         budget  budget]
    (let [share (quot budget (max 1 (count open)))
          whole (filter #(<= (nth lens %) share) open)]
      (if (seq whole)
        (recur budgets
               (reduce disj open whole)
               (- budget (reduce + (map #(nth lens %) whole))))
        (reduce #(assoc %1 %2 share) budgets open)))))

(def ^:private typed-line
  "A line of a fixer's account written in one of the forms `answers-block` asks
   for — an UNREPAIRED answer, a SIBLING, an ALSO-FIXED, a SWEPT, a PRESSURE,
   the VERIFIED line. SWEPT and PRESSURE are read by no parser, only by the next
   reader, and are typed so that the cut keeps them: a sweep that found nothing
   keeps the places it dismissed, and a structural remark stays beside the
   repair it was made about. Bullets and backticks around a line are tolerated,
   as the parser tolerates them."
  #"^[^\S\n]*(?:[-*>•][^\S\n]*)?`?(?:UNREPAIRED|SIBLING|ALSO-FIXED|SWEPT|PRESSURE|VERIFIED)`?[^\S\n]")

(def ^:private section-lead-re
  "The words of a section's opening line once its heading, numbering or bold
   markup is stripped, up to the first colon or closing `**`."
  #"^\s{0,3}(?:#{1,6}\s+|\d{1,2}[.)]\s+|\*\*)([^:*\n]*)")

(def ^:private code-term-re
  "A token that reads as code rather than prose: a backticked span, or a word
   joined to another by `-`, `/` or `.` — `bytes-hash`, `src/a.clj`,
   `nido.review`."
  #"`([^`\n]+)`|[A-Za-z][\w?!*]*(?:[-/.][A-Za-z][\w?!*]*)+")

(defn- section-terms
  "The terms by which a reader could name `section`: the words of its lead (a
   `**Sweep:**` section is named by \"sweep\") and every code token in it.
   Lowercased; lead words under four letters are dropped as too common to name
   anything."
  [section]
  (let [lead (some-> (re-find section-lead-re section) second)]
    (into (set (->> (re-seq #"[A-Za-z]{4,}" (str lead)) (map str/lower-case)))
          (comp (map #(if (vector? %) (or (second %) (first %)) %))
                (filter #(>= (count %) 5))
                (map str/lower-case))
          (re-seq code-term-re section))))

(defn- cited-by?
  "Whether any of the `standing` texts names a term of `section`. A lead word
   is matched as a whole word, a code token as a substring."
  [standing section]
  (let [texts (map str/lower-case standing)]
    (boolean
     (some (fn [term]
             (let [re (re-pattern (str "(?<![\\w-])" (java.util.regex.Pattern/quote term) "(?![\\w-])"))]
               (some #(re-find re %) texts)))
           (section-terms section)))))

(defn- account-excerpt
  "A fixer's account, cut to what its handed findings buy — from the middle of
   each SECTION, so both ends of every one of them survive.

   The two ends of a treatment are the two things worth reading and they say
   different things: it opens with what the fixer changed and closes with what
   it could not — the verification it could not run, the sibling in another
   layer it was ordered to name rather than touch. What sits between them is
   transcript.

   That premise is about one repair, not about the message that carries them
   all. An account of two findings closes the first one in the MIDDLE of its
   text, so a single cut through the whole account is aimed straight at it: on a
   4058-char account at budget 2400, one contiguous 1658-char elision removed
   the entire treatment of the second finding — including the residual its
   repair had deliberately left, which the post-loop verdict then found breaks a
   design invariant no reviewer had been shown it. Cutting each section against
   its own share keeps the closing sentence of every repair, which is the one
   the next round needs.

   The budget buys account text; the elision markers are extra, and
   `min-section-chars` is what bounds how many of them there can be.

   A TYPED line — see `typed-line` — is never cut and never paid for: each is
   taken out before the budget is spent and appended whole after it. They are
   the account's conclusions as data, and a conclusion is exactly what a middle
   cut kept landing on — a sweep's named sites, a residual's file path, both
   elided in six runs running and each time filed by the warden as unplaceable.

   A section an item of `standing` CITES — see `cited-by?` — is kept whole the
   same way, taken out before the cut and appended after it. Those are what a
   reader already said it could not settle; cut again, the warden held a
   question unverifiable round after round whose answer was in the section it
   had been shown only the ends of."
  ([account handed] (account-excerpt account handed nil))
  ([account handed standing]
  (let [lines  (str/split-lines (str/trim (str account)))
        typed  (into [] (comp (filter #(re-find typed-line %)) (map str/trim)) lines)
        a      (str/trim (str/join "\n" (remove #(re-find typed-line %) lines)))
        texts  (remove str/blank? (map str standing))
        cited? (if (seq texts) #(cited-by? texts %) (constantly false))
        secs   (account-sections a)
        kept   (filterv cited? secs)
        a      (if (seq kept) (str/trim (str/join "\n" (remove cited? secs))) a)
        budget (* fixer-account-chars (max 1 handed))
        cut    (if (<= (count a) budget)
                 a
                 (let [secs (merge-adjacent (account-sections a)
                                            (max 1 (quot budget min-section-chars)))]
                   (str/join "\n" (map cut-middle secs (section-budgets (map count secs) budget)))))]
    (str/join "\n" (remove str/blank? (concat [cut] kept typed))))))

(defn- handed-line
  "One finding a fixer was handed. On a landed row, `answer` is what the fixer
   said instead of repairing it — see `nido.review.stages/fix-outcomes` — and is
   marked, because a commit beside the id otherwise reads as its repair. A
   repair nobody ran a check of is marked `unverified`, because that reader is
   the first to check it."
  [{:keys [title sweep answer unverified]}]
  (str "    · " title (when sweep "  [SWEEP]")
       (when answer (str "  [" (str/upper-case (name answer)) " — not repaired]"))
       (when unverified "  [UNVERIFIED — its fixer ran nothing to check it]")
       "\n"))

(defn ^{:malli/schema [:=> [:cat :any] [:maybe :string]]}
  prior-fixes-block
  "What a fixer already did to the range under review — rows of
   `nido.review.stages/fix-outcomes` — the findings it was handed, what it said
   about them, and whether any edit of its is in the code.

   The reviewer starts cold every round and is shown a diff, never a history, so
   nobody in the loop is ever asked the one question a repair raises: did that
   fix close what it was handed. A sweep is where it costs most — the fixer is
   told to repair one instance and then audit for its siblings, so a partially
   completed sweep is its expected failure and it leaves the rest at exactly the
   lines this reviewer is already reading. One such defect was repaired in round
   1, went unreported in round 2, and came back at the same window in rounds 3
   and 4, recognised each time only by the warden chaining handles across the
   gap.

   The account is handed over as a CLAIM rather than as a record, and stated as
   one: a reviewer that believes it has been talked out of the diff, which is
   worse than not being told. What it buys is something falsifiable — a fixer
   that says it covered the enum check but not the cross-field rule has named
   where to look.

   A REFUSED entry is the same claim about an edit that is NOT in the range: the
   rebase would not take the repair and it was put back, so the code is what the
   round before it read and the finding is untouched. It is the one entry here
   whose findings are still true by construction, and saying so is the whole
   point of carrying it — the round that had none of this re-read a
   byte-identical patch and returned `correct` on the P2 it was hiding. Its
   commit is not shown: this reader cannot look at it, and a change id beside a
   landed one would read as a claim that the edit is in the range.

   An ARGUED entry wrote no edit at all, so the range is again what the round
   before read, and the account is the fixer's argument for leaving it — where
   it looked and why it stopped. That can be the most decisive evidence a run
   holds: one such account recorded an integration test executed and the
   refusal firing on exactly the case its finding described, and the reviewer
   of that byte-identical patch was shown none of it. It is an argument, not a
   verdict on the code, for the reason an account is a claim. ARGUED and not
   declined, because `declined` is the warden's word for a defect the branch
   decided to ship, and one word for both reads a fixer's refusal as a
   decision; see `fixer-declines-block`.

   An ABOVE entry landed, but on a higher layer, for a finding this layer's
   reviewer raised. It is the inverse of REFUSED: the edit is in the merged tree
   and not in the range, so the finding under it is still true of the code this
   reviewer reads and already closed where the stack lands. Unsaid, that reads
   as a defect nobody has touched, and one layer re-raised a defect repaired
   above it in every round after the repair. Its commit IS shown, beside the
   layer that holds it: it is in the branch, and opening it is how this reader
   checks the claim.

   Each marker is explained only where an entry carries it. The block is paid
   for on every round of every layer a fixer touched, and most of them hold
   only landed repairs."
  [prior-fixes]
  ;; A decline carried beside a landed edit is already on that edit's own row,
  ;; marked per finding; listed again it would read as a fixer that wrote nothing.
  (when-let [prior-fixes (seq (remove #(and (= :declined (:outcome %)) (:commit %)) prior-fixes))]
    (let [has?   (set (map :outcome prior-fixes))
          above? (some :above prior-fixes)]
      (str
       "A FIXER ALREADY WORKED ON WHAT YOU ARE REVIEWING, EARLIER IN THIS RUN.\n\n"
       "Each entry is what a fixer was handed, what it did about it, and the fixer's\n"
       "own words about it. Those words are a CLAIM about the code, not a record\n"
       "of it — check them against the range below rather than accepting them.\n\n"
       (when (has? :refused)
         (str "An entry marked REFUSED is NOT in the range below. The rebase would not\n"
              "take that repair and it was put back, so the code you are reading is\n"
              "unchanged and every finding under it is still true. Its account says\n"
              "where the fixer looked, not what the code now does.\n\n"))
       (when (has? :declined)
         (str "An entry marked ARGUED wrote no edit. The fixer read what it was\n"
              "handed, changed nothing, and said why, so the code you are reading is\n"
              "what that round read. Its account is where the fixer looked and why it\n"
              "stopped — evidence to check against the code, not a ruling on it.\n\n"))
       (when above?
         (str "An entry marked ABOVE is a repair for something reported from THIS\n"
              "layer that landed on a HIGHER one. You read this layer at its own\n"
              "head, beneath that repair, so the defect is still in the range below\n"
              "— and gone in the merged tree. Its commit is in the branch, not in\n"
              "your range; read it there if you need to see what it changed.\n\n"))
       (when (some :answer (mapcat :findings prior-fixes))
         (str "A finding marked NOT REPAIRED under a landed entry was answered by its\n"
              "fixer instead: absent or refuted (it says the defect is not there),\n"
              "partial or residual (it says part of the remedy is still owed),\n"
              "rerouted or disputed. The commit beside it is not its repair.\n\n"))
       (when (some :unverified (mapcat :findings prior-fixes))
         (str "A finding marked UNVERIFIED is one its fixer counts as repaired and\n"
              "ran nothing to check — killed first, or nothing could be run. Nobody\n"
              "has checked it: read its lines and decide. Still true is a finding,\n"
              "reported at the lines where you saw it.\n\n"))
       (->> prior-fixes
            (map (fn [{:keys [outcome round commit findings account conflicted layer above]}]
                   (str "- round " round
                        (case outcome
                          :refused  (str ", REFUSED"
                                         (when (seq conflicted)
                                           (str " — it conflicted " (str/join ", " conflicted))))
                          :declined ", ARGUED — no edit was written"
                          (cond
                            above  (str ", ABOVE — landed on " layer
                                        (when commit (str " at " commit)))
                            commit (str ", landed " commit)))
                        (when (seq findings) " — handed:") "\n"
                        (apply str (map handed-line findings))
                        (when-not (str/blank? (str account))
                          (str (case outcome
                                 :refused  "  the fixer said of the edit that was put back: "
                                 :declined "  the fixer's argument for changing nothing: "
                                 "  the fixer says: ")
                               (account-excerpt account (count findings))
                               "\n")))))
            (str/join "\n"))
       "\n"
       "A finding here that is STILL TRUE is the most valuable thing you can\n"
       "return: say which one, and what you saw that the repair did not reach. A\n"
       "SWEEP was told to fix its instance and then audit for the rest, so a\n"
       "sibling it missed is at these same lines and is yours to find.\n"
       (when (has? :refused)
         (str "Under a REFUSED repair they are all still true, and nothing else in\n"
              "this run knows it.\n"))
       (when (has? :declined)
         (str "Under an ARGUED one nothing moved either: whether they are still true\n"
              "is what the fixer's argument claims to settle, and you are reading the\n"
              "code it is about — a finding it argued away that still stands is yours\n"
              "to report, with what the argument missed.\n"))
       (when above?
         (str "Under an ABOVE one, still true here is expected and is NOT a finding:\n"
              "reporting it again re-opens a defect the stack has already closed.\n"
              "What is yours is anything at those lines the repair does not reach.\n"))
       "\n"))))

(defn ^{:malli/schema [:=> [:cat :any] [:maybe :string]]}
  standing-needs-block
  "The item an earlier run's design verdict left outstanding, put to the one
   reader that can turn it into work, and the set-asides that verdict dismissed.
   The outstanding rows include that run's parks a person has answered since —
   `stages/standing-needs` says why one channel carries both.

   A verdict is written after the loop has returned, so it has no reader inside a
   run at all: it names a defect at a file and a line, and the next run's
   reviewers — the only agents that read code against a range — have never been
   told it exists. One item was named by two consecutive verdicts of the same
   branch, in the same words, each time as still unraised.

   Put as a QUESTION about the range rather than as an item to report. The
   verdict read a different tree than the one below, so whether it is still true
   is exactly what this reviewer is being asked; a reviewer that reports it back
   unverified has laundered an old claim into a fresh finding, and the round
   after it inherits a defect nobody looked at. Out of range is the commonest
   answer and it is a silence, not a miss — the item may live in code this layer
   never touches.

   Stated as one round's judgment with its verdict, not as a standing truth, for
   the reason `prior-fixes-block` states an account as a claim: a reviewer told
   something authoritative stops reading the diff."
  [{:keys [round verdict needs dismissed]}]
  (when (or needs (seq dismissed))
    (str
     (when needs
       (str
        "AN EARLIER RUN'S DESIGN VERDICT LEFT THIS OUTSTANDING.\n\n"
        "After round " round " of an earlier run the design was judged "
        (name verdict) ", and\n"
        "this was left open:\n\n"
        needs "\n\n"
        "That judgment read a different tree than the one below, so whether it is\n"
        "still true is a question, not a fact. Check it against the range:\n"
        "- Still true, and inside what you are reviewing: report it as a finding\n"
        "  like any other, at the lines you found it. That is the only way it\n"
        "  becomes work — nothing downstream of a verdict can act on one.\n"
        "- Already answered by the code, or outside this range: say nothing. Do\n"
        "  NOT report it back on the strength of this text; a finding nobody\n"
        "  verified costs the next round exactly what a real one does.\n\n"))
     (when (seq dismissed)
       (str
        "AN EARLIER RUN'S DESIGN VERDICT DISMISSED THESE, which a reviewer had set aside:\n"
        (str/join "\n" (map #(str "- " (:observation %) "\n  dismissed: " (:evidence %)) dismissed))
        "\n\nRaising one as a finding disagrees with a recorded call: do it only where\n"
        "the code shows what that evidence missed, and say what it missed.\n\n")))))

(defn ^{:malli/schema [:=> [:cat :any] [:maybe :string]]}
  prior-open-block
  "What an earlier RUN left owed against this exact layer, put to the reviewer
   of the code that holds it.

   The half of the between-run channel that carries obligations. Its sibling
   `prior-fixes-block` carries what a fixer already did to this layer WITHIN a
   run, and the workstream cache carries what a warden SETTLED — a store of
   answers, keyed on a patch hash that a repair moves. Nothing carried what was
   still owed, so a finding ruled `fix` and never repaired reached the next run
   through no channel at all: its file's reviewer started blank, found nothing,
   and the run published that the branch was clean.

   Stated as a previous run's ruling and put as a question, exactly as
   `standing-needs-block` is and for the same reason. That run read a different
   tree — a repair may have landed since, the lines may have moved — so whether
   the defect is there is what this reviewer is being asked. A reviewer that
   copies it back unverified launders a stale claim into a fresh finding, and
   the round after inherits a defect nobody looked at.

   Reporting it back when it IS still there is what turns it into work: a
   finding is the only currency a fixer can be handed, and this list is the one
   thing in the run that knows the defect was ever ruled on.

   Each is asked for an answer BY ID in `prior_open`, and the reviewer is told
   that silence answers nothing. It used to be told the opposite — say nothing
   when it is repaired — while the loop read that silence as still owed, so a
   reviewer that wrote `the previously owed issues appear repaired` in prose
   ended the run `:unresolved` and carried the rows to the next one. A
   `repaired` answer with its evidence settles the row; see
   `stages/reviewer-answers`."
  [prior-open]
  (when (seq prior-open)
    (str
     "AN EARLIER RUN LEFT THESE OWED AGAINST THIS LAYER, AND NO REPAIR IS\n"
     "RECORDED FOR THEM.\n\n"
     (->> prior-open
          (map (fn [{:keys [id title where disposition because handed attempts]}]
                 (str "- " id "  " title
                      (when where (str "  (" where ")"))
                      (when disposition (str "\n  ruled " (name disposition)))
                      (when (and attempts (pos? attempts))
                        (str ", " attempts (if (= 1 attempts) " repair" " repairs")
                             " landed for it"))
                      (when handed
                        (str "\n  a repair for it was landed and no reviewer has read it since"))
                      (when-not (str/blank? (str because))
                        (str "\n  the warden said: " because)))))
          (str/join "\n"))
     "\n\n"
     "That run read a different tree than the one below, so whether each is\n"
     "still true is a question, not a fact. Check it against the range, and\n"
     "answer EVERY id above in `prior_open`:\n"
     "- Still true: `still_present`, AND report it as a finding like any\n"
     "  other, at the lines you found it. The finding is what becomes work.\n"
     "- Repaired: `repaired`, with `evidence` naming the file and lines you\n"
     "  read that show it gone. Do NOT report it as a finding.\n"
     "- Outside what you are reviewing: leave it out of `prior_open`.\n"
     "An id you leave out is read as still owed — silence is not an answer,\n"
     "and neither is `repaired` without evidence.\n\n")))

(defn ^{:malli/schema [:=> [:cat :any :any] [:maybe :string]]}
  ruled-against-block
  "What is already decided about this layer, and what the layers above it
   claim — see `nido.review.stages/with-rulings-against` for where each comes
   from.

   Put as settled rather than as a question, which is the difference from
   `prior-open-block`: these are not owed. A ruling is re-opened only by
   evidence it did not have, so that is the one ground on which the reviewer
   may raise one again."
  [ruled above]
  (str
   (when (seq ruled)
     (str
      "ALREADY RULED AGAINST THIS LAYER — settled by the loop, or put to a person.\n"
      (->> ruled
           (map (fn [{:keys [id title disposition authority because layer of]}]
                  (str "- " id "  " title
                       (when disposition
                         (str "\n  " (name disposition)
                              (when authority (str " (" authority ")"))
                              (when layer (str " at " layer ", beneath this layer"))))
                       (when-not (str/blank? (str because))
                         (str ": " because))
                       (when (and layer (not (str/blank? (str of))))
                         (str "\n  of the claim: " (str/replace (str/trim (str of)) #"\s+" " "))))))
           (str/join "\n"))
      "\n\n"
      "Do NOT report any of these again. A `deviation` says this layer's tip\n"
      "holds the defect and a layer above remedies it; a `park` is a question\n"
      "already put to a person, which a finding cannot answer. Raise one again\n"
      "only with evidence its ruling did not have, and say what that is.\n"
      (when (some :layer ruled)
        (str "A deviation ruled beneath this layer is code this layer's tip\n"
             "contains, kept as it is: do not report its claim again at another\n"
             "site, here or in the code beneath.\n"))
      "\n"))
   (when (seq above)
     (str
      "THE LAYERS ABOVE THIS ONE, AND WHAT EACH CLAIMS\n"
      (->> above
           (map (fn [{:keys [label claim]}]
                  (str "- " label ": " (str/replace (str/trim (str claim)) #"\s+" " "))))
           (str/join "\n"))
      "\n\n"
      "You are reviewing an INTERMEDIATE layer. A defect at this layer's tip\n"
      "that one of these claims closes is a broken intermediate the cut chose,\n"
      "not a defect of the change: report it only if you can see that the\n"
      "claim above does not close it.\n\n"))))

(def disposition-vocabulary
  "What may become of a finding. One entry per destination: the word the warden
   answers with, what it means, and the extra field it may not omit.

   Data rather than prose because the vocabulary has two halves that have to
   agree — what the warden is TOLD a disposition means, published here into its
   prompt, and what the code ACCEPTS as one, read off this same list by
   `nido.review.stages`. Kept apart, they drift: a word can be offered to the
   warden that no consumer recognises, or accepted by a consumer that the warden
   is never told to use, and neither shows up as a failure. Same arrangement, and
   for the same reason, as `composition-kinds` and the schema codex builds from
   it.

   `:requires` is the field a disposition is not a decision without, and
   `nido.review.stages` enforces it: a ruling that omits the field is not a
   decision and is read as `fix`. A close with no authority and a deviation with
   no claim are shrugs, and a shrug is how a review quietly stops reviewing.

   `:one-of` closes the field further, where the answers are enumerable. An
   authority is one of six named grounds; a deviation's claim and a decline's
   reason are prose and have no such list. It is here rather than beside the
   parser for the same reason the words are: a set of grounds the warden is
   offered and the parser refuses is a destination that silently becomes `fix`.

   `:and-requires` names, per value of that field, a further field the value is
   not a ground without, and is enforced the same way. `duplicate` is the one
   authority whose meaning is another finding, so it has to say which: the close
   settles the finding but not its defect, and `nido.review.stages` holds a
   duplicate open for as long as the finding it names is. With nothing named
   there is nothing to hold it by, and the close settles unconditionally.
   `absent-at-head` rests on what someone else read, so its `because` has to
   cite that reading.

   `:settles?` marks a disposition that ENDS a finding: it was decided, nobody
   owes anything further, and a later round re-raising it has found nothing new.
   It is what convergence, the carried answers and the run's remainder all read,
   so they cannot disagree about whether a finding is still open.

   `:kept?` splits the settled ones by what the decision left behind. A `:closed`
   finding is not this branch's — a duplicate, out of scope, already filed, or
   simply wrong — and once it is decided there is nothing to carry. A `:declined`
   or a `:deviation` is TRUE of the branch and stays true: the decision was to
   live with it. Neither is owed to anyone, so neither is open; but a record that
   drops the second kind has quietly deleted a defect a human agreed to ship."
  [{:disposition :fix
    ;; Deliberately does not name owner_layer. On an unlayered branch that field
    ;; is not in the shape at all, and a vocabulary entry that references it
    ;; would reintroduce the very prompt the flat case exists to suppress. Where
    ;; there ARE layers, the PER FINDING block says which one the fixer gets.
    :means "a real defect. It will be handed to a fixer."}
   {:disposition :closed
    :settles? true
    :requires :authority
    :one-of ["duplicate" "out-of-scope" "design" "spun-out" "false-positive"
             "absent-at-head"]
    :and-requires {"duplicate" :duplicate_of
                   "absent-at-head" :because}
    :means (str "no fix, AND you name the authority — duplicate (of another id\n"
                "  in this round, which you put in `duplicate_of`; it stays open\n"
                "  for as long as that one does), out-of-scope (a layer's Out of\n"
                "  scope names it), design (the record puts it behind a boundary),\n"
                "  spun-out (it is already filed as a ref), false-positive (the\n"
                "  reviewer is wrong; say what they missed), absent-at-head (only\n"
                "  for an earlier row no reviewer raised this round: the defect\n"
                "  is gone; cite in `because` where that was read).")}
   {:disposition :deviation
    :settles? true
    :kept? true
    :requires :of
    :means (str "the finding shows a layer's stated CLAIM is not true, and it is\n"
                "  not something to fix — the claim was overstated. Put the claim\n"
                "  in `of`. The claim is NOT edited: it is what we intended, and\n"
                "  the deviation is what actually happened. Both are kept.")}
   {:disposition :declined
    :settles? true
    :kept? true
    :requires :because
    :means (str "the finding is TRUE and we are not acting on it. Not a\n"
                "  duplicate, not out of scope, not wrong — a real defect this\n"
                "  branch is choosing to leave. Say why in `because`, in one\n"
                "  sentence a reader who disagrees could argue with. A decline\n"
                "  without a reason is indistinguishable from an oversight, and\n"
                "  the next round has no way to tell it was ever decided.")}
   {:disposition :recut
    :means (str "the remedy is the SHAPE of the stack rather than a line in it,\n"
                "  and the loop can perform it. Its `kind` is one of the kinds\n"
                "  listed under RECUT below, and its `across` names the layers it\n"
                "  spans. The loop will move or merge them and let the next round\n"
                "  judge the result. Do NOT send one of these to a fixer: a patch\n"
                "  on one side of a bad cut makes that cut permanent and lets\n"
                "  the round converge reporting success.")}
   {:disposition :park
    :means (str "no fix, and nothing above fits: this is a decision rather than\n"
                "  a repair, and it is for the human. Three grounds, and only\n"
                "  three.\n"
                "  (a) The finding contradicts a named invariant of the design.\n"
                "  (b) RECURRENCE: this defect is back — you set `same_as` on it\n"
                "  — after " (repairs-phrase loop/repair-budget) " landed in earlier rounds:\n"
                "  its row under ALREADY RAISED reads `repaired " loop/repair-budget "×` or\n"
                "  more, or a LEFT OWED row's `attempts` with this run's repairs\n"
                "  reaches it. A further attempt at something that many fixes did\n"
                "  not settle is not a repair the loop knows how to make. Below\n"
                "  that count a defect that came back is `fix` again, with the\n"
                "  reason the last repair missed it in `because`. A partial or\n"
                "  residual hand-off is not a landed repair and is not counted.\n"
                "  (c) NO MOVE: it is a composition finding — it carries a\n"
                "  `kind` — whose answer is where a boundary belongs rather than\n"
                "  a line to change, and no move under RECUT below is the move\n"
                "  it wants. The boundary question is what gets parked. The\n"
                "  ADVISORY kinds are the exception and are `declined`, for the\n"
                "  reason given there.\n"
                "  Grounds (b) and (c) do NOT need a design record: one is a\n"
                "  fact about this run's own history and the other about the\n"
                "  finding in front of you, and you are holding both.\n"
                "  Otherwise: a defect whose remedy is a move RECUT lists is\n"
                "  `recut`, and one that is true and not worth doing is\n"
                "  `declined`.")}])

(defn- values-for
  "The values a required field may take, in the order the vocabulary declares
   them, or nil where the field is prose.

   Two blocks of the warden prompt name the authorities and `stages` refuses a
   close outside them, so all three come off the one entry: an authority the
   warden is invited to give and the parser rejects is a close that silently
   becomes a fix."
  [field]
  (some #(when (= field (:requires %)) (:one-of %)) disposition-vocabulary))

;; Read by disposition-block, which is rendered long after load. Declared rather
;; than moved so the kinds taxonomy stays beside the reviewer prompt it teaches.
(declare composition-kinds)

(defn- kinds-asking [asks] (filter #(= asks (:asks %)) composition-kinds))

(defn- kinds-costing [c] (filter #(= c (:costs %)) composition-kinds))

(defn- cut-routing-block
  "What may be done about a composition finding, derived from the taxonomy rather
   than written out beside it.

   Three destinations, and `:costs` is what picks them. A `:packaging` kind is
   ADVISORY: the collapse erases its defect and the only remedy is rearranging
   layers, so a fixer, a reshape and a park all spend a round on something that
   will not exist by the time the branch lands. It is reported and ruled
   `declined`, which settles it, keeps it, and puts it in front of a human.

   `:remedy` still selects what the reshape stage can perform, but it no longer
   selects on its own: a kind with a remedy AND `:packaging` is advisory, because
   being able to make a move is not a reason to make one. That leaves one kind
   the loop still recuts.

   Of the cut kinds with no move, `:costs` splits the rest. A `:merged-tree` one
   is a defect that lands, and when it is code a fixer on the layer owning the
   file can repair it; ruled no-fix by kind, such a defect stands round after
   round with nobody to reach. A `:false-premise` one stays no-fix: a minimal
   edit to one side of a falsified claim makes the cut permanent.

   Hardcoding kind names here is what an earlier version did, and it sent
   `claim-falsified` to fixers whose minimal edit on one side of a cut made the
   cut permanent while the round reported success."
  []
  (let [advisory (kinds-costing :packaging)
        recut    (filter #(and (:remedy %) (not= :packaging (:costs %))) composition-kinds)
        unmoved  (remove :remedy (remove #(= :packaging (:costs %)) (kinds-asking :cut)))
        placeable (filter #(= :merged-tree (:costs %)) unmoved)
        no-fix   (remove #(= :merged-tree (:costs %)) unmoved)]
    (str "ADVISORY — kinds whose defect the collapse erases and whose only remedy\n"
         "is rearranging layers. Report them; rule them `declined` with your\n"
         "reason. NEVER `fix`, `recut` or `park` one. The stack is collapsed into\n"
         "one commit before it lands, so no layer boundary is ever a merge\n"
         "boundary and no layer survives — re-cutting to improve one buys nothing\n"
         "that outlives this review, and by the time you can report it the\n"
         "attention it would have saved is already spent:\n"
         (->> advisory (map #(str "- " (:kind %) "\n")) (apply str))
         "\n"
         "RECUT — a defect that reaches the merged tree and that the loop can act\n"
         "on mechanically. Use `recut` for these:\n"
         (->> recut
              (map #(str "- " (:kind %) " → " (name (:remedy %)) "\n"))
              (apply str))
         "The loop performs the move shown, and only where the finding's own\n"
         "`remedy` field is that same move. One asking for anything else — a\n"
         "split, or a repair that is not a move of the layers at all — is\n"
         "refused and becomes a park. Rule it `recut` all the same: that refusal\n"
         "is where the finding gets its answer, and the alternative is the loop\n"
         "performing a move the finding's own author ruled out.\n"
         "\n"
         "NOT A FIXER'S WORK — kinds that ask where a boundary belongs and name\n"
         "no move the loop can make. These are decisions: `park` them, or\n"
         "`deviation` them against the claim they contradict. Handing one to a\n"
         "fixer asks for a minimal edit to a question about shape, and what comes\n"
         "back makes the cut harder to see, not gone:\n"
         (->> no-fix (map #(str "- " (:kind %) "\n")) (apply str))
         "\n"
         "FIX WHERE PLACEABLE — kinds whose defect is in what lands and that name\n"
         "no move. When what fell through is code with a defect in it, rule it\n"
         "`fix` on the highest layer that may edit the file, provided that layer\n"
         "can place the remedy — the kind is how the defect was found, not a\n"
         "reason to leave it in the merged tree. Only when what fell through is a\n"
         "question of where a boundary belongs is it a decision, to `park` or\n"
         "`deviation` as above:\n"
         (->> placeable (map #(str "- " (:kind %) "\n")) (apply str))
         "\n")))

(defn- disposition-block
  "The vocabulary rendered for the warden, plus the rule that binds it.

   The count comes off the list rather than being written out: a destination
   added without the sentence following it would tell the warden that every
   finding gets one of four while offering it five."
  []
  (str "Then exactly one disposition:\n"
       (->> disposition-vocabulary
            (map (fn [{:keys [disposition means]}]
                   (str "- " (name disposition) ": " means "\n")))
            (apply str))
       "\n"
       "**Nothing is dropped.** Every finding gets one of those "
       (count disposition-vocabulary) ", and\n"
       (->> disposition-vocabulary
            (filter :requires)
            (map #(name (:disposition %)))
            (clojure.string/join " and "))
       " each require their extra field. A `closed` with no authority, or\n"
       "a `deviation` with no claim in `of`, is not a decision — it is a shrug,\n"
       "and it is how a review quietly stops reviewing. So the loop does not\n"
       "take one: a ruling that omits its field, or closes on an authority\n"
       "outside\n"
       "  " (clojure.string/join ", " (values-for :authority)) "\n"
       (->> disposition-vocabulary
            (mapcat (comp seq :and-requires))
            (map (fn [[v field]]
                   (str "or closes as `" v "` without its `" (name field) "`,\n")))
            (apply str))
       "is read as `fix` and handed to a fixer. If you cannot name the field,\n"
       "the answer is `fix` — say so yourself, and put your reasoning in\n"
       "`because`, where the fixer reads it.\n\n"
       (cut-routing-block)))

(def composition-kinds
  "The kinds of defect that exist ONLY in the composition of layers, each paired
   with the check that finds it.

   `:asks` is which of the pass's two questions the kind answers — :cut, whether
   the change was decomposed into the right pieces, or :wiring, whether those
   pieces hold together. The primer groups them by it, because that is the first
   thing a reviewer has to settle about a defect it has found and the two lead
   somewhere different: a cut defect is usually not fixable in place at all.

:costs is what the defect costs if nobody acts, and it is the field two rules
   read. `:merged-tree` — the defect is in what lands, so it outlives everything
   here. `:false-premise` — the collapse erases the defect itself, but a reviewer
   accepted something on a claim that was untrue, and the repair is a change to
   the code. `:packaging` — the collapse erases it AND the only remedy is
   rearranging layers, so acting on it buys nothing that survives the landing.

   The two rules stay separate because they ask different things. ROUTING asks
   what could be done: a `:packaging` kind is advisory and may not be handed to a
   fixer or a reshape. The stale-park halt asks whether the branch is really
   waiting on the answer, and only `:merged-tree` still stops a run. Read as one
   field-test they are wrong in both directions — `broken-intermediate` is erased
   by the collapse and is still ruled `fix` 8 times in 30, because completing a
   layer is a code change.

   A closed set, deliberately. This pass's whole difficulty is that its findings
   are easy to confuse with ordinary ones, and a kind a reviewer has to name is a
   kind it cannot drift into: there is no bucket here for a vague unease about
   the stack. `nido.review.pass/composition-schema` builds its `kind` enum from
   this same list — a taxonomy the prompt teaches but the schema will not accept
   is not a soft mismatch, it is a 400 on every round."
  [{:kind "broken-intermediate" :asks :wiring :costs :false-premise
    :what (str "the stack does not hold at some layer's own tip. A layer leaves\n"
               "  the tree referring to something only a LATER layer supplies, or\n"
               "  breaks a contract a later layer restores. Every layer is\n"
               "  individually defensible and the stack still cannot land one PR\n"
               "  at a time.")
    :how  (str "for each layer bottom→top, take what its diff REMOVED or renamed\n"
               "  and search the tree AT THAT LAYER'S OWN REV for anything still\n"
               "  referring to it. This is the wiring question at its most\n"
               "  concrete, and the layer tips are the only place to answer it.")}
   {:kind "claim-falsified" :asks :cut :costs :false-premise
    :what (str "a layer's stated claim is contradicted by a layer above it. The\n"
               "  common form: a layer claims `mechanical`, or no behaviour\n"
               "  change, and a layer above quietly compensates for behaviour\n"
               "  that did change.")
    :how  (str "read each layer's claims, then read the layers above it for code\n"
               "  that only makes sense if that claim is false. Name the claim.")}
   {:kind "duplicated-across-layers" :asks :cut :remedy :fold :costs :merged-tree
    :what (str "two layers independently introduce the same thing — a helper, a\n"
               "  guard, a migration step — because bounded review guaranteed\n"
               "  neither could see the other.")
    :how  (str "for each thing a layer ADDS, look through the other layers for a\n"
               "  near-twin. The names will differ; the shape will not.")}
   {:kind "order-dependence" :asks :wiring :remedy :reorder :costs :packaging
    :what (str "a layer depends on something a layer ABOVE it establishes, so the\n"
               "  stack is in the wrong order. Distinct from broken-intermediate:\n"
               "  there the repair is to complete a layer, here it is to move one.")
    :how  (str "when a layer reaches for something it did not bring, find which\n"
               "  layer supplies it and check whether that layer sits above.")}
   {:kind "orphaned-by-scope" :asks :cut :costs :merged-tree
    :what (str "something in this branch that EVERY layer's `out of scope` pushed\n"
               "  away, so no reviewer ever held it and nothing ever ruled on\n"
               "  it. You are the only pass that can see this hole, because you\n"
               "  are the only one that reads all the exclusions at once.")
    :how  (str "read the `out of scope` lines above as one set, and ask what in\n"
               "  the branch falls through all of them.")}
   {:kind "misplaced-cut" :asks :cut :remedy :fold :costs :packaging
    :what (str "the cut itself is wrong: a boundary that is not a level. One\n"
               "  abstraction split so the layer above is not written in what the\n"
               "  layer below provides, or a boundary running through the middle\n"
               "  of one thing. **Report the cut, not a patch.** Saying where the\n"
               "  cut should have been is worth more than repairing either side,\n"
               "  and a fix applied to one side makes the wrong cut permanent.")
    :how  (str "ask what the lower layer provides that the upper one uses by\n"
               "  interface. When the answer is nothing, and the boundary is not\n"
               "  a removal on top, a refactor below a change or a mechanical\n"
               "  sweep, this is the kind. You have often found it already when a\n"
               "  defect has no good owner: placing it on either layer feels\n"
               "  arbitrary because the cut is telling you about itself — say so\n"
               "  instead of choosing.")}
   {:kind "aggregate" :asks :wiring :costs :merged-tree
    :what (str "each layer's contribution is defensible alone and their sum is\n"
               "  not: a cost, a lock, a query, an allocation added once per\n"
               "  layer.")
    :how  (str "count the added instances of anything that has to stay rare\n"
               "  ACROSS layers rather than within one.")}])

(def remedy-vocabulary
  "What a composition finding answers when asked which shape change it needs.

   The reshape stage checks it against the move the finding's KIND routes to and
   refuses where the two differ, because a kind names a class of defect and not
   the move one instance of it wants. Two findings can both be
   `duplicated-across-layers` and one of them be resolvable only by splitting a
   layer — a move the loop does not have. With only the kind to read, that
   finding is folded, and a fold is exactly what its own body ruled out; named
   here, it is refused and put to a human instead.

   `split` is a value of its own because it is the remedy a cut defect most
   often has and the one the loop most conspicuously lacks: nothing here ADDS a
   boundary. `other` takes everything else, including a defect whose repair is a
   change to the code rather than to the layers — which most of
   `composition-kinds` is.

   `move` — squashing one file's changes down between two layers that both
   survive — is deliberately not offered, and `nido.review.stages/reshape-plan`
   is why. No kind routes to it: it is how that stage narrows a fold whose span
   it cannot take whole, which is a decision about carrying out a remedy rather
   than a remedy to ask for. Offered here it would split the honest answer on
   such a finding in two, and the half that named the narrowing would be refused
   as disagreeing with its kind."
  [{:remedy "fold"
    :means "collapse the layers this spans into one, losing every boundary between them"}
   {:remedy "reorder"
    :means "put the upper layer below the lower one; both survive"}
   {:remedy "split"
    :means "divide a layer in two — no move here adds a boundary"}
   {:remedy "other"
    :means (str "anything else, including a repair that changes the code rather "
                "than the layers")}])

(def ^:private asks-heading
  {:cut    "THE CUT — are these the right pieces?"
   :wiring "THE WIRING — do the pieces hold together?"})

(defn- kinds-block
  [asks]
  (->> composition-kinds
       (filter #(= asks (:asks %)))
       (map (fn [{:keys [kind what how]}]
              (str "- " kind "\n"
                   "  " what "\n"
                   "  HOW TO LOOK: " how "\n")))
       (str/join "\n")
       (str (asks-heading asks) "\n\n")))

(defn- file-list
  "A layer's files on one line, capped at twelve with a count of the rest. A
   file a finding cites is listed whole beside it — see `cited-block`.

   Every block that names a layer's files is a MAP: the reader has to recognise
   a path it is already holding, not inventory the layer. One sweeping layer
   with two hundred files would otherwise push every other layer's row, and the
   instructions under them, out of the reader's reach."
  [files]
  (let [shown 12]
    (str (str/join ", " (take shown files))
         (when (> (count files) shown)
           (str " … +" (- (count files) shown) " more")))))

(defn- composition-layer-rows
  "The stack rendered for the composition pass: each layer with the range it
   contributes, the rev of the tree it leaves behind, and what it declared.

   Unlike `toc-block` this hands over REVISIONS, and that is the whole
   difference between the two. The warden is given the map precisely so it
   cannot re-derive the other layers; the composition pass is given the
   coordinates precisely so it can, because the states between layers are the
   only thing it is here to look at."
  [layers]
  (->> layers
       (map-indexed
        (fn [i {:keys [label from tip claim out-of-scope files]}]
          (str (inc i) ". " label "\n"
               "   its own diff:  --from " from " --to " tip "\n"
               "   its tree:      -r " tip "\n"
               (when-not (str/blank? (str claim))
                 (str "   claims:        " claim "\n"))
               (when-not (str/blank? (str out-of-scope))
                 (str "   out of scope:  " out-of-scope "\n"))
               (when (seq files)
                 (str "   touches:       " (file-list files) "\n")))))
       (str/join "\n")))

(defn ^{:malli/schema [:=> [:cat :map] :string]}
  composition-block
  "The primer for the pass that reviews the stack as a COMPOSITION rather than as
   one wide diff.

   Without it that pass is byte-for-byte the flat-branch reviewer, pointed at
   `base..@` and never told a stack exists — so it re-derives every layer, and
   the findings that are actually its own arrive indistinguishable from the ones
   the layer reviewers already hold. The pass's power was never the wider range:
   it is the only reader in the loop that can reach the INTERMEDIATE revisions,
   and this block is what hands them over.

   nil below two layers, which is not a degradation — there is no composition to
   review, the whole-stack target is the branch review, and it should be primed
   as one."
  [{:keys [layers already-reported]}]
  (when (> (count layers) 1)
    (str
     "THIS IS THE COMPOSITION PASS OVER A STACKED CHANGE. Where it narrows the\n"
     "instructions above, it wins.\n\n"
     "Every layer of this stack has ALREADY been reviewed on its own, by a\n"
     "reviewer holding only that layer's diff, and one warden with a view\n"
     "across layers will rule on what came back. Those findings exist. Producing\n"
     "them again is not harmless redundancy — it is the exact cost this layering\n"
     "was built to avoid, and it gets paid twice: once by you, once by whoever\n"
     "has to read two copies of the same thing and work out they are one.\n\n"
     "Your subject is not the code. It is the CUT and the WIRING — whether this\n"
     "change was decomposed into the right pieces, and whether those pieces hold\n"
     "together. Two questions, and every finding you return answers one of them:\n\n"
     "  THE CUT — are these the right pieces? Each boundary where the\n"
     "  vocabulary changes — the layer above written in what the layer below\n"
     "  provides — nothing built twice because two layers could not see each\n"
     "  other, nothing falling through the gap between what they all excluded,\n"
     "  each layer's stated claim actually true of what it contains.\n\n"
     "  THE WIRING — do the pieces hold together? Each one has to stand up where\n"
     "  it sits, given only what the layers below it actually supply, and what\n"
     "  they add up to has to be defensible too.\n\n"
     "Nobody else in this loop is asked either question. A layer reviewer was\n"
     "handed a piece and asked whether the piece is correct; it cannot see the\n"
     "cut it was handed, let alone judge it. And a reviewer of the finished\n"
     "branch sees only where the stack ENDS UP — one tree, with the cuts gone.\n"
     "Your range spans the whole branch so that you can see the cuts, not so\n"
     "that you can review it flat.\n\n"
     "THE STACK, BOTTOM TO TOP:\n\n"
     (composition-layer-rows layers)
     "\n"
     "A layer's rev is the tree AS THAT LAYER LEAVES IT — exactly what that\n"
     "layer's PR would merge on its own, with nothing above it. That is how the\n"
     "wiring question gets answered rather than guessed: you can go and look at\n"
     "each piece standing on its own, which is the state every reviewer before\n"
     "you was structurally unable to see.\n\n"
     "  the tree as of a layer:\n"
     "    jj --ignore-working-copy file show -r <that layer's rev> -- <path>\n"
     "  one layer's own diff:\n"
     "    the --from/--to pair given for it above\n\n"
     "Never `cat`: the working copy sits above every layer, so it shows you a\n"
     "state no single layer produces.\n\n"
     "WHAT IS YOURS, AND WHAT IS NOT\n\n"
     "One sentence decides it: **if you can state the defect without naming two\n"
     "layers, it is not yours.**\n\n"
     "\"`x` can be nil here\" is a layer's own finding, and that layer's reviewer\n"
     "has it. \"`x` can be nil here because layer 1 stopped guaranteeing it and\n"
     "layer 3 never noticed\" is yours — and you must be able to show BOTH\n"
     "halves out of the diffs, not assume the second. If the second half is not\n"
     "there, you are holding an ordinary defect.\n\n"
     "A layer's `out of scope` binds you too wherever it names something that\n"
     "layer deliberately left to another. What it does not cover is the case\n"
     "where EVERY layer pushed the same thing away — that one is yours, below.\n\n"     "MODULE BOUNDARIES ARE NOT YOUR SUBJECT. Whether a module boundary sits in\n"
     "the right place — whether the lock protocol belongs with the schema or the\n"
     "API, whether two things that hide one decision are one module — is judged\n"
     "BEFORE any code exists, by the design round's decomposition check — the\n"
     "stratified check, or decomposable for a design from before strata — which\n"
     "reads the area's surveyed modules. You have neither that survey nor that\n"
     "question. A finding of yours phrased as `X belongs in a Y layer` is almost\n"
     "always this mistake wearing a layer's clothes, and what happens to it is\n"
     "that a human parks it and nobody acts. If you believe a module boundary is\n"
     "wrong, that belongs to the ordinary review of the layer containing it —\n"
     "not here.\n\n"
     "WHAT EARNS A FINDING HERE. Your value is not that your range is wider. It\n"
     "is that you are the only reader who can reach the INTERMEDIATE revisions\n"
     "and read every layer at once, so report what nobody else could have seen:\n"
     "the same thing built twice because bounded review guaranteed neither layer\n"
     "saw the other, work every layer's `out of scope` pushed away so no\n"
     "reviewer ever held it, a cost that has to stay rare added once per layer,\n"
     "a layer that will not stand up at its own tip. Measured across 202 runs of\n"
     "this pass, two thirds of what it reported was something another reader\n"
     "already had or nobody could act on. Coming back empty is the common\n"
     "correct answer.\n\n"
     (when (seq already-reported)
       ;; The pass runs fresh every round and is the only reader that can see
       ;; across layers. Told nothing about its own earlier output, it has no way
       ;; to notice it is returning the same cut a third time rather than
       ;; looking further — so a round costs a full pass and produces a repeat.
       (str "WHAT YOU ALREADY REPORTED IN THIS RUN\n\n"
            "These came from THIS pass in earlier rounds. They are on the record\n"
            "and a warden has already ruled on them. Reporting one again buys the\n"
            "run nothing and costs it a round:\n\n"
            (->> already-reported
                 (map (fn [f]
                        (str "- round " (:round f) ": " (:title f)
                             (when-let [k (:kind f)] (str "  [" k "]"))
                             "\n")))
                 (apply str))
            "\n"
            "If one of these is genuinely unresolved, say so plainly and say what\n"
            "is different now — do not restate it as though it were new. If they\n"
            "are all settled, spend this round somewhere you have not looked.\n\n"))
     "THE KINDS OF DEFECT THAT ARE YOURS\n\n"
     (kinds-block :cut)
     "\n"
     (kinds-block :wiring)
     "\n"
     "OUTPUT\n\n"
     "Report ONLY composition findings. Returning none is a good outcome and a\n"
     "real one: a well-cut stack has no defect in its composition, and this pass\n"
     "says so by coming back empty. Do not pad it with what the layer reviews\n"
     "already hold.\n\n"
     "- `kind` is one of the values above.\n"
     "- `remedy` is the shape change THIS defect needs — answer for the defect\n"
     "  in front of you, not for its kind:\n"
     (->> remedy-vocabulary
          (map #(str "    " (:remedy %) " — " (:means %) "\n"))
          (apply str))
     "  Where what you want is not a move the loop has, say so. A split or an\n"
     "  other is refused and put to a human, and that is the right outcome for\n"
     "  it. A fold named because it was the closest word available gets\n"
     "  performed, on layers your own body may have argued against merging.\n"
     "- `layers` names every layer the defect spans, by the label exactly as\n"
     "  written above, in stack order. Two or more, always. Filling it with one\n"
     "  is the test above telling you this finding belongs to that layer.\n"
     "- `code_location` points at the most representative site. For a\n"
     "  misplaced-cut finding that is where the cut runs through — not a line\n"
     "  to patch.\n"
     "- `body` must say what EACH named layer contributes to the defect. A body\n"
     "  that describes only the symptom cannot be acted on: the reader cannot\n"
     "  tell which layer to change, and being able to tell is the entire value\n"
     "  of this pass.\n\n")))

(defn ^{:malli/schema [:=> [:cat :string] :string]}
  manifest-block
  "The files a range-bounded review works from, and the mandate to open every
   one of them.

   The mandate belongs HERE, beside the list it is a mandate over, and not in
   `review_prompt.md` where it used to sit. That prompt is shared by every
   target, so \"you MUST actually pull each changed file's diff\" reached the
   composition pass too — as a MUST, over a manifest of every file in the
   branch, against the thousand words of `composition-block` telling that pass
   its subject is the cut and not the code. A MUST beats a narrowing clause:
   measured across 212 composition-pass logs, 40% of that pass's `jj diff` calls
   swept the whole branch, which is the flat review it exists not to be."
  [manifest]
  (str "Changed files:\n" (str/trim (str manifest)) "\n\n"
       "You MUST actually pull each changed file's diff before concluding."))

(def composition-manifest-note
  "What the composition pass gets where a range-bounded review gets its
   manifest.

   Not a shorter list — no list. Every layer's files are already on its own row
   above, where each is attached to the layer that touches it; the union of them
   is the one view that cannot show a cut, because `<base>`..`<head>` spans
   every layer at once. Handing that union over and then asking for the cut is
   asking two different questions with one set of coordinates, and the flat one
   is the easier to answer."
  (str "There is no flat list of this branch's files, and no whole-branch diff
"
       "to sweep. Each layer's files are on its row above, attached to the layer
"
       "that touches them, and `<base>`..`<head>` spans every layer at once —
"
       "the one range in which no cut is visible. Work from the per-layer
"
       "`--from`/`--to` pairs and the layer trees.\n\n"
       "`<base>` and `<head>` are given below for the two things they are still
"
       "good for: the tree before any of this landed, and the tree the whole
"
       "stack leaves behind."))

(defn- stacked-change-block
  "Where this fixer is standing in the stack, and which files are not its own.

   Gated on the branch being LAYERED — `stack` is the table of contents, which
   is empty exactly when there are no layers — and not on the layer having
   declared anything. Those came apart on a four-layer stack whose layers
   carried no brief: the fix prompt opened straight at the findings list, so a
   fixer was addressed as though the branch were flat, and it edited a file the
   layer above it owns. A layer that claims nothing is still a layer.

   ABOVE and not below, because above is the direction that costs something. A
   fix lands by rewriting its own layer, so jj rebases every layer above onto
   the result, and a file two of them touch conflicts there — `run-fix-stage`
   answers that by restoring the operation, which takes the commit, the edits
   and everything else the fixer did this round with it. A layer BELOW is
   already in the tree this fixer stands on; editing what it touched costs
   nothing.

   The files are what make it actionable. A label alone cannot answer the
   question the fixer has in front of an edit — is this file somebody else's —
   which is the same judgement `toc-block` exists to let the warden make.

   A label the toc does not name gets the heading and nothing positional: the
   reshape stage can rewrite the layers between the review and the repair, and a
   stale row is worse than no row when the whole point of the row is which files
   belong to whom."
  [stack layer]
  (when (seq stack)
    (let [pos   (first (keep-indexed #(when (= (:label layer) (:label %2)) %1) stack))
          above (when pos (drop (inc pos) stack))]
      (str "YOU ARE FIXING ONE LAYER OF A STACKED CHANGE"
           (when (:label layer) (str " — " (:label layer)))
           ".\n"
           (when pos
             (str "It is layer " (inc pos) " of " (count stack) ", bottom to top.\n"))
           (when (seq (:files layer))
             (str "It touches: " (file-list (:files layer)) "\n"))
           (when-let [c (:claim layer)]
             (str "It claims: " c "\n"))
           (when-let [o (:out-of-scope layer)]
             (str "It declared OUT OF SCOPE: " o "\n"
                  "That is a prohibition. Do not fix those things here; another\n"
                  "layer owns them, and someone has already decided which.\n"))
           "\n"
           (cond
             (nil? pos) nil

             (empty? above)
             (str "Nothing sits above yours — you are the top layer, so no other\n"
                  "layer is rebased onto what you land.\n\n")

             :else
             (str "THE LAYERS ABOVE YOURS, and what each of them touches:\n"
                  (->> above
                       (map-indexed
                        (fn [i {:keys [label files]}]
                          (str "  " (+ pos i 2) ". " label
                               (when (seq files) (str " — " (file-list files)))
                               "\n")))
                       (apply str))
                  "\n"
                  "Your fix lands on your own layer and every layer above is then\n"
                  "rebased onto it, so a file listed there is NOT yours to edit —\n"
                  "even one your own layer touches too:\n"
                  "the rebase conflicts, and the whole attempt — every edit you\n"
                  "made this round, not just that one — is rolled back and lost.\n"
                  "If a finding cannot be resolved without touching one of those\n"
                  "files, do everything else and answer it `belongs-in` that file\n"
                  "(see WHAT YOU DID NOT FINISH below). That is what reaches the\n"
                  "layer that owns it — its fixer is launched this round with\n"
                  "your words; editing the file here reaches nobody. A finding\n"
                  "whose own file is listed there is never handed to you — it\n"
                  "goes to the highest layer touching that file.\n\n"))))))

(defn- flat-change-block
  "Which files are this fixer's own when the branch has no layers — the flat
   counterpart of `stacked-change-block`, rendered exactly where that one is not.

   Without it the only file list a flat fixer held was a finding's \"the repair
   is written in\", and it took that for its fence: one filed the very defect the
   next round reported as a SIBLING \"in a file I couldn't edit\", in a file the
   change touched. The sweep's rule that a sibling in a file you may edit is
   repaired, and one outside this change is named, cannot be applied by a
   reader never told what this change is.

   It says what is in the change, never what is out of it: a fixer reads
   \"outside this change\" as a fence on the ruled finding itself, whose repair
   may edit whatever it needs. Only a sibling outside the change is named
   instead of repaired, and the sweep rule says so where siblings are.

   The list is capped like every file map, so the command that prints it whole
   rides with it: the question this block answers is membership, and a reader
   holding a path past the cap must still be able to settle it."
  [stack files base-rev]
  (when (and (empty? stack) (seq files))
    (str "YOUR CHANGE — this branch has no layers, so every file it touches is\n"
         "yours to edit: " (file-list files) "\n"
         (when base-rev
           (str "The whole list: `jj diff --name-only --from " base-rev " --to @`.\n"))
         "A finding's `the repair is written in` line says where its repair\n"
         "starts, not where your edits must stop; any file in this list is one\n"
         "you may edit.\n\n")))

(defn- handoffs-block
  "What fixers below this one said this stage about files this layer touches —
   see `nido.review.stages/accounts-naming`.

   A CLAIM and not a ruling, and said so, because the warden has not read it:
   the fixer takes up only what completes a repair a fixer was handed, and
   anything else stays with the next round's warden, which is the one reader
   that rules on new defects. Bounded by `account-excerpt`, which keeps the
   closing sentence of every section — where a fixer names what it could not
   do."
  [handoffs]
  (when (seq handoffs)
    (str "WHAT THE FIXERS BELOW YOURS SAID THIS ROUND\n"
         "They ran before you, and each named a file your layer touches — often\n"
         "a change it could not make because the file is above its own layer,\n"
         "which makes it yours. It is their CLAIM, not a ruling: nobody has\n"
         "checked it. Where it names a change in your files that completes a\n"
         "repair it was handed, make that change as you make your own, and say\n"
         "in your final message what you took up and what you left. Anything\n"
         "else it names is not yours to act on this round.\n"
         (->> handoffs
              (map (fn [{:keys [layer account handed]}]
                     (str "- " (or layer "the branch") " said: "
                          (account-excerpt account (or handed 1)) "\n")))
              (apply str))
         "\n")))

(defn- settled-block
  "What has already been decided about the code this fixer is being sent into.

   The findings list is what the warden dispositioned `:fix`, so a decision to
   LIVE with a defect reaches the one reader most able to undo it as silence.
   A fixer handed a single finding rewrote two of the three sites named by a
   deviation the same round had KEPT, recognised the edit as a different defect
   class from the one it was assigned, and landed it anyway; the run went on to
   report `2 kept · 0 still open` over a branch where two thirds of one of those
   two no longer stood.

   The reach is why the findings list cannot carry this. A sweep searches the
   defect CLASS past the lines it was handed, and the self-consistency rule
   sends a fixer back through every artifact it edits — both of them arrive at
   lines nobody handed it, and a settled finding is such a line with a decision
   already on it.

   Every SETTLING disposition, which is the set `nido.review.stages/settled?`
   reads off `disposition-vocabulary`. One list, so what a fixer is told is
   decided and what the loop counts as decided cannot come apart.

   The file and line range are here and are not in `answered-block`, and that is
   the whole difference between the two readers. The warden has the finding in
   front of it; the fixer has the repository, and a decision it cannot locate is
   one it can only honour by accident."
  [settled]
  (when (seq settled)
    (str "ALREADY DECIDED — leave these exactly as they are.\n"
         "The reviewer of the whole stack ruled on each one and settled it: the\n"
         "defect is real and this branch is shipping it, or it is not this\n"
         "change's to fix.\n"
         "They are here because your reach is wider than the findings below — a\n"
         "sweep searches past the lines you were handed, and leaving an artifact\n"
         "self-consistent sends you back through everything you edit — so a line\n"
         "you are about to change may already carry a decision.\n"
         (when (some #(= :deviation (:disposition %)) settled)
           (str "A `deviation` is the sharpest of these: a layer's stated CLAIM\n"
                "and the code contradict each other and BOTH are being kept.\n"
                "Making them agree is a change nobody asked for.\n"))
         "Editing one does not retract the ruling. It stands, so the branch and\n"
         "the account the run publishes of it disagree, and nothing downstream\n"
         "notices. If a decision looks wrong, say so in your final message and\n"
         "name the id: that reaches the round that can reverse it, and the edit\n"
         "reaches nobody.\n"
         (->> settled
              (map (fn [{:keys [id title disposition authority file
                                line-start line-end of because]}]
                     (str "\u00b7 " id " " title
                          " \u2192 " (name (or disposition :closed))
                          (when authority (str " (" authority ")")) "\n"
                          (when file
                            (str "  " file
                                 (when line-start
                                   (str ":" line-start
                                        (when line-end (str "-" line-end))))
                                 "\n"))
                          (when of (str "  the claim it deviates from: " of "\n"))
                          (when because (str "  the decision: " because "\n")))))
              (apply str))
         "\n")))

(defn- answers-block
  "How a fixer reports what it did NOT finish, and what else it fixed, parsed
   by `nido.review.stages/fixer-answers`, `fixer-siblings`, `fixer-also-fixed`
   and `fixer-verified`.

   Typed lines rather than prose because the fix stage acts on each kind
   differently, and on prose it acted on none: settles an absent or refuted
   finding on the evidence and lets the next round confirm it, hands a
   belongs-in one to the layer whose files it names, keeps a partial or residual
   one owed for the next warden to rule on, and stops the run for a person only
   on a dispute over an unchanged tree. A fixer that landed an edit and wrote
   `UNREPAIRED … absent` in prose had the answer ignored and the finding counted
   fixed; one that admitted a leftover had it counted fixed too, and the next
   round's reviewer had to find it again by chance.

   A SIBLING is work the fixer's finding does not own. A regression its own
   repair made is owned by that finding, and filed as a sibling it reached only
   the next round's reviewer, who had to find it again; the fix stage reads one
   in an edited file that names a handed invariant as that finding's residual
   (`nido.review.stages/own-regressions`).

   Silence about one id means repaired where an edit landed, and disputed where
   none did — so the one answer a fixer may leave unwritten is the one its edit
   shows. Silence about EVERY id is not that answer: an account with no
   UNREPAIRED line at all keeps what it was handed open, so `UNREPAIRED none`
   is how a fixer says it finished. Read the other way, a fixer that described
   a narrower remedy in prose and wrote no line had its finding counted
   repaired, and the reviewer found the limit again two rounds later.

   `partial` is measured against the warden's `because`, the remedy that was
   ordered. A fixer that made all of it and remarked that nothing in the code
   structurally enforces the rule filed the remark as partial and kept a
   repaired finding owed; PRESSURE is where that remark goes, and it owes
   nothing.

   ALSO-FIXED is a defect the fixer repaired that it was not handed. Unsaid,
   one a repair earlier in the run made and a later fixer quietly repaired
   reaches no finding, no ruling and no count; its `repair` form is counted
   with the defects the loop made (`nido.review.verdict/settled-the-loop-made`).

   SWEPT is the negative result of a sweep: where it looked and what it
   dismissed. Nothing parses it — the warden reads it, and in prose it sat in
   the middle the account cut removes, so the next warden filed the sweep's
   conclusion as unreadable and the verdict had to re-read the code.

   VERIFIED is required, and a missing line is read as nothing run: a repair
   nobody executed otherwise reads exactly like a REPL-checked one, and the
   report separates the two on this line alone.

   A SWEPT dismissal resting on how a value is derived must cite the line that
   derives it: an unchecked premise about a sibling function in the same file
   dismissed a site that a later round found broken and escalated to a person.
   Unread, the premise is a SIBLING, which leaves the site to the next reviewer.

   The SWEPT form is asked of a fixer handed a sweep, and of no other."
  [sweep?]
  (str "WHAT YOU DID NOT FINISH — answer it, in lines the orchestrator reads.\n"
       "End your final message with one line per finding you did NOT fully\n"
       "repair, by its id, in exactly one of these forms:\n"
       "  UNREPAIRED <id> absent <file>:<line> — what the code there shows\n"
       "  UNREPAIRED <id> refuted <file>:<line> — why the finding was never true\n"
       "  UNREPAIRED <id> belongs-in <file> — what that file needs\n"
       "  UNREPAIRED <id> partial — the part of the remedy you did not make, and why\n"
       "  UNREPAIRED <id> residual — what you left undone\n"
       "  UNREPAIRED <id> disputes — why the finding is wrong or not this branch's\n"
       "`absent` is for a defect already gone from the code in front of you, and\n"
       "`refuted` for one that was never there — any edit you made for it anyway\n"
       "is hardening, and it is not counted as a repair. Both settle the finding\n"
       "until a reviewer reads that line again. `belongs-in` is for a repair in a\n"
       "file you may not edit. `partial` is a narrower remedy than the one asked\n"
       "for — narrower than the warden's `because`, not than some ideal — and\n"
       "`residual` work you could not finish: both keep the finding open for\n"
       "the next reviewer of the whole stack to rule on, so never write a\n"
       "narrower remedy up as done, in prose or anywhere else. `disputes` is\n"
       "everything else.\n"
       "If you repaired every finding in full, write exactly:\n"
       "  UNREPAIRED none\n"
       "Once you have written any UNREPAIRED line, a finding you give no line is\n"
       "taken as REPAIRED if you changed the code, and as DISPUTED if you changed\n"
       "nothing. An account with no UNREPAIRED line at all leaves every finding\n"
       "you were handed open.\n"
       "A remark about the code's structure, made after you carried out the\n"
       "whole remedy asked for — nothing enforces the rule in one place, the\n"
       "boundary invites the defect back — is not `partial`. Write it as\n"
       "  PRESSURE — what in the structure invites the defect, and where\n"
       "which keeps nothing open.\n"
       "Then one line for each defect you repaired that you were NOT handed —\n"
       "`repair` when an edit made earlier in this run caused it, `branch` when\n"
       "it arrived with the branch:\n"
       "  ALSO-FIXED <file>:<line> repair — what was wrong\n"
       "  ALSO-FIXED <file>:<line> branch — what was wrong\n"
       "Then one line for each piece of open work you found and did not repair\n"
       "that is not a finding above — a sibling of the class in a file you may\n"
       "not touch, a failure outside this change:\n"
       "  SIBLING <file>:<line> — what is wrong there, and whose it is\n"
       "A defect your own repair introduced is never a SIBLING: it is part of\n"
       "the finding you were handed. Repair it, or answer that finding\n"
       "`UNREPAIRED <id> residual` and name it. A SIBLING in a file you edited\n"
       "that names an invariant a finding above was handed under is read as\n"
       "exactly that residual.\n"
       (when sweep?
         (str "For each SWEEP you were handed, one line saying where the audit looked\n"
              "and what it ruled out — a sweep that found nothing has only this to show\n"
              "it ran:\n"
              "  SWEPT <id> — searched <what>; dismissed <file>:<line> because <why>, per <file>:<line>\n"
              "Name every site you examined and left alone, each with its reason —\n"
              "at least the instance you repaired, where a search hit nothing else.\n"
              "A reason resting on how a value is derived or placed — it comes from Y,\n"
              "Y never puts it there — names after `per` the file:line you READ that\n"
              "does the deriving. A premise about code you did not read, even in the\n"
              "same file, dismisses nothing: write that site as a SIBLING whose text\n"
              "says which premise the next reviewer must check, and leave it open.\n"))
       "These lines are read whole by the next reviewer; prose around them may\n"
       "be cut.\n"
       "Last, exactly one line saying what you ran to check your repair:\n"
       "  VERIFIED — the tests or REPL checks, and what they showed\n"
       "  VERIFIED nothing — why nothing could be run\n"
       "A missing VERIFIED line is read as nothing run.\n"))

(defn- verification-block
  "What a fixer must run before it reports done, how cheaply, where it writes
   what is not the repair, and what it must not take for evidence.

   Fixers asked nothing about tests ran none: four in a row landed untested
   repairs on the belief that the covering tests were all integration tests,
   and the fifth found three failures one of them had introduced. A regression
   test never seen failing proves nothing about the repair, and the design
   verdict ended up handing both checks to a person as `:needs`.

   The inert-gate paragraph is here because the worktree is a jj workspace
   nested in a colocated repo: a gate that reads `git diff` or `git merge-base`
   binds to the parent repo, sees an empty diff, and passes. Fixers ran one and
   cited `:empty-diff` as a clean self-review, or skipped it and the verdict
   asked a person for it every run.

   Red is proved off the tree because a budget kill commits whatever the tree
   holds at that moment: one fixer copied a red version over a source file to
   watch its test fail, the kill landed the copy, and the next round found the
   mutation as a defect the loop's own repair had made.

   \"Focused, not a whole suite\" alone did not bound the cost: a fixer ran one
   CI shard at least six times, about ten minutes a run, and was killed on its
   budget; another was mid-poll on a shard when its run died. So the focused run
   is named as the REPL's, and the shard is capped at one.

   `scratch` is this fixer's own directory beside its logs in the run dir. With
   none named, a fixer whose REPL client hung wrote probe namespaces and a
   hand-built nREPL client into shared /tmp, where no reader of the run finds
   them and another fixer can collide with them. Nil renders no SCRATCH clause.

   The closing limit clause yields to a SWEEP when one was handed. Read alone it
   told a swept fixer that a member of the class it had itself enumerated was a
   limit for its account, and the fixer declined it on the belief that the input
   does not occur; the next round's reviewer reported that member, and a whole
   fix round closed it."
  [scratch sweep?]
  (str "VERIFY — before you report done.\n"
       "Run the tests covering every namespace you changed and every caller you\n"
       "re-routed, and the test namespaces this layer adds or touches — its own\n"
       "integration tests included: focused, not a whole suite, excluding only\n"
       "what this project forbids running here. Do not assume they are all\n"
       "integration tests — look. A regression test you add must be shown FAILING on the code\n"
       "before your repair, then passing after it; say in your account that it\n"
       "was. Prove the red without changing a tracked file: evaluate the old\n"
       "definition in the REPL, or copy it into a scratch namespace — never\n"
       "copy or edit a red version over a file the branch tracks, since a kill\n"
       "commits whatever the tree holds at that moment.\n"
       "If a test namespace will not reload in the REPL (\"Alias already\n"
       "exists\"), `(remove-ns 'that.ns)` and require it again rather than\n"
       "falling back to a whole shard.\n"
       "Red and green are each a run of the FOCUSED test namespaces, in the\n"
       "session's running REPL (its nREPL, through `clj-nrepl-eval`) where it\n"
       "has one: seconds a run, against a CI shard's ten minutes. Run a CI shard\n"
       "at most ONCE, after the focused runs are green, and only for what\n"
       "nothing narrower covers. Never poll one shard after another: a kill on\n"
       "your budget lands mid-wait just as it lands mid-edit.\n"
       (when scratch
         (str "SCRATCH — whatever you write that is not the repair (a scratch\n"
              "namespace, a probe script, captured output) goes under\n"
              "  " scratch "\n"
              "— create it — never in /tmp and never in this working directory.\n"
              "If the REPL client stops answering, say so in your account and\n"
              "run the focused namespaces once from the shell instead; do not\n"
              "build a client of your own.\n"))
       "INERT HERE: this working directory is a jj workspace, not a git checkout.\n"
       "A project gate that reads `git diff`, `git status` or `git merge-base` —\n"
       "a self-review or changed-files sweep such as `bb agent:self-review` — sees\n"
       "the parent repository, finds nothing, and reports clean. Its result is\n"
       "not evidence: do not spend a call on it and do not cite it.\n"
       "Do not add a code path for an input you believe does not occur. A limit\n"
       "you know about goes in your account, not into shipped code"
       (if sweep?
         (str " — except a\n"
              "member of a class a SWEEP below names, in a file you may edit: that is\n"
              "the sweep's to repair or to show is no member, and belief is neither.\n\n")
         ".\n\n")))

(declare fixer-design-block)

(defn ^{:malli/schema [:=> [:cat :map] :string]}
  fix-prompt
  "Instruction to fix the given findings. Do NOT commit — the engine commits.

   Carries four things the warden had already written and the fixer never saw.

   `:because` is the warden's own sentence about this finding, and it is
   addressed to this reader: it says why the finding is real, or which layer it
   was moved to and why. It was produced every round, stored on the ruling, and
   rendered to nobody.

   `:stack` is the table of contents — every layer of the branch, bottom→top —
   and `:layer` is this fixer's own row within it. Together they are the map
   `stacked-change-block` renders: what this layer claims, what it declared out
   of scope, and which files belong to the layers above. Without the brief
   \"make the MINIMAL change\" is the only guidance there is, and for a defect
   that spans a cut the minimal change is a patch on whichever side the finding
   happened to be reported from; without the files above, an edit that resolves
   the finding perfectly can still be thrown away by the rebase. On a branch
   with no layers `:files` — what the change touches since `:base-rev` — is the
   same map with one row, rendered by `flat-change-block`.

   `:sweep` widens one finding into its family. The warden recognises a recurring
   class unprompted and had no channel to say so, so rounds surfaced its members
   one per round: a call site fixed, the next one found, ten rounds for ten
   instances of one defect.

   `:settled` is what the warden decided about this same layer and did NOT hand
   over — see `settled-block`. It is the one of the four that constrains rather
   than directs: the other three say what to change, and this says which lines
   somebody has already decided not to.

   Two clauses then bound the reach the prompt would otherwise narrow itself,
   against one reading of it: that the fixer's subject is the patch.

   A sweep searches the defect CLASS and not this change's diff. \"Audit this
   layer\" reads as the diff, so the sibling that survives a sweep is the
   pre-existing line beside the one just edited. It searches by SIGNATURE — a
   token the class shares, grepped over the files the change touched and over
   wherever the finding places the cause — and the repair it was handed is in
   the tree before the search starts. A search bounded to the cited file finds
   the cause's instances there and repairs them in place, which moves where a
   dependence enters without removing it; a cause beyond the layer's files is
   therefore answered `belongs-in`, the form that keeps the finding open.

   Those two are one remedy and neither holds alone. A whole-file read is a
   prefix every swept finding's search shares, so a fixer holding several
   front-loads all of the reading whatever order the sentences are in: one
   handed three findings the warden had settled spent 42 tool calls, every one
   of them a read, and landed no edit before a person stopped it. Ordering the
   repair first is what makes the phase incremental, and a search cheap enough
   to come second is what lets the ordering hold. Restore the whole read and the
   ordering goes with it.

   The ordering is UNCONDITIONAL, and it used to render only where a finding was
   swept — on the reading that with no search ordered there is no second. There
   is: the orienting read. Measured over eighty-one fixer launches, 37% of the
   phase elapses before the first source edit against 23% after the last, and
   the longest of those windows are whole-file `cat -n`s of files the finding
   already names a line in. A sweep is the one case where the reading is ASKED
   for, which made it the visible one; it was never the only one, and the reason
   the clause gives — a kill lands whatever the tree holds — never mentioned
   sweeps at all.

   What stays conditional is the SWEEP half of the sentence. An ordering clause
   pointing at a section of the prompt that was not rendered reads as a lookup
   that failed, which is a reason to doubt the rest of the prompt rather than a
   reason to obey it. Unswept, the clause orders the repair before the ORIENTING
   read and names nothing that is not there.

   Saying what was searched for is what keeps the narrower search falsifiable —
   a signature that hit nothing is an answer, where a whole-file read leaves no
   artifact separating a sweep that found nothing from one that never happened.

   Where a sibling is somewhere this fixer may not touch, naming it in the final
   message is what puts it in front of the next round: that text lands on the
   fix row as `:account`, and it reaches two readers — `prior-fixes-block`
   renders it to the next reviewer of this layer, and `fixer-accounts-block` to
   the warden, which is the only one holding the file lists a sibling in ANOTHER
   layer can be placed against.

   MINIMAL says how much to change, not what may be left broken. For a
   declarative artifact — a spec, a schema, a policy table — the smallest edit
   that resolves a finding is often exactly the edit that makes the artifact
   contradict itself: a type declared required that no rule in the file produces
   is a defect the next round reports as new.

   `:swept-before` is the run's own history rather than the warden's judgement —
   `nido.review.stages/with-sweep-memory` reads it off the rounds that landed a
   fix — and it changes what the sweep asks for. Enumeration is what a class
   coming back has already disproved: of six sweeps ordered in one run three
   classes returned the next round, and both sweeps that held did so because the
   fixer changed what the instances were derived from, one of them by making
   every caller of a single function read the same shape. The way out the block
   insists on is an ANSWER too, not a failure to sweep: a class whose members are
   one requirement written out three times has no common source to change, and
   saying so is what lets the loop stop instead of spending a third round on it.

   `:handoffs` is what the fixers below this one said this stage about this
   layer's files — see `handoffs-block`. It is the fence's other half: a lower
   fixer is told to NAME the change it may not make, and this is the fixer that
   may make it, running minutes later in the same stage.

   Each finding carries the id the fix stage knows it by, because a finding the
   fixer does not fully repair is answered by that id — see `answers-block`.
   `verification-block` says what it runs before it answers, and `:scratch` is
   the directory it names for whatever the fixer writes that is not the repair.

   The SCOPES clause is unconditional because nothing before the fixer runs can
   tell a repair that restructures a resource's lifetime from one that does not.
   It asks for the exits of the scope the fixer moved, which is a different
   search from a sweep's: a sweep looks for the finding's siblings, and a leak a
   reorder opens on another exit of the same `with-open` is no sibling of
   anything. It is also different from the whole-artifact re-read above, which
   checks the text for consistency and not each control path for each resource.

   `:design` is the record the run is judged against — see
   `fixer-design-block`. The warden cites one invariant per ruling, and a
   fixer holding only that one repairs against it and breaks the next: the
   repairs that created a later round's defect were, run after run, ones that
   satisfied the cited clause and contradicted an uncited one in the same
   files, which the fixer had never been shown."
  [{:keys [findings layer stack settled handoffs design scratch files base-rev]}]
  (str
   "Fix the following code-review findings in this working directory. Make the\n"
   "MINIMAL change that resolves each. Do NOT commit — the orchestrator commits.\n\n"
   "MINIMAL bounds how much you change, not what you may leave broken. Re-read\n"
   "each artifact you edit WHOLE before you finish, and leave it self-consistent:\n"
   "for a spec, a schema or a policy table the smallest edit that resolves a\n"
   "finding is very often the one that makes the artifact contradict itself — a\n"
   "type declared required that no rule in the file produces, a case the table no\n"
   "longer covers — and the next round finds that as a fresh defect. If restoring\n"
   "consistency would go past what you were asked for, say so in your final\n"
   "message rather than landing the contradiction.\n\n"
   "ORDER — repair first, everything else second.\n"
   (if (some :sweep findings)
     (str "Make every repair you were handed before any wider reading, and\n"
          "before any of the searching a SWEEP below asks for.\n")
     "Make every repair you were handed before any wider reading.\n")
   "You can be stopped at any moment, and a fixer killed on its budget has\n"
   "whatever the tree holds at that instant committed as its repair — so\n"
   "orienting first means an early ending lands nothing at all for findings\n"
   "a reviewer raised and the warden already settled.\n"
   "Each finding below carries the file and lines it sits at and a\n"
   "reviewer's account of what is wrong there. Start from those lines. It is\n"
   "the ORIENTING read that is deferred here, not the re-read above: that one\n"
   "belongs to finishing a repair, and this rule is about starting one.\n\n"
   "SCOPES YOU RESTRUCTURE — if a repair moves where a resource is acquired or\n"
   "released relative to the scope that releases it (with-open, try/finally,\n"
   "defer, using, a cleanup handler), the scope you changed is now yours, not\n"
   "only the finding. List every exit of it — the normal return, each early\n"
   "return, each throw, and a throw from a release itself — and check each one\n"
   "for EVERY resource the scope holds, not just the one the finding named.\n"
   "Name in your final message the resources and exits you checked. A sweep\n"
   "looks for this defect elsewhere; this is the defect your own edit can make\n"
   "here, and it is the one the next round otherwise reports as new.\n\n"
   (fixer-design-block design)
   (stacked-change-block stack layer)
   (flat-change-block stack files base-rev)
   (handoffs-block handoffs)
   (settled-block settled)
   (->> findings
        (map (fn [f]
               (str "- [P" (:priority f) "] " (:title f) "\n"
                    "  id: " (or (:handle f) (:id f)) "\n"
                    "  file: " (:file f) ":" (:line-start f) "-" (:line-end f) "\n"
                    (when-let [r (seq (:repair-files f))]
                      (str "  the repair is written in: " (str/join ", " r) "\n"))
                    (when-let [k (:kind f)]
                      (str "  kind: " k
                           (when-let [a (seq (:across f))]
                             (str " — spans " (str/join ", " a)))
                           "\n"))
                    (when-let [b (:because f)]
                      (str "  the reviewer of the whole stack says: " b "\n"))
                    (when (:sweep f)
                      (if-let [rounds (seq (:swept-before f))]
                        (str "  SWEEP AGAIN: this class was already swept in round"
                             (when (next rounds) "s") " "
                             (str/join ", " rounds) ",\n"
                             "  and came back. Enumerating its instances is therefore\n"
                             "  the one remedy already known not to hold here; do not\n"
                             "  spend this round on it again. Change what the instances\n"
                             "  are DERIVED from, so the class cannot have another\n"
                             "  member: the function they all call, the value the\n"
                             "  condition reads, the schema they are all checked\n"
                             "  against — one edit at what they have in common, not\n"
                             "  another N edits at the sites. If there is no such\n"
                             "  common source — they are one requirement written out\n"
                             "  several times, or what they derive from is somewhere\n"
                             "  you may not touch — say THAT in your final message,\n"
                             "  and name what you looked at. That is an answer and it\n"
                             "  ends the class; a third enumeration is not.\n")
                        (str "  SWEEP: this is one instance of a recurring defect.\n"
                             "  Fix it and land that repair; only then go and\n"
                             "  find its siblings and fix those too.\n"
                             "  The search is over the defect CLASS, not over this\n"
                             "  change's diff: the sibling that survives a sweep is\n"
                             "  usually the pre-existing line beside the one you just\n"
                             "  edited. So SEARCH for it rather than reading for it.\n"
                             "  Name the signature the class shares — the call, the\n"
                             "  identifier, the shape, the guard that is absent —\n"
                             "  grep for it where the finding says the CAUSE is, not\n"
                             "  only in the file it cites, as well as in the files\n"
                             "  this change touched, and read only around what it\n"
                             "  hits. Reading those files whole finds the same class\n"
                             "  and spends the round doing it. A cause in another\n"
                             "  namespace is not repaired at the cited site: an edit\n"
                             "  there only moves where the dependence enters. When\n"
                             "  the cause lies outside this layer's files, answer the\n"
                             "  finding `UNREPAIRED <id> belongs-in <file>` naming\n"
                             "  where it lies, never as repaired.\n"
                             "  Say in your final message what you searched for: a\n"
                             "  signature that hit nothing is an answer, and a class\n"
                             "  that shares a requirement and no token is one too —\n"
                             "  there, name what you read instead.\n"
                             "  The class is the INVARIANT this defect breaks, not\n"
                             "  the mechanism it happened to show: search for every\n"
                             "  way that clause can be false here, not only for the\n"
                             "  instance's surface. Where the finding sits inside one\n"
                             "  function, its siblings are mostly the other INPUTS\n"
                             "  reaching that function — enumerate them against the\n"
                             "  clause, not only the call sites that share a token.\n"
                             "  Finding them one per round is what this is here to\n"
                             "  stop — the minimal change rule does not apply to the\n"
                             "  search, only to each edit. A member of the class in a\n"
                             "  file you may edit is REPAIRED, or shown not to be a\n"
                             "  member — the line, and what there keeps the invariant\n"
                             "  true. It is never a limit in your account, never a\n"
                             "  SIBLING you judged harmless, and never \"I believe it\n"
                             "  does not occur\": a member you found and left is the\n"
                             "  next round's finding. A sibling you may not touch\n"
                             "  here — another layer's, or outside this change — is\n"
                             "  to be NAMED in your final message, never silently\n"
                             "  left.\n"
                             "  A site you looked at and kept unchanged needs its\n"
                             "  reason in your final message, said against the\n"
                             "  invariant: that it is outside the words of the\n"
                             "  ruling is not one.\n")))
                    "  " (:body f))))
        (str/join "\n\n"))
   "\n\n"
   (verification-block scratch (some :sweep findings))
   (answers-block (some :sweep findings))))

(defn- bullets [xs] (str/join "\n" (map #(str "- " %) xs)))

(defn ^{:malli/schema [:=> [:cat :any] :string]}
  toc-block
  "The stack's table of contents: what each layer claims, what it declared out of
   scope, and which files it touches.

   This is the MAP and not the territory — enough to say \"that file is also
   touched by a layer above, so the repair is theirs to write\" deliberately,
   instead of guessing at everything it cannot place. Deliberately no diffs: a reader
   that could see the layer below would re-derive it, which is the cost the
   layering exists to avoid.

   `out of scope` is here because it is the only authority in the closing
   vocabulary that lives in a layer's brief rather than in the design record or
   the round itself. Cited without being shown, it is a word standing in for
   evidence."
  [toc]
  (when (seq toc)
    (str "THE STACK, BOTTOM TO TOP — what each layer claims, what it rules out,\n"
         "and what it touches.\n"
         "You see this as a map only; you are not reviewing these layers.\n"
         (->> toc
              (map-indexed
               (fn [i {:keys [label claim out-of-scope files]}]
                 (str (inc i) ". " label
                      (when claim (str " — claims: " claim)) "\n"
                      (when out-of-scope
                        (str "   out of scope: " out-of-scope "\n"))
                      (when (seq files)
                        (str "   touches: " (file-list files) "\n")))))
              (str/join ""))
         "\n")))

(defn- cited-block
  "Each file this round's findings cite or name as a repair site, with the
   layers that touch it — see
   `nido.review.stages/cited-files`. Every one, whatever the stack map's cap."
  [cited]
  (when (seq cited)
    (str "WHERE THE CITED FILES LIVE — every file a finding below cites or names\n"
         "as where its repair is written, with\n"
         "the layers that touch it, bottom to top. The stack map caps each\n"
         "layer's list; this does not, so own a finding from here and never from\n"
         "a guess past a `+N more`. The LAST layer named is the highest toucher,\n"
         "where the loop places a repair to that file.\n"
         (->> cited
              (map (fn [{:keys [file layers]}]
                     (str "- " file " — "
                          (if (seq layers) (str/join ", " layers) "no layer of this stack")
                          "\n")))
              (apply str))
         "\n")))

(defn- findings-list
  [findings]
  (->> findings
       (map (fn [f]
              (str "- id " (:id f) "  [P" (:priority f) "/"
                   (name (or (:reach f) :unclear)) "]"
                   (when (:contradicts f) " · CONTRADICTS an invariant")
                   (when-let [l (:from-layer f)] (str " reported-by " l))
                   (when-let [k (:kind f)] (str " · " (name k)))
                   (when (seq (:layers f))
                     (str " · across " (str/join " + " (:layers f))))
                   "\n  " (:title f)
                   "\n  " (:file f) ":" (:line-start f) "-" (:line-end f)
                   (when-let [r (seq (:repair-files f))]
                     (str "\n  the reviewer says the repair is written in: " (str/join ", " r)))
                   (when-let [c (:contradicts f)]
                     (str "\n  it departs from, in the reviewer's own citation: " c))
                   (when-let [c (:miscited f)]
                     (str "\n  the reviewer said it departs from an invariant and quoted"
                          " no clause on your list — this is its wording, and it"
                          " cites nothing: " c))
                   "\n  " (:body f))))
       (str/join "\n\n")))

(def invariant-citation-cue
  "The word that turns a warden `because` into an appeal to the design.

   Held here rather than beside the parser for the reason `disposition-vocabulary`
   is: `design-block` publishes the quoting rule into the warden's prompt from
   this var and `nido.review.stages` enforces it from the same one, so a parser
   triggering on a word the warden was never given cannot happen."
  "invariant")

(defn- invariant-lines
  "The invariants, each with the moment it holds.

   A record written before phasing carries plain strings and means :always by
   them; a phased one carries the Invariant map, and an :on-completion invariant
   is deliberately false for the whole middle of a plan — a warden shown one
   without the qualifier reads a designed intermediate state as a broken design.

   Rendered rather than bulleted raw because this text is now checked against:
   `stages/uncited-invariant` asks whether a quoted span appears in one of these
   clauses, so the clause is what the warden has to be able to copy. An EDN map
   printed at it is not one."
  [invariants]
  (bullets (map (fn [i]
                  (let [{t :invariant h :holds} (report/invariant i)]
                    (str t (when (= :on-completion h)
                             "  [holds ON COMPLETION — not yet true mid-plan]"))))
                invariants)))

(defn- claim-lines
  "A design's claims for a reader holding code against them. Where they are named by id — the
   shared model, an envisioned design — each one by its bracketed id, because the id is what a
   citation names and what the loop checks it against, an envisioned design's with the element
   that owns it; before them, the invariant clauses `invariant-lines` renders."
  [design]
  (if (claim-model/by-id? design)
    (bullets (map (fn [{:keys [id statement about]}]
                    (str "[" id "] " statement
                         (when (and (:envisioned design) (seq about)) (str " (owner: " (first about) ")"))
                         (when (= :on-completion (get (:holds design) id))
                           "  [holds ON COMPLETION — not yet true mid-plan]")))
                  (claim-model/claims design)))
    (invariant-lines (:invariants design))))

(defn- shape-line
  "The design's one-line account of itself: an envisioned design's :summary, an earlier one's
   :shape. nil when it states neither."
  [{:keys [envisioned summary shape]}]
  (let [[label text] (if envisioned ["Summary" summary] ["Shape" shape])]
    (when-not (str/blank? (str text)) (str label ": " text "\n"))))

(defn- seam-lines
  "The gaps the design noticed and left, each with how a reader is supposed to
   see it.

   `:visible-how` is rendered rather than dropped as bookkeeping, because it is
   the half a reviewer can actually check. A seam claims incompleteness is
   VISIBLE — that is what makes it a decision rather than a defect — and a seam
   whose stated visibility is not in the code is a finding, not a licence."
  [seams]
  (bullets (map (fn [{:keys [what visible-how]}]
                  (str what
                       (when-not (str/blank? (str visible-how))
                         (str "  [a reader sees it: " visible-how "]"))))
                seams)))

(defn- fixer-design-block
  "The design record rendered for a FIXER — what every repair must leave true.

   Narrower than `design-yardstick-block` for the same reason that one is
   narrower than the warden's: what a reader is shown is what it acts on. A
   fixer gets the claims and the strata and nothing that settles a finding —
   no seams, no rejected remedies — because it is handed findings already
   ruled, and a field that closes one is a licence to stop short of the repair.

   The strata are here because a repair is the one edit in the loop that can
   move code between levels without anyone having asked whether it should:
   restoring a query the finding said was missing put it back in the stratum
   the design had moved it out of, and the next round raised the opposite
   defect. Told the levels, the fixer can see the move it is making and name
   it instead of landing it.

   nil when there is no record, or the record states no claim."
  [{:keys [strata] :as design}]
  (when (and design (seq (claim-model/claims design)))
    (str "THE DESIGN THIS CHANGE COMMITTED TO — every repair you make must leave\n"
         "ALL of these true, not only the one a finding cites. A repair that\n"
         "resolves its finding and breaks another of them is the next round's\n"
         "defect, and it is yours. A new entry point you add — an arity, a\n"
         "function, a branch — is bound by them as much as the code you were\n"
         "handed:\n"
         (claim-lines design) "\n\n"
         (when (seq strata)
           (str "THE STRATA, floor first — each level is written in the ones below\n"
                "it and never in one above:\n"
                (bullets strata) "\n"
                "A repair that moves code from one stratum to another, or makes a\n"
                "lower one reach a higher one, breaks the design even when it\n"
                "resolves the finding. Do not land it: name the move in your final\n"
                "message and repair within the stratum the code is in.\n\n"))
         "Where a repair and one of these cannot both hold, do not choose: answer\n"
         "the finding `UNREPAIRED <id> disputes` and name the claim that stands\n"
         "in the way.\n\n")))

(defn ^{:malli/schema [:function
                       [:=> [:cat [:maybe :map]] [:maybe :string]]
                       [:=> [:cat [:maybe :map] [:maybe [:sequential :string]]] [:maybe :string]]]}
  design-yardstick-block
  "The design record rendered for a REVIEWER — what the implementation is to be
   validated against.

   `design-block` beside it renders the same record for the warden, and the two
   differ because the readers do. The warden RULES, so it needs everything that
   could make a finding answered rather than new. A reviewer REPORTS, and every
   field that exists to close a finding is a field that can suppress one.

   What is here and why:

   `:shape` (an envisioned design's `:summary`) and the claims — `:invariants`, or a
   shared-model or envisioned design's claims by id — the yardstick itself. Without them a reviewer
   judges the code against the surrounding code, which is how the intended shape
   gets inferred from the very lines that depart from it.

   `:seams` — a gap the design noticed and left. Shown for the same reason
   `layer-brief-block` shows settled deviations: unshown, a reviewer reports the
   deliberate gap every round and the warden spends the round closing it again.
   It carries the same bounding sentence, because the bound is what makes it safe
   — a defect the seam does not COVER is still the reviewer's, and the warden has
   had to make that distinction by hand round after round (\"harm outside what the
   dropped-audio seam declares\").

   What is deliberately NOT here:

   `:rejected` — a remedy considered and refused. It settles a finding for the
   warden; for a reviewer it is an invitation to suppress a real DEFECT because
   the obvious fix was ruled out. A reviewer reports defects, not remedies, and
   is better off not knowing which remedies are off the table.

   `:layers` — the claimed decomposition. It is a claim about how the branch was
   CUT, which the collapse erases; the warden already holds it, and a layer
   reviewer bounded to one layer cannot see the stack it would be checked
   against.

   `:strata` — the levels the change writes in, floor first. Not a cut, which
   is why it is here when `:layers` is not: a require pointing from a lower
   stratum into a higher one is a defect in the code that survives the
   collapse, and a reviewer holding only the claims cannot see it — in one run
   every layer and composition reading passed a domain namespace requiring a
   UI one, and only the post-run judge, holding the strata, raised it.

   The quantified-claim clause overrides the review prompt's \"introduced by
   this change\" for one case. A claim of the form every X through Y is made
   TRUE by the change, so a call site the diff left unmoved is the change's
   defect, not a pre-existing one; read as the latter, a run converged clean
   on two readings while the verdict found the claim broken outside the diff.

   `swept` — the claims a warden has already ruled a sweep for this run, as
   rendered lines. A sweep is a statement that the claim can fail at more than
   one site, and the fixer's account of it is one reader's search; handing the
   claim back to the next round's reviewers as a lens is what lets a sibling
   the sweep missed arrive as a finding instead of in the verdict's unraised
   list.

   nil when there is no record. `tasks.nido-review/no-yardstick` now refuses such
   a run outright, so this is the second reader of the same fact rather than the
   one that has to cope with it."
  ([design] (design-yardstick-block design nil))
  ([{:keys [seams strata] :as design} swept]
  (when (or (seq (claim-model/claims design)) (shape-line design))
    (str
     "THE DESIGN THIS CHANGE COMMITTED TO — your job is to validate the\n"
     "implementation against it.\n\n"
     (some-> (shape-line design) (str "\n"))
     (when (seq (claim-model/claims design))
       (str "MUST REMAIN TRUE — the design states each of these:\n"
            (claim-lines design) "\n\n"
            (if (claim-model/by-id? design)
              (str "Where the code departs from one, put THAT claim's id in the finding's\n"
                   "`contradicts` field — the bracketed slug, without the brackets. The\n"
                   "field is checked against these ids, and an id cannot be restated wider\n"
                   "the way copied wording can. A citation that names no claim is refused\n"
                   "and the finding arrives as though you had named nothing.\n"
                   "Separately, put in the finding's `claims` the ids of every claim above\n"
                   "the finding contradicts or puts at risk, [] when none: it is how the\n"
                   "workstream's record says which of the design's claims a finding bore\n"
                   "on. An id not listed above is dropped.\n")
              (str "Where the code departs from one, put THAT invariant in the finding's\n"
                   "`contradicts` field, copied VERBATIM and whole. Verbatim because the\n"
                   "field is checked against this list, and because a restated invariant\n"
                   "is a different rule — the reader downstream acts on the words you\n"
                   "wrote, not the ones you were holding. A paraphrase is refused and the\n"
                   "finding arrives as though you had named nothing.\n"))
            "It is not a severity and it does not change priority. It says the\n"
            "DESIGN is what is in question here, which is a decision for a person\n"
            "rather than a repair for a fixer, and nothing else in this review can\n"
            "say it: you are the reader holding the code against the claim.\n"
            "Most findings contradict nothing. Leave it null then.\n\n"
            "A claim of the form EVERY X goes through Y is one this change makes\n"
            "true, so an X the diff left where it was is this change's defect, not\n"
            "a pre-existing one: search for the X that did not move, outside the\n"
            "diff too, and report each one you find.\n\n"))
     (when (seq swept)
       (str "ALREADY BROKEN AND SWEPT THIS RUN — a fix was ruled for a break of\n"
            "each of these and its siblings were searched for once:\n"
            (bullets swept) "\n\n"
            "Read for every other place each could still be false — another\n"
            "caller, another input, another path — and report each as its own\n"
            "finding. One fixer's search is not the last word on a class.\n\n"))
     (when (seq strata)
       (str "THE STRATA THIS CHANGE WRITES IN, floor first — each level is written\n"
            "in the ones below it and never in one above:\n"
            (bullets strata) "\n\n"
            "A require or call that reaches from a lower stratum into a higher one\n"
            "is a finding, whichever layer it sits in; put the claim it breaks in\n"
            "`contradicts` where there is one.\n\n"))
     (when (seq seams)
       (str "KNOWN GAPS — noticed when this was designed and deliberately left:\n"
            (seam-lines seams) "\n\n"
            "Do not report these; they are decisions already taken. A defect they\n"
            "do not COVER is still yours, including one at the same seam — say\n"
            "what is outside what the gap declares. And a seam whose stated\n"
            "visibility is not actually in the code is itself a finding.\n\n"))))))

(defn- design-block
  "The design record, rendered for the warden. This is the yardstick: findings are
   judged against these invariants and nothing else. :rejected is included because
   a finding that re-proposes a rejected alternative is *answered* rather than new.

   The claimed decomposition is here for a different reason than the invariants.
   The warden judges a STACK, and without the design's own layer claims it cannot
   see that the stack in front of it has three layers where the design named two
   — a mismatch that is a finding about the cut, and one nothing else in the loop
   can reach. `record.clj` already renders it this way for the record judge; the
   warden was the reader that needed it and did not get it.

   A design that names its strata states no cut, so there is no claimed layering
   to hold the stack to: the warden is shown the strata and told the cut is not
   judged, rather than left to treat every layer as one the design never named.

   :seams is the record's OTHER kind of answer, and it belongs here for the same
   reason :rejected does. A rejected alternative says a remedy was considered and
   refused; a seam says a gap was noticed and left, with what closes it. Either
   makes a finding that names it answered rather than new — so a warden that
   cannot see the seams rules `fix` on a gap the record argued for, and the fixer
   builds the machinery the record decided against, which the next round then
   reviews as new code."
  [{:keys [rejected standing layers seams strata] :as design}]
  (str "THE DESIGN THIS CHANGE COMMITTED TO — judge the findings against this:\n"
       (or (shape-line design) "Shape: \n")
       (if (claim-model/by-id? design) "Claims:\n" "Invariants:\n") (claim-lines design) "\n"
       "QUOTE ONE, DO NOT RESTATE IT. A `because` using the word \""
       invariant-citation-cue "\"\n"
       (if (claim-model/by-id? design)
         (str "must cite the claim it leans on by its [bracketed id] from the list\n"
              "above, in backticks — `the-claim-id` — and nothing more: the id is\n"
              "the clause. The loop checks that span against the list and, when it\n"
              "matches none, prefixes your sentence with a refusal\n")
         (str "must carry the clause it leans on verbatim, in double quotes or\n"
              "backticks, copied from the list above. The loop checks that span against\n"
              "the list and, when it matches none, prefixes your sentence with a refusal\n"))
       "before the fixer reads it — so a paraphrase licenses nothing. Restating is\n"
       "how an invariant gets WIDER: \"inside the method's own form\" restated as\n"
       "\"in the file that writes the method\" is a different rule, and the fixer\n"
       "obeys the one you wrote, not the one you were holding.\n\n"
       (when (contains? design :strata)
         (str "THE STRATA THIS CHANGE TOUCHES, floor first. The design states no cut:\n"
              "how this stack is layered was drawn from these after the design, and\n"
              "no layer is a finding for not being named in it.\n"
              (if (seq strata) (bullets strata) "  none declared\n")
              "\n"))
       (when (seq layers)
         (str "CLAIMED DECOMPOSITION — one claim per layer, bottom to top. The stack\n"
              "you are judging should correspond to these, and a mismatch splits\n"
              "in two. A layer the design NEVER NAMED is a finding: work is\n"
              "carrying a decision nobody stated, and that survives the collapse.\n"
              "Two claims folded into one, or an order that does not match, is\n"
              "ADVISORY — the layers are collapsed into one commit before this\n"
              "lands, so rearranging them now buys nothing that outlives the\n"
              "review. Say it and rule it `declined`; do not hand it to a fixer\n"
              "and do not park it:\n"
              (bullets (map #(str (:claim %)
                                  (when-let [m (:mode %)] (str " (" (name m) ")")))
                            layers))
              "\n"))
       (when (seq rejected)
         (str "Already considered and rejected. A finding that re-proposes one of\n"
              "these is ANSWERED, not new — unless it gives a reason the rejection\n"
              "no longer holds:\n"
              (bullets (map #(str (:alternative %) " — rejected because "
                                  (:why-not %)) rejected))
              "\n"))
       (when (seq seams)
         (str "DELIBERATE INCOMPLETENESS — what this change leaves open ON PURPOSE,\n"
              "each with what closes it: an argument for leaving it permanently, or\n"
              "a phase or a ref where the closure is scheduled elsewhere.\n"
              "A finding that names one of these is ANSWERED, not new — the gap IS\n"
              "the decision. Rule it `closed` on the authority `design`. Not `fix`:\n"
              "the fixer would re-close a gap someone chose to leave open, and the\n"
              "machinery it writes to do that is what the next round reviews. Not\n"
              "`park`: a park puts to a human a question this record answers.\n"
              "The exception is a finding showing harm OUTSIDE what the seam\n"
              "declares, or that the seam is not visible the way the record claims\n"
              "— that is new, and the seam does not answer it:\n"
              (bullets (map #(str (:what %) " — visible as: " (:visible-how %)
                                  (when-let [c (report/seam-closure %)]
                                    (str "; " c)))
                            seams))
              "\n"))
       (when standing
         (str "Relation to the project's stance: " (name (:relation standing))
              (when-let [n (:note standing)] (str " — " n)) "\n"))))

(defn- stance-block
  "The project's stance, as framing only. It primes reasoning about boundaries and
   registers; it cannot be violated by a line of code, and an warden that cites it
   against one is inventing specificity it does not have."
  [stance]
  (str "PROJECT STANCE — background framing only. Use it to reason about whether a\n"
       "boundary is carrying its weight or whether code is intent or drift. It is\n"
       "NOT a checklist: never cite it against a specific finding.\n"
       stance "\n"))

(defn- answered-block
  "What earlier rounds already settled, grouped by the layer that reported it.

   The reviewer starts fresh every round, so it re-reports what was closed —
   that is not new information, and re-adjudicating it every round is how a
   converging stack stops converging. These hang off each layer's patch hash
   (`nido.review.cache/answered`), so they are answers about THAT content and
   vanish the moment the layer changes.

   They are this stage's own prior closes handed back to it, which is why they
   are stated as a default rather than as a ruling to defer to: it may reverse
   one, but it has to say what changed."
  [answered]
  (when (seq answered)
    (str "ALREADY SETTLED IN AN EARLIER ROUND, against this exact version of each\n"
         "layer. A reviewer reporting one of these again has not found anything\n"
         "new. Answer it the same way unless you can say why that answer no\n"
         "longer holds:\n"
         (->> answered
              (map (fn [{:keys [label answered]}]
                     (str "· " label "\n"
                          (->> answered
                               (map (fn [{:keys [id title disposition authority because]}]
                                      (str "  - " id " " title
                                           " → " (name (or disposition :closed))
                                           (when authority (str " (" authority ")"))
                                           (when because (str ": " because)))))
                               (str/join "\n")))))
              (str/join "\n"))
         "\n\n")))

(defn- seen-block
  "Every finding an earlier round raised, by id and title, oldest first.

   The `same_as` question cannot be answered from the round history beside it in
   this prompt: that carries what each round DECIDED, and deciding whether this
   defect is that one needs the defect. Titles only — a body per finding per
   round would grow the prompt without helping, because what a fresh reviewer
   rewrites between rounds is exactly the title.

   The markers are the repair history, and they are here because the two
   questions the warden is asked beside `same_as` — `sibling_of`, and whether
   a recurrence has spent its repairs — are about what earlier rounds DID to a
   finding, which the titles do not carry. Without them a warden judged one
   class sibling, sibling, same across three rounds, and parked a sixth
   finding from one design gap as though it were the first.

   `repaired N×` is the count of landed repairs recurrence spends its budget
   against, and `last ruled` is how the row was left — so the count the warden
   is asked to make is read off the rows rather than reconstructed."
  [seen inherited]
  (when (or (seq seen) (seq inherited))
    (str "ALREADY RAISED IN AN EARLIER ROUND — the pool `same_as` and\n"
         "`sibling_of` point into.\n"
         "A finding here was seen before; whether it is the same DEFECT as one\n"
         "below is what you are being asked. `last run` rows are the ones under\n"
         "LEFT OWED BY THE LAST RUN: naming one in `same_as` answers it.\n"
         (->> (concat (map (fn [{:keys [round id title swept made-by class-of repaired]
                                 {:keys [disposition authority]} :last}]
                             (str "  r" round " " id "  " title
                                  (when swept "  [swept]")
                                  (when made-by (str "  [made by r" made-by "'s repair]"))
                                  (when (and class-of (not= class-of id))
                                    (str "  [class of " class-of "]"))
                                  (when (and repaired (pos? repaired))
                                    (str "  [repaired " repaired "×]"))
                                  (when disposition
                                    (str "  (last ruled " (name disposition)
                                         (when authority (str ": " authority)) ")"))))
                           seen)
                      (map (fn [{:keys [id title disposition] :as row}]
                             (str "  last run " id "  " title
                                  (when disposition (str "  (ruled " (name disposition) ")"))
                                  (when-let [m (report/raised-mark row)] (str "  [" m "]"))))
                           inherited))
              (str/join "\n"))
         "\n\n")))

(defn- inherited-standing-block
  "What the last run of this workstream left standing — open, and handed to
   nobody — for this warden to restate or let go. Its `standing` answer replaces
   the list whole, so an item left out of it is that answer rather than a loss;
   and with no warden in a run the list is carried as it is, which is why the
   warden has to be the one to drop it."
  [standing]
  (when (seq standing)
    (str "LEFT STANDING BY THE LAST RUN OF THIS WORKSTREAM — not raised this run\n"
         "That run's warden knew these were open and could hand them to no one.\n"
         "Nothing since has answered them. Put each one that still holds into\n"
         "your `standing`, as it is or restated; leave out one this run's code\n"
         "shows is gone. Do not rule on them — they carry no id:\n"
         (->> standing
              (map (fn [{:keys [what why-no-finding]}]
                     (str "- " what
                          (when-not (str/blank? (str why-no-finding))
                            (str "\n    " why-no-finding))
                          "\n")))
              (apply str))
         "\n")))

(defn- inherited-block
  "What the last run of this workstream left owed and nothing in this run has
   answered, each under its own id, with how that run left it.

   The warden is the one reader that can answer a row: a reviewer is handed only
   the rows of its own layer and never a park, and cannot say that a finding it
   is raising is one of them. Without this, a park re-raised from the last run
   arrived with no history, was ruled `fix`, and cost a fixer and a round before
   the recurrence brake parked it again — while a row re-found under new wording
   was carried as owed beside the finding that repaired it.

   Optional per row, where a finding is not: a row nobody rules on stays owed,
   which is the honest reading of silence and is what makes leaving it cheap."
  [inherited]
  (when (seq inherited)
    (str "LEFT OWED BY THE LAST RUN OF THIS WORKSTREAM — inherited, not raised this run\n"
         "No finding of this run has answered these. A park among them is a\n"
         "question already put to a person, carried until one answers it —\n"
         "treat it as you would STILL PARKED above. For each row you can answer:\n"
         "- a finding below is the same defect: put this id in that finding's\n"
         "  `same_as`. Do not also rule on the row.\n"
         "- otherwise rule on it by its id in `findings`, like a finding: `fix`\n"
         "  hands it to its layer's fixer, `park` keeps it for a person, and a\n"
         "  settling ruling ends it — with the authority, as always.\n"
         "Leave out a row you have nothing to say about: it stays owed, and is\n"
         "counted open.\n"
         (->> inherited
              (map (fn [{:keys [id title where layer disposition because attempts handed]}]
                     (str "- " id "  " title
                          (when where (str "  (" where ")"))
                          (when layer (str "  [" layer "]"))
                          "\n    left " (if disposition (name disposition) "unruled")
                          (when (and attempts (pos? attempts))
                            (str " after " attempts
                                 (if (= 1 attempts) " landed repair" " landed repairs")))
                          (when handed ", its last repair unread")
                          (when-not (str/blank? (str because))
                            (str "\n    " because))
                          "\n")))
              (apply str))
         "\n")))

(defn- fixer-declines-block
  "The findings a fixer was handed, refused, and argued against — carried from
   the round it happened in, because nothing else carries it.

   A fixer that changes nothing leaves the finding at `:fix`, so the round after
   it re-derives the same repair from a fresh session and hands it to a fixer
   whose own refutation it has never read. One fixer refused a P1 with four
   hundred words out of the shipped bundle it had gone and read; the finding's
   disposition did not move, the words reached the loop's report and nothing else, and
   only a conflict ending the run stopped the next round paying for them again.

   Deliberately NOT called a decline in the text below. `declined` is a
   disposition the warden issues — a decision that the defect is real and this
   branch is shipping it — and a fixer refusing work it was handed has decided
   nothing. One word for both is how a warden comes to read this block as a
   ruling already made.

   A fixer that LANDED an edit can leave findings open too — a remedy it
   narrowed, a residual it could not finish, a finding it disputed beside a
   repair of another. Those are the second section, said whole with the fixer's
   own words per finding: counted as repaired they were re-found a round later
   by chance, and the warden, shown them only as a recurrence, parked a reasoned
   refusal as a failed repair."
  [declines standing]
  (let [{landed true unchanged false} (group-by (comp boolean :commit) declines)
        rows (fn [verb ds]
               (->> ds
                    (map (fn [{:keys [layer round findings account commit]}]
                            (str "- " (or layer "the branch") ", " verb " round " round
                                 (when commit (str " (landed " commit ")")) "\n"
                                 (->> findings
                                      (map (fn [{:keys [id title answer evidence]}]
                                             (str "    · " id " " title
                                                  (when answer
                                                    (str "\n      " (str/upper-case (name answer))
                                                         ": " evidence))
                                                  "\n")))
                                      (apply str))
                                 (when-not (str/blank? (str account))
                                   ;; An argument is the whole of what the warden
                                   ;; rules on; beside a landed edit the account
                                   ;; is mostly the repair, and the per-finding
                                   ;; words above are what it rules on.
                                   (if commit
                                     (str "  its account: "
                                          (account-excerpt account (count findings) standing) "\n")
                                     (str "  its argument: " account "\n"))))))
                    (apply str)))]
    (when (seq declines)
      (str
       (when (seq unchanged)
         (str "A FIXER WAS HANDED THESE AND CHANGED NOTHING\n"
              "It read the finding, refused to repair it, and said why. That is an\n"
              "argument, not a ruling: the finding is still open and nobody has\n"
              "answered it. Answer it now, by RULING on its id in `findings` even\n"
              "though no reviewer raised it this round — accept the argument and\n"
              "settle the finding, or rule it `fix` and say in `because` what the\n"
              "fixer missed. Accepting it in your `reason` settles nothing: the\n"
              "finding stays open on the ledger. Handing it back unchanged buys\n"
              "another refusal from the same session:\n"
              (rows "refused in" unchanged)
              "\n"))
       (when (seq landed)
         (str "A FIXER LANDED AN EDIT AND LEFT THESE OPEN\n"
              "Its edit is in the branch, and it said these findings are NOT repaired\n"
              "by it: a PARTIAL remedy it chose to narrow (the part it refused, and\n"
              "why), a RESIDUAL it could not finish, or one it disputes. None of\n"
              "them is a failed repair and none is a recurrence. RULE on each by its\n"
              "id in `findings`: accept the narrowing or the dispute and settle it,\n"
              "or rule `fix` and say in `because` what is still owed:\n"
              (rows "in" landed)
              "\n"))))))

(defn- refused-repairs-block
  "The repairs a fixer WROTE for these findings that the stack would not take —
   rebasing the layers above onto the edit conflicted, and the loop put it back.

   From the warden's seat a refused repair looks exactly like a defect no fixer
   could move: the same handle, the same `fix` ruling, no commit. Read that way
   it is ground (b) for a park, about a finding whose repair exists — in the
   operation log — and was stopped by the layer order rather than by the code.
   One warden, not shown this, wrote that no fixer account for a layer existed
   while the refused row held a 2.6 KB one naming the repair, the test that
   discriminates it and the REPL check.

   The facts only, and no remedy. What the loop does with a repair the cut
   refuses is a decision still open (FU-141), and a block telling the warden
   what to rule would be taking it. Headed PUT BACK rather than refused: the
   block beside it says a fixer refused, and one verb for two actors invites
   the warden to conflate them."
  [refused standing]
  (when (seq refused)
    (str "A FIXER REPAIRED THESE AND THE REPAIR WAS PUT BACK\n"
         "The edit was written, and rebasing the layers above it onto the edit\n"
         "conflicted with the changes named, so the loop put it back. The code\n"
         "is exactly what the reviewers read, and every finding under it is\n"
         "still true — not because a repair failed, but because it never reached\n"
         "the code. That is not ground (b). What is in question is the layer\n"
         "order, not the repair:\n"
         (->> refused
              (map (fn [{:keys [layer round conflicted findings account]}]
                     (str "- " (or layer "the branch") ", round " round
                          (when (seq conflicted)
                            (str ", conflicted " (str/join ", " conflicted)))
                          "\n"
                          (->> findings
                               (map (fn [{:keys [id title]}]
                                      (str "    · " id " " title "\n")))
                               (apply str))
                          (when-not (str/blank? (str account))
                            (str "  the fixer said of the edit that was put back: "
                                 (account-excerpt account (count findings) standing)
                                 "\n")))))
              (apply str))
         "\n")))

(defn- unstarted-block
  "The layers whose last fixer launch never started — see
   `nido.review.stages/unstarted-fixers` — and what that does and does not say
   about the findings they were handed.

   The warden is the reader weighing recurrence, and a finding handed to a
   process that never took a turn recurs looking exactly like one a fixer failed
   to move: same handle, same `:fix` ruling, no commit. Read that way it is
   ground (b) for a park about a defect nobody tried to repair. One run's
   wardens worked it out round after round from the absence of commits, in
   prose nothing read."
  [unstarted]
  (when (seq unstarted)
    (str "A FIXER WAS LAUNCHED FOR THESE AND NEVER STARTED\n"
         "claude refused the launch before the fixer took a turn, so no one has\n"
         "read these findings. They are untried, not resisted: that they are back\n"
         "is not a fix that failed, and it is not ground (b). Rule on them as you\n"
         "would a finding no fixer has seen. `fix` launches that layer again; if\n"
         "its fixer fails to start twice in a row the run stops on the machinery.\n"
         (->> unstarted
              (map (fn [{:keys [layer round exit-code findings]}]
                     (str "- " (or layer "the branch") ", round " round
                          (when (some? exit-code) (str " (exit " exit-code ")"))
                          ": " (str/join ", " (map :id findings)) "\n")))
              (apply str))
         "\n")))

(defn- fixer-accounts-block
  "Every repair this run landed and what the fixer said about it, addressed to
   the one reader that can place a sibling in a layer other than the one that
   landed the fix.

   A fixer under a sweep is ordered to fix its instance, audit the class, and
   NAME any sibling it may not touch — another layer's, or outside this change —
   in its final message. That message becomes the fix row's `:account`, and
   `prior-fixes-block` renders it to the next round's reviewer OF THE SAME
   LAYER, keyed by the label the fix landed under. So the one sentence in the
   account that is by construction about somewhere else is delivered to the only
   reader that cannot act on it. One run ended `clean` with two out-of-layer
   siblings named in a fix account, in a file another layer owned, read by
   nobody.

   The warden is the reader with the stack's file lists in front of it, so
   attributing a named path to a layer is its job here exactly as it is for a
   finding — and a sibling it can place, it PROMOTES: the `promote` entry becomes
   a finding of this round, ruled `fix` on that attribution, handed to the named
   layer's fixer, and holding that layer open whether or not the cache had its
   patch converged.

   That does not make the warden a reviewer, and the bound is what keeps the rest
   of the loop's accounting true. A promotion's REPORTER is the fixer: it read
   the code, made the repair the sibling survived, and diagnosed the sibling in
   its own account. What the warden adds is the one thing the fixer could not —
   which layer the path belongs to. A defect no account named is not promotable,
   and neither is one no layer can be found for; those go in `standing`, the
   slot that says what is open and is not being handed to anyone.

   The accounts were already in the warden's prompt before this block, whole and
   unlabelled, inside the `pr-str` of the round history: present in the bytes
   and absent from anything that told the warden they existed or what a fixer is
   ordered to put in them."
  [accounts standing]
  (when (seq accounts)
    (str "WHAT THE FIXERS SAID ABOUT THE REPAIRS THEY LANDED\n"
         "A fixer told to SWEEP is ordered to fix its instance, audit the class,\n"
         "and NAME any sibling it may not touch — another layer's, or outside\n"
         "this change — in its account. The reviewer that reads an account next\n"
         "round is the one reviewing the layer the fix landed on, so a sibling\n"
         "somewhere else reaches nobody who can go and look. You hold the file\n"
         "lists; you are that reader:\n"
         (->> accounts
              (map (fn [{:keys [layer round commit findings account]}]
                     (str "- " (or layer "the branch") ", round " round
                          (when commit (str ", landed " commit))
                          (when (seq findings) " — handed:") "\n"
                          (apply str (map handed-line findings))
                          (when-not (str/blank? (str account))
                            (str "  the fixer says: "
                                 (account-excerpt account (count findings) standing)
                                 "\n")))))
              (str/join "\n"))
         "\n"
         "These are CLAIMS about code a fixer edited, not a record of the tree.\n"
         "A fixer is told not to commit — the engine commits after it — so an\n"
         "account saying nothing is committed is expected, not a discrepancy.\n"
         "Two uses. When a finding below sits where an account says a repair did\n"
         "not reach, that is the same open work and it belongs to the layer whose\n"
         "files hold those lines — say so in `because`.\n"
         "And a sibling named here and never repaired is open work with no\n"
         "finding behind it: no reviewer raised it, and none will until one\n"
         "happens to read that file again — a `SIBLING <file>:<line>` line is a\n"
         "fixer naming exactly that, whole. PROMOTE it. Each `promote` entry\n"
         "becomes a finding of THIS round, ruled `fix` on the layer you name and\n"
         "handed to that layer's fixer — and it holds that layer open even if no\n"
         "reviewer read it this round because its patch was already converged,\n"
         "which is where a surviving sibling usually is.\n"
         "A site an account says it examined and LEFT ALONE as outside the\n"
         "sweep's class is named too. Rule it against the invariant the class\n"
         "breaks, not against the words the sweep was ordered in: where the\n"
         "invariant covers it, it is a sibling and you promote it.\n"
         "Promote only what an account above NAMED and you can place. The fixer\n"
         "read the code and diagnosed it; you are supplying the layer. A defect\n"
         "you inferred yourself is not a promotion — everything else here was\n"
         "read off code by something that read the code.\n"
         "Do not promote what a finding below already reports: rule that one.\n"
         "Promoting is deciding there IS work, so it overrides `stop` in the same\n"
         "answer — say `continue`.\n"
         "What you cannot place goes in `standing`. A promotion is work; that\n"
         "list is what is open and being handed to nobody.\n\n")))

(defn- set-aside-block
  "What this round's reviewers saw and judged below the bar for a finding,
   offered to the warden for promotion against the design — or nil when there
   is none, or no design to hold it against.

   A reviewer is deliberately not shown the record's rejected alternatives (see
   `design-yardstick-block`), so code built the way a rejection refused can read
   to it as having no concrete impact, and it sets the observation aside. The
   warden holds the rejections and the claims both. Left to the verdict pass,
   which reads every set-aside after the last round, such an observation reached
   a reader only once no fixer was left to act on it, and became the verdict's
   pressure on a design the code had quietly departed from.

   The bound is the design: one that departs from nothing in it stays set aside,
   so this is not a second, lower bar for findings."
  [rows design]
  (when (and design (seq rows))
    (str "SEEN AND SET ASIDE BY A REVIEWER THIS ROUND — below its bar for a\n"
         "finding, with why:\n"
         (->> rows
              (map (fn [{:keys [layer observation why where]}]
                     (str "- " (or layer "the branch")
                          (when where (str " (at " where ")"))
                          ": " observation
                          (when-not (str/blank? (str why)) (str " — set aside: " why)) "\n")))
              (apply str))
         "A reviewer is not shown the design's rejected alternatives, so code built\n"
         "the way a rejection refused can read to it as having no concrete impact.\n"
         "You hold the design above. Where one of these is the code departing from\n"
         "a claim, or doing what a rejected alternative refused — the reason the\n"
         "rejection gives is its impact — PROMOTE it, naming the claim or the\n"
         "rejection in `because`, so a fixer repairs it while the run still has\n"
         "rounds. After the last round it reaches only the verdict, and no fixer.\n"
         "One that departs from nothing the design says STAYS set aside: this is\n"
         "not a second bar for findings. Do not promote what a finding below\n"
         "already reports.\n\n")))

(defn ^{:malli/schema [:=> [:cat :map] :string]}
  warden-prompt
  "Build the warden prompt. The warden is the only thing in the loop with a
   view across layers, so attribution — which layer a finding BELONGS to, as
   against which one reported it — is its job and nothing else's.

   Report-only (no tools): everything it reasons from is inlined here. That is
   deliberate and load-bearing. It is the component that decides to interrupt a
   human, so its inputs have to be reconstructable from the report afterwards.

   `standing` is the other thing only this reader can answer, and it is a report
   rather than a dispatch: what it knows to be open that this round is handing
   to nobody. It is asked for on every answer, not only on a `stop`, because the
   round that turns out to be the last one is not knowable while it is running."
  [{:keys [findings history design stance toc cited answered seen parked inherited
           inherited-standing fix-outcomes round set-aside]}]
  ;; A branch with no layers is reviewed flat, and there is then no layer label
  ;; for a finding to be attributed to. Asked for one anyway, the warden supplied
  ;; the only stack-shaped thing it had — a file path — on every ruling of the
  ;; run, and the loop absorbed the nonsense silently. Asking only where an
  ;; answer exists is cheaper than validating one that never should have been
  ;; requested.
  (let [layered? (boolean (seq toc))
        ;; `nido.review.stages/fix-outcomes`, whole. Each outcome gets a block of
        ;; its own because each asks something different of the warden — place
        ;; a sibling, answer an argument, see that a repair exists, see that no
        ;; one looked. An outcome given no block here reaches the warden only as
        ;; a missing commit, which is the misreading every one of them is for.
        {fixer-accounts :landed fixer-declines :declined
         refused :refused unstarted :unstarted} (group-by :outcome fix-outcomes)
        ;; Every standing item this warden is carrying — the last run's and
        ;; each earlier round's of this one. A fixer account's section one of
        ;; them cites is shown whole: see `account-excerpt`.
        carried (->> (concat inherited-standing
                             (mapcat #(get-in % [:warden :standing]) history))
                     (map (fn [{:keys [what why-no-finding]}]
                            (str what " " why-no-finding))))
        ;; What a promotion can be read out of: a fixer's account, or a
        ;; reviewer's set-aside the design can be held against.
        aside (when design (seq set-aside))]
   (str
   "You are the WARDEN of an automated code-review loop over "
   (if layered? "a STACK of layers.\n" "a single unlayered branch.\n")
   (if layered?
     "You are the only reader with a view across all of them.\n\n"
     "There are no layers: the branch was reviewed flat.\n\n")
   ;; Said in the text and not only known to the launch, because the model is
   ;; never told its tool list is empty except by being refused. Wardens left to
   ;; find out wrote Bash and Grep calls as text: one exhausted the CLI's retry
   ;; and lost the round, two looped for fifteen minutes to the output cap, and
   ;; one invented the grep output and filed it in `standing` as fact.
   "YOU HOLD NO TOOLS. You cannot read a file, run a command or search the\n"
   "code: everything you can rule from is inlined in this prompt, and nothing\n"
   "else is. A tool call written as text runs nothing — it costs the round, or\n"
   "you end up ruling on output you wrote yourself. Where a ruling turns on\n"
   "code that is not inlined here, rule on what is, say so in `because`, and put\n"
   "the fact you could not settle in `standing` as unverifiable.\n\n"
   "Return EXACTLY one fenced ```json block and nothing else — no tool calls,\n"
   "no prose after it — matching:\n"
   "{\"decision\": \"continue|stop|escalate\",\n"
   " \"reason\": \"...\",\n"
   " \"standing\": [{\"what\": \"<one open item, in a sentence>\",\n"
   "               \"why_no_finding\": \"<why this round is handing it to\n"
   "                                     nobody>\"}],\n"
   " \"findings\": [{\"id\": \"<finding id>\",\n"
   "               \"same_as\": \"<id of the earlier-round finding this is the\n"
   "                             same defect as, or null>\",\n"
   "               \"sibling_of\": \"<id of the earlier-round finding whose CLASS\n"
   "                             this is a different member of, or null>\",\n"
   "               \"introduced_by_round\": <the earlier round whose REPAIR\n"
   "                             created this defect, or null when the branch\n"
   "                             arrived with it>,\n"
   (if layered?
     (str "               \"owner_layer\": \"<layer label from the stack below>\",\n"
          "               \"repair_files\": [\"<absolute path of each file the\n"
          "                             repair edits, when that is not only the\n"
          "                             finding's own file>\"],\n")
     "")
   "               \"disposition\": \""
   (clojure.string/join "|" (map (comp name :disposition) disposition-vocabulary))
   "\",\n"
   "               \"authority\": \""
   (clojure.string/join "|" (values-for :authority))
   "\",\n"
   "               \"of\": \"<the claim a deviation departs from>\",\n"
   "               \"duplicate_of\": \"<id of the finding in this round a\n"
   "                                  duplicate close repeats>\",\n"
   ;; The criterion rides on the field rather than in the SWEEP section below,
   ;; because `sweep` is the one field a warden can answer without deciding: an
   ;; omitted boolean is `false`, so the default is a ruling nobody made. Two
   ;; runs paid for that — one warden wrote a `because` granting a sweep and
   ;; emitted the field false, another withheld a sweep on the ground that no
   ;; sibling was named yet and spent a whole round on the sibling.
   "               \"sweep\": <true when the layer's claim could fail this same\n"
   "                         way at another site — a question about the\n"
   "                         defect's CLASS, not about whether a sibling is\n"
   "                         already named. Unsure is true: a needless sweep\n"
   "                         costs one fixer some reading, a missed one costs\n"
   "                         a round>,\n"
   "               \"because\": \"<one sentence>\"}]"
   ;; Offered only when there is an account to promote OUT OF. The field's whole
   ;; premise is that a fixer read the code and named what its repair did not
   ;; reach; with no accounts in front of it there is no such reader, and a
   ;; warden given the field anyway would be being invited to invent findings.
   (if (or (seq fixer-accounts) aside)
     (str ",\n"
          " \"promote\": [{\"title\": \"<the defect, as a finding title>\",\n"
          "              \"file\": \"<absolute path>\", \"line\": <line or null>,\n"
          "              \"priority\": <1|2|3>,\n"
          (if layered?
            "              \"owner_layer\": \"<layer label from the stack below>\",\n"
            "")
          "              \"body\": \"<what is wrong there, for the fixer>\",\n"
          "              \"same_as\": \"<as on a finding, or null>\",\n"
          "              \"sibling_of\": \"<as on a finding, or null>\",\n"
          "              \"sweep\": <as on a finding>,\n"
          "              \"because\": \"<which account or set-aside named it, and why it\n"
          "                          stands>\"}]}\n"
          "Empty unless "
          (str/join " or "
                    (cond-> []
                      (seq fixer-accounts) (conj "an account under WHAT THE FIXERS SAID")
                      aside                (conj "a row under SEEN AND SET ASIDE")))
          " names a defect\n"
          "no finding below covers; that section says when to fill it.\n")
     "}\n")
   "Every finding below must appear exactly once.\n"
   (when (seq parked)
     (str "A row under STILL PARKED may appear too, by its id, only to close it\n"
          "as `absent-at-head` — see that section.\n"))
   (when (seq inherited)
     (str "A row under LEFT OWED BY THE LAST RUN may appear too, by its id — see\n"
          "that section.\n"))
   (when (seq fixer-declines)
     (str "So may a finding under A FIXER WAS HANDED THESE AND CHANGED NOTHING\n"
          "or A FIXER LANDED AN EDIT AND LEFT THESE OPEN, by its id — see that\n"
          "section.\n"))
   "\n"
   "DECISION:\n"
   "- continue: something is worth fixing now.\n"
   "- stop: nothing left worth fixing; remaining items are nits.\n"
   "- escalate: a finding CONTRADICTS A NAMED INVARIANT of the design below —\n"
   "  the design is in question, not its execution. Name the invariant in your\n"
   "  reason. Do not escalate because a finding merely feels fundamental.\n\n"
   "STANDING — what you know is open and are handing to nobody\n"
   "One entry for each: a sibling an account named that you could not place, a\n"
   "defect a round's history shows and no reviewer raised, anything about the\n"
   "branch you would want a person to see before it lands. `why_no_finding` is\n"
   "why this round is not acting on it — outside the change, no layer owns it,\n"
   "not a fixer's work, or unverifiable from what is inlined here.\n"
   "Name in `what` the source the item rests on: a finding id, or a fixer's\n"
   "account by its layer and round. You hold nothing else, so an item with no\n"
   "source here is one you have no way to know.\n"
   "Put it HERE, not in your `reason`. This list is carried onto the\n"
   "workstream's ledger, which outlives this run's directory; the reason is not,\n"
   "and one run's ten items reached nobody because they were prose.\n"
   "State it whole every round, not the difference since the last one: the round\n"
   "that ends the run is the one that is read, and nothing else in the loop can\n"
   "retract an item you named earlier or restate one you dropped.\n"
   "Empty is an answer, and it is the answer for most rounds.\n\n"
   (if-not layered?
     (str "PER FINDING — there is no owner_layer to give and the field is not in\n"
          "the shape above. Do not invent one, and do not put a file path where a\n"
          "layer label would go: a flat branch has exactly one place a defect can\n"
          "live, and naming it adds nothing.\n\n")
     (str
      "PER FINDING — owner_layer first. It is the layer the fixer will work on.\n"
      "It is NOT the layer that caused the defect: it is the layer whose fixer\n"
      "may WRITE the repair. Every fixer is told that a file any layer above its\n"
      "own touches is not its to edit — the layers above are rebased onto its\n"
      "fix, and a conflict there rolls the whole attempt back. So own a repair\n"
      "at the HIGHEST layer touching every file it must edit, even where the\n"
      "cause sits lower, and say so in `because`. The loop moves a lower owner\n"
      "up to the highest layer touching where the repair is written: the files\n"
      "in `repair_files`, or the reviewer's where you give none, or else the\n"
      "finding's own file. So when the repair edits another file — a test, a\n"
      "caller — name every file it edits there, the finding's own included when\n"
      "it is edited too; otherwise the loop places the repair by its symptom.\n"
      "A reviewer's are placed for you under WHERE THE CITED FILES LIVE; any\n"
      "other you place from the stack map's file lists. That the edit lives\n"
      "in another layer's file is a reason to move owner_layer, never a ground\n"
      "for `park`. A finding you move UP onto a layer whose own head already\n"
      "holds the remedy is not `fix`: it is a broken intermediate, a `deviation`\n"
      "against the claim of the layer that reported it.\n"
      "A `fix` you own ABOVE the layer that reported it leaves that layer's tip\n"
      "holding the defect; the loop records that broken intermediate against the\n"
      "reporting layer itself, so rule the repair and not a second deviation.\n"
      "A finding from the `stack` pass exists only in the COMPOSITION of layers,\n"
      "and names the ones it spans after `across`. Use them:\n"
      "assign it to the HIGHEST layer involved, because that is the first point in\n"
      "the stack at which the defect actually exists; every layer below it is\n"
      "individually fine. A `stack` finding that spans only ONE layer is by its own\n"
      "account not a composition defect — that layer's own review holds it, so\n"
      "close it `duplicate` unless nothing from that layer reported it.\n"
      "That rule is for ONE layer and stops there. A `stack` finding spanning TWO\n"
      "OR MORE layers is a claim about the cut, and it stays one even when the\n"
      "repair it suggests is already being made somewhere: the remedy can be a\n"
      "duplicate while the observation is not. Do not close it `duplicate` — the\n"
      "close absorbs the only cut-level signal the round produced, and a run can\n"
      "converge having silently discarded the finding that mattered most. Rule on\n"
      "the observation itself: `deviation` against the claim it departs from, or\n"
      "`park` when it contradicts a named invariant. Either leaves a human\n"
      "something to read.\n\n"))
   "SWEEP — what it buys, and what your sentence has to match\n"
   "The criterion is on the field above; this is what turns on it. The fixer is\n"
   "otherwise told to make the minimal change, so it repairs the one line it was\n"
   "handed and the next round finds the next instance — ten rounds for ten\n"
   "instances of one defect. With `sweep` it fixes this one and then audits for\n"
   "the rest. You are the reader that sees the class; nothing else can.\n"
   "`sweep` and `because` are one ruling. The fixer is told to sweep by the\n"
   "FIELD — your sentence is not read for it — so a `because` that says the\n"
   "fixer should audit for siblings, over a field that says false, orders\n"
   "nothing and leaves the class open with an account claiming it was closed.\n"
   "Name the class as the INVARIANT the defect breaks, quoted — and where\n"
   "more than one governs the sites it reaches, the WIDEST of them. Never\n"
   "as the mechanism the instance showed, its surface change, or the input\n"
   "that triggered it: \"audit every check constraint\" and \"tests of\n"
   "functions whose arity changed\" are each one road into a class, and the\n"
   "fixer searches exactly the road you name, declares no siblings left, and\n"
   "the next round finds the member on the road beside it. With no design\n"
   "record, state the rule every member breaks, not where this one sits.\n"
   "A class of the shape \"X keyed more coarsely than key K\" has K as a\n"
   "member too. Order the sweep to ask whether K covers everything its\n"
   "consumer depends on, not only to bring the coarser keys up to K: a\n"
   "sweep that takes K as complete re-keys every gate onto the same gap.\n\n"
   "FIX ACROSS A BOUNDARY — check the remedy, not only the defect\n"
   "A `fix` whose remedy moves code from one stratum to another, or across\n"
   "a band of the project's declared design, satisfies the claim the finding\n"
   "cites and can break another one the record makes. Before ruling it, hold\n"
   "the REMEDY against every claim of the design below. If it breaks one,\n"
   "it is not a repair: `park` it on ground (a), naming both claims — the\n"
   "design is in tension with itself, and a fixer told to resolve that\n"
   "picks a side that the next round reports as the opposite defect.\n\n"
   "SAME_AS — is this a defect we have already seen?\n"
   "A reviewer starts fresh every round and writes its own words, so one defect\n"
   "comes back under a new title, at a line the last round's fixes moved. You are\n"
   "the only reader who sees this round beside every earlier one, so recognising\n"
   "it is yours. When a finding below is the SAME DEFECT as one already seen —\n"
   "not merely similar, not merely the same file — put that earlier id in\n"
   "`same_as`. Otherwise null.\n"
   "A ruling whose `because` says it repeats, re-reports or is the same as an\n"
   "earlier id CARRIES that id in `same_as`. Said only in prose, the repeat\n"
   "keeps its own id and is counted as a second defect: the loop reads\n"
   "identity from the field, never from your sentence.\n"
   "This is what lets the loop tell a defect it cannot move from a run that is\n"
   "still making progress. Guessing costs more than leaving it null: two defects\n"
   "welded together are reported as one, and the second is never fixed.\n\n"
   "SIBLING_OF — is this another member of a class already swept?\n"
   "A different defect — not `same_as` — that breaks the same invariant in\n"
   "the same way as an earlier finding you ruled a sweep for: a sibling that\n"
   "sweep's account named or left alone, one the sweep should have reached,\n"
   "or one a swept repair wrote in the same function. Put the earlier id in\n"
   "`sibling_of`. Unlike `same_as` it welds nothing: both defects stay open\n"
   "and both are fixed. What it changes is the remedy — the loop tells the\n"
   "fixer of a class that came back to change what its members are derived\n"
   "from rather than enumerate them again. Null when nothing earlier was\n"
   "swept for this class, and always null beside a `same_as`.\n\n"
   "INTRODUCED_BY_ROUND — did the loop make this defect?\n"
   (when round (str "This is round " round ".\n"))
   "A NEW defect — not `same_as` anything — can be one an earlier round's fixer\n"
   "created: a repair that moved where a resource is opened relative to the\n"
   "scope that closes it, and left some exit of that scope leaking. When the\n"
   "history shows a fix in round N changing the very lines this finding is\n"
   "about, and the defect is what that change did rather than what it failed\n"
   "to reach, put N here and say so in `because`. Otherwise null — including\n"
   "for a recurrence, which the branch had before any fixer touched it.\n"
   "The run counts what it settled with and without these, so a run whose\n"
   "repairs kept breaking what they touched does not read as one that found\n"
   "more.\n"
   "A defect a repair wrote is the sweep's class when that repair was swept\n"
   "and it breaks the same invariant: give it `sibling_of` as well. The loop\n"
   "already reads that from the round number, so the link only has to be\n"
   "right, not remembered.\n"
   "The loop counts these links. A finding whose class already has "
   (get {1 "one" 2 "two" 3 "three" 4 "four"} loop/class-history-members) " swept\n"
   "members, or that a repair wrote while repairing a defect a repair wrote,\n"
   "is escalated as a question about the design whatever you rule it.\n\n"
   (disposition-block)
   "Each finding carries a reach the reviewer assigned, and the reviewer was\n"
   "holding the same design record you are: local (the design settles it and the\n"
   "code departs from it), structural (the design is SILENT here — a question\n"
   "about where a boundary sits that nothing stated answers), or unclear. It is\n"
   "not a severity.\n"
   "A structural finding is where park and recut live, and it is the one you\n"
   "must NOT hand to a fixer when it contradicts an invariant below: patching a\n"
   "design question makes it disappear without anyone deciding it.\n"
   "A finding may also carry CONTRADICTS — the invariant the reviewer says the\n"
   "code departs from, quoted from the same list you hold. That is a CLAIM and\n"
   "not a ruling: the reviewer read the code against the clause, which is the one\n"
   "reading you cannot redo, but whether the departure is real and what follows\n"
   "from it are yours. Check it against the list; a citation that quotes no\n"
   "clause on it is a paraphrase and licenses nothing.\n"
   "The two are different answers and not alternatives. CONTRADICTS says the\n"
   "design SPEAKS and the code disagrees — your park ground (a), where the\n"
   "question is whether the design stands. `structural` with no citation says the\n"
   "design is SILENT, and nothing in the record answers it: that is ground (c)\n"
   "shaped like a boundary question, and handing it to a fixer asks for a minimal\n"
   "edit to a hole in the design.\n\n"
   (if design
     (str (design-block design) "\n")
     (str "No design record on this workstream. Weigh the findings on their own\n"
          "merits, and do NOT park anything for contradicting an invariant: with\n"
          "no stated invariant there is nothing for a finding to contradict.\n"
          "Park on RECURRENCE still applies — it rests on this run's history,\n"
          "which you have, and not on any record. So does park on NO MOVE:\n"
          "it rests on the finding's own kind. Ground (a) is the only one\n"
          "the record was carrying, so a boundary question the loop cannot\n"
          "move is still a park here — not a `deviation`, which would\n"
          "settle it and report nothing remaining.\n"
          "A `structural` finding with no `kind` is not a fixer's here either: with\n"
          "no design to weigh it against it is a question for the person who chose\n"
          "to run without one. Park it; a `fix` ruling on one is parked for you.\n"
          "The RECUT kinds above are still `recut`, and the kinds listed as NOT A\n"
          "FIXER'S WORK are still not a fixer's — neither case turns on the\n"
          "design record.\n\n"))
   (when stance (str (stance-block stance) "\n"))
   (when-let [t (toc-block toc)] (str t "\n"))
   (cited-block cited)
   (when (and design (seq toc))
     (str "A BRIEF THAT DEFERS AN INVARIANT\n"
          "Hold each layer's `out of scope` above against the design's claims. One\n"
          "naming the subject of a claim that holds ALWAYS — not one marked ON\n"
          "COMPLETION — defers what the design says must already be true, and\n"
          "every reviewer is told out of scope is a prohibition, so the run reads\n"
          "clean while the claim is broken. Put each in `standing`, naming the\n"
          "layer and quoting the claim: a person narrows the claim or marks it\n"
          "ON COMPLETION with a seam naming what closes it. Do not fix it and do\n"
          "not park it; it is neither code nor a finding.\n\n"))
   (answered-block answered)
   (when (seq parked)
     ;; A park is never raised again — that is what a park IS — so it leaves the
     ;; findings the moment the reviewer stops mentioning it and the next warden
     ;; has no idea it exists. Fifteen rounds re-adjudicated one cut from
     ;; scratch, with prose minutes as the only memory.
     ;;
     ;; "Parked" rather than "you parked": a recut the reshape stage refused
     ;; lands here too. Its finding was withheld from the fixers on the warden's
     ;; own ruling and then had no path at all, which is the state a park
     ;; describes whoever put it in that state.
     (str "STILL PARKED, FROM EARLIER ROUNDS OF THIS RUN\n"
          "No one has answered these — you parked them, or the loop refused the\n"
          "recut they asked for and has no other move. They are open. Do not\n"
          "re-adjudicate them from scratch, and do not treat their absence from\n"
          "this round's findings as resolution — nothing raises a park twice.\n"
          "One whose defect a later repair removed is not a question any more.\n"
          "Where a fixer's account below, or a finding's text, says the code at\n"
          "head no longer holds it, rule on it by its id in `findings`: `closed`,\n"
          "authority `absent-at-head`, citing in `because` the account (its layer\n"
          "and round) or the finding, and the place it names. That is the only\n"
          "ruling a row here takes. Without such a source, or where the question\n"
          "outlives the code it was raised on, leave the row out: it stays open.\n"
          "If a finding below is the same defect, rule that finding with this id\n"
          "in its `same_as` instead:\n"
          (->> parked
               (map (fn [p] (str "- " (:id p) "  since round " (:since p) ": " (:title p)
                                 (when-let [b (:because p)] (str "\n    " b)) "\n")))
               (apply str))
          "\n"))
   (inherited-block inherited)
   (inherited-standing-block inherited-standing)
   (fixer-declines-block fixer-declines carried)
   (refused-repairs-block refused carried)
   (unstarted-block unstarted)
   (fixer-accounts-block fixer-accounts carried)
   (set-aside-block set-aside design)
   (seen-block seen inherited)
   "History of prior rounds (findings + what was fixed):\n"
   (pr-str history) "\n\n"
   "THIS ROUND'S FINDINGS:\n\n"
   (findings-list findings))))
