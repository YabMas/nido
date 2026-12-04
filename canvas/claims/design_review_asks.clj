(ns canvas.claims.design-review-asks
  "The claims the design-review asking design commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :about the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.review.record :as record]
            [canvas.core.buffer :as buffer]))

(Claim loop-owns-the-ask
  "The review loop alone decides whether a design question reaches the person and in what words: a run puts at most one blocker to the person, at the point it stops for them, and the conductor and the driver relay that blocker unchanged. The conductor's half is one of the Rules on asking the person that every conductor turn is told, the generic brief's and a drain's brief alike: a design run's question reaches the person only on that run's blocker, and an ask a unit raises over it is returned naming the blocker, never answered or raised."
  {:about [record/review-record buffer/brief buffer/conductor-spec-fn] :evidence "round"})

(Claim person-findings-weighed
  "Every finding a design decision routes to the person carries a weight, :invalidating or :detail. Invalidating is a finding whose answer could discard or re-scope the design beyond the claim it is filed on: it questions the goal the design serves, its relation to the baseline, a decomposition it rests on or its standing. Every other person-bound finding is :detail. A person-bound finding the judge left unweighed is read :invalidating and marked :weight-missing, and where the two readings of one ask disagree the heavier weight stands. The amend stage appends no decision of its own: what it holds for the person reaches a decision only as a question of the run's chain, weighed by the judge that next keeps it."
  {:about [record/parse-design-decision record/design-decision!] :evidence "round"})

(Claim invalidating-stops-the-run
  "A decision holding an invalidating person-bound finding ends its run at that round: no amender is launched after it, whatever derivable findings the round also made. The run ends asking whatever its stop's reconciled set keeps for the person. Where the person's own earlier answers settle every question of the stop, or order it to the amender, nothing is left to ask: the run ends at that round with no blocker, its ordered questions recorded for the next run's amender, because the goal's stop rule drops what the person already answered and its replay line accepts that such a round asks the person its one uncovered question or nothing."
  {:about [record/design-decision!] :evidence "round"})

(Claim detail-never-interrupts
  "A decision whose person-bound findings are all detail does not stop the run: it hands its derivable findings to the amender and carries its questions in the run's chain. No blocker is appended while a run runs. A run stops for the person at a round, and only at one that meets one of these stops: its decision holds an invalidating finding; it holds questions and no derivable finding, or a derivable finding that is disputed; the design would proceed but for open questions; or the run's budget, wall clock or iteration cap ends it with questions open. A round meeting none of them goes on, to the amender or to its next round or proceeding; what a stop leads to is as one-reconciled-ask states. The amend stage stops the run for no person's decision: a line it cannot repair — one the amender names out of reach, or a move a guard holds for the person — joins the run's chain as a question, and the run goes on to its next round's judge, which keeps or settles it."
  {:about [record/design-decision!] :evidence "round"})

(Claim one-reconciled-ask
  "When a run stops for the person, every question its chain still holds is reconciled as one set against what the person has said (answered) before anything reaches them: each question is settled, ordered to the amender as applying a person's answer it names, or kept; kept questions about the same decision become one. A reconciling read that yields no reconciled set is read once more. The stop's outcome follows from its kind, that result and whether the run may go on — its budget, wall clock and iteration cap not reached — taken in this order. Two reads yielding no set put every question the chain still holds to the person as one blocker marked :unreconciled true, one :questions entry per question, its card saying they were not cleaned up and may repeat one the person answered or ask one decision twice, as the person chose at entry 37; the run ends asking. A stop on an invalidating finding launches no amender, whatever the read yields. A stop of any other kind whose reconciled set orders a question to the amender while the run may go on goes back to amend instead of stopping: it appends no blocker, and its kept questions stay in the run's chain. Every other stop with a reconciled set is settled thus. Ordered questions it does not amend are recorded on its decision under :ordered-questions, one {:id <question> :answer <seq>} each, and are not asked; the next run over that design hands them to its amender as its first step, before any standing-ask stop. A reconciled set that keeps questions is put to the person as one blocker, one :questions entry per kept entry, and the run ends asking. A reconciled set that keeps none appends no blocker: an invalidating stop ends its run at that round; any other stop goes on, or ends, as its round would with no question open."
  {:about [record/reconcile-asks record/design-decision!] :evidence "round"})

