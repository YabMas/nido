(ns canvas.claims.landing
  "The claims the landing design commits nido to: a landing with no pull request is recorded as
   a :merged naming its commit, completed once however often its recording is run.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the modules
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.report :refer [coordinator-report]]
            [canvas.tasks.nido-land :refer [nido-land]]
            [canvas.coordinator.reading.standing :refer [reading-standing]]
            [canvas.coordinator.record.workstream :refer [append-entry! record-workstream]]))

(Claim landing-names-what-it-landed-as
  "A :merged landing names what it landed as — the pull request a merge carried, or the commit main was fast-forwarded to, exactly one of the two — and can cite the design whose work it carries; when it must is the append's to say [landing-cites-the-design-it-was-made-under]. A landing written naming a pull request reads as it did."
  {:evidence "round" :owner coordinator-report :reads [coordinator-report] :kind "guarantee" :source "judged"})

(Claim landing-cites-the-design-it-was-made-under
  "The append refuses a :merged citing no design where the workstream's current generation holds one, unless a person deactivated nido's recipe on the workstream, and refuses one whose cited design is no :design entry of its ledger. A workstream whose generation holds none has nothing for its :merged to cite."
  {:evidence "round" :owner record-workstream :reads [append-entry! record-workstream] :kind "guarantee" :source "judged"})

(Claim landing-recorded-by-the-gate
  "bb nido:land:record records a landing only for the commit it is given — the one nido:land's gate pushed — else the worktree's own tip, once origin's main holds that commit, and, where record-standing's governing-design gives the workstream a design, only while that design stands. A workstream it gives none — one with no design, or one a person deactivated nido's recipe on, the recipe having written its design — is held to none, and its :merged names none. On a workstream still open it attempts once to append a :merged naming that commit, and the design where there is one, through `append-entry-once!` with that commit as the entry's identity — so a :merged an earlier run's append committed without that run learning it is not written again, and none is appended when one already names that commit — and then closes the workstream, in the order landing-closes-by-plan gives both landing paths. Its outcome is one contract, which its entry point exits with: non-zero, naming its way out, when it cannot show the landing eligible — whether or not the workstream is already closed — or the close fails; zero once the close is made, whether or not the best-effort :merged was appended, and for a landing it can show eligible on a workstream already closed, where it writes nothing."
  {:evidence "round" :owner nido-land :reads [nido-land] :kind "guarantee" :source "judged"})

(Claim interrupted-append-completed-once
  "`append-entry-once!` writes an entry of a kind only when no entry of that kind satisfying the caller's identity is on the workstream's ledger as the core holds it — one an earlier append committed while its writer saw the reply lost included, which a read holds. Under the append lock it writes nothing over a match and otherwise appends as `append-entry!` does. An entry that does not parse through the read contract satisfies no identity and is left as it is."
  {:evidence "round" :owner record-workstream :reads [record-workstream] :kind "guarantee" :source "judged"})

(Claim landing-check-refuses-what-it-could-not-ask
  "bb nido:land:check never takes a workstream it could not read for none. When the core does not answer something one of its questions reads — which workstream owns the worktree among them — it exits non-zero, saying that the core could not be asked, why, and to run it again once the core answers; its questions that need no core are answered all the same. A worktree the core answers that no workstream owns is held to no design record."
  {:evidence "test" :owner nido-land :reads [nido-land] :kind "guarantee" :source "judged"})

(Claim landing-recipe-runs-the-recording
  "Nido's landing recipe for its own work, CLAUDE.md's 'Landing work — no pull requests', runs bb nido:land:record as its step after jj git push -b main. On every outcome that leaves the landing unrecorded — origin's main not holding the worktree's tip and the workstream's governing design not standing among them — land:record exits non-zero naming why, and the recipe's way out is to repair the cause and run the step again. The push stands whatever the step answers, so the steps that put the landing on the services follow it recorded or not, as the upgrade bb nido:land leaves owed is owed before that verb records anything; a :merged that could not be appended before a close that was made is no refusal."
  {:evidence "round" :owner nido-land :reads [nido-land] :kind "guarantee" :source "judged"})

(Claim recording-a-landing-changes-no-standing
  "Recording a landing changes no design's standing: a design stands identically before and after its workstream's landing is appended."
  {:evidence "round" :owner reading-standing :reads [reading-standing] :kind "guarantee" :source "judged"})