(Claim answered-never-reposed
  "A question the person has answered is not put to them again, but on a blocker the reconciling read could not clean up — one-reconciled-ask's blocker marked :unreconciled, which the person chose at entry 37 to receive with that risk named on its card — and every settlement names the person's entry that answers it. A question left out of the blocker as answered is recorded under the decision's :settled-questions in one shape, {:id <question> :source :judge|:reconciled :settled-by <seq> :by <text>? :applied-in <seq>?}, :settled-by on every entry: the person's entry that answers the question — a design they wrote, an answered blocker, an approval or a note, whether written before or after the question was posed — and :applied-in, where the question is settled because the design now carries a change applying that answer, the design entry carrying it. A judge's :repeats tag names as :settled-by the entry that answered the question it repeats. A judge's settlement or tag that names no person's entry settles nothing: the question stays in the chain, and reconcile-asks names the entry that settles it or keeps it. A person's note is read as their words like any other reply."
  {:about [record/reconcile-asks record/answered] :evidence "round"})

(Claim grant-holds-what-was-decided
  "A grant holds what the person decided: an approval holds the claims its note does not name, and a design a person writes holds only the clauses it added or changed against the design it supersedes. Recording an answer does not hold the rest of the claims its question was about."
  {:about [record/answered] :evidence "round"})

(Claim held-changes-declared-and-judged
  "An amendment may change a grant-held clause when it declares the change as keeping the clause's meaning or as applying a person's answer it names. A declaration is one tagged entry per changed held clause under the amended design's :held-changes, {:clause <claim>#<n> :as :keeps-meaning} or {:clause <claim>#<n> :as :applies-answer :answer <seq>}, parsed by design-guard-refusal. An undeclared change to a held clause is not appended and is not put to the person: the guard refuses it back to the amender, naming the clause, to declare it or undo it, and a clause still undeclared after that is put back and stays the amender's finding. The next round's judge rules each declaration; one it refutes puts the clause back, and only a ruling that the change alters what the person granted makes it a question, weighed like any other."
  {:about [record/design-guard-refusal record/design-amend-prompt] :evidence "round"})

(Claim answers-order-amendments
  "The judge's prompt says that where a person's answer orders a change to a claim a grant holds, the finding is the amender's, citing that answer, and is asked only where the change goes beyond what the answer ordered."
  {:about [record/design-prompt] :evidence "round"})

(Claim lists-stated-as-classes
  "The judge and amender prompts, and /design, treat a member missing from an inventory whose class is unchanged as a derivable repair — add the member, or restate the inventory as the class it stands for — and never as an invalidating finding; /design tells authors to state the class, with the law that checks it where one can, rather than enumerate its cases."
  {:about [record/design-prompt record/design-amend-prompt] :evidence "round"})

(Claim acceptance-on-fixture-ledgers
  "The change lands with tests on fixture ledgers covering each other claim of this record, among them a replay of ws-20261203-c4f31e entry 35's decision round — its design, entry 32, with the person's settlements recorded before entry 35 — fed entry 35's recorded decision as its judge's answer (its item (4)'s finding, a launcher missing from an inventory whose class is unchanged, weighed :detail; its other unweighed findings read :invalidating) and a fixture reconciling read, that asks the person at most its question (1) and records its items (2), (3) and (4) under :ordered-questions, followed by the next run over that design, fed a fixture amender, and that run's amender applies (2), (3) and (4) with no person's answer recorded between; a live re-run of those two runs over the same entries, their judges, reconciling read and amender run by nido, does the same before landing; and bb nido:test passes."
  {:about [record/review-record] :evidence "round"})
