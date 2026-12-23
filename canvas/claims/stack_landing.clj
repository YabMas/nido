(ns canvas.claims.stack-landing
  "The claims the stack-landing design commits nido to: a workstream whose pull requests form a
   GitHub native stack lands through the one land verb as ONE merge — the stack collapsed into its
   top PR first, by nido, never by a seat improvising — and a refusal reaches the person saying
   what to do next.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.integration.github :refer [github-client land-pr! squash-pr! pr-stack pr-branches head-contains? unstack! retarget-pr!]]
            [canvas.coordinator.lane.landing :refer [land!]]
            [canvas.tasks.nido-workstream :refer [pr-land*]]))

(Claim stack-lands-as-one-merge
  "land-pr! reads the open GitHub stack of the PR it is given before it asks GitHub for anything else. When the PR tops one, land-pr! removes that stack's record (unstack!), then moves the PR's base to the stack's base (retarget-pr!), and only then asks for a merge by the declared route. It makes no merge, auto-merge or enqueue request for a PR while that PR is in an open stack, and none for any PR but the one it was given. So a stack lands on its base as the one merge of its top PR, whose head carries every layer."
  {:evidence "test" :owner github-client :reads [land-pr! pr-stack unstack! retarget-pr!] :kind "guarantee" :source "judged"})

(Claim only-the-top-collapses
  "land-pr! given a PR that is in an open stack but is not its top changes nothing on GitHub and refuses, naming the stack's top PR. A collapse onto a lower layer would land only part of the arc."
  {:evidence "test" :owner land-pr! :reads [land-pr!] :kind "guarantee" :source "judged"})

(Claim stack-read-decides
  "A PR lands without a collapse only when pr-stack answers that it is in no open stack. squash-pr!, which land! calls directly for :pr-squash, is held to this as land-pr! is: it reads the PR's stack before any write, collapses a stack the PR tops as land-pr! does, and refuses a stacked PR that is not its top. When the stack read fails, land-pr! and squash-pr! refuse before any write. When the unstack or the retarget fails, they stop there and ask for no merge."
  {:evidence "test" :owner github-client :reads [land-pr! squash-pr! pr-stack] :kind "guarantee" :source "judged"})

(Claim draft-readied-before-merge
  "land-pr! marks a draft PR ready before it asks for a merge by any route, and after any collapse it makes, so the PR it hands GitHub is never a draft."
  {:evidence "test" :owner land-pr! :reads [land-pr!] :kind "guarantee" :source "judged"})

(Claim verb-picks-the-landing-pr
  "With no :pr, land! settles on a PR from :prs alone: when any open PR in :prs is in an open stack, only on the top of the one open stack that holds every open PR in :prs, when that top is one of them; when none is stacked, on the one open PR that no other open PR in :prs is based on, where several are on the one whose head contains every other open PR's head, and on the one ref when :prs holds a single PR. Any other shape is refused before anything is written, in a sentence that names the refs and does not ask the person for a PR, and a named :pr still lands only when own-pr answers for it."
  {:evidence "test" :owner land! :reads [land!] :kind "guarantee" :source "judged"})

(Claim verb-picks-the-landing-pr-verb-hands-refs
  "pr-land*, where the landing names a PR, hands land! all the workstream's :github refs as :prs, and the :pr when one is named."
  {:evidence "test" :owner pr-land* :reads [pr-land*] :kind "guarantee" :source "judged"})

(Claim unstacked-chain-finished
  "When the PR land! settles on is in no open stack and its base is the head branch of another of the workstream's own open PRs, land! moves its base to the repository's default branch (github-client's retarget-pr!) and lands it as the one merge, and when its base already is the default branch it lands it without a retarget, so a landing cut short after its unstack or its retarget is finished by the next Land with nobody naming a PR or a base; only the settled PR is retargeted or handed to GitHub, and a settled PR, or any open PR of :prs, whose base is neither the default branch nor the head branch of one of the workstream's own open PRs is refused before anything is written, in a sentence saying what blocked the landing and what to do next."
  {:evidence "test" :owner land! :reads [land!] :kind "guarantee" :source "judged"})

(Claim refusal-says-next-step
  "Every refusal land! answers for a PR procedure carries in :detail a sentence that says what blocked the landing and what the person does next, with GitHub's own words in :github beside it, never in its place."
  {:evidence "test" :owner land! :reads [land!] :kind "guarantee" :source "judged"})

(Claim refusal-says-next-step-recorded
  "The :landing :refused entry pr-land* appends for a refusal has as its :words the refusal's :detail sentence, followed by its :github words when there are any. An append that is refused or throws leaves no entry: it is warned about on stderr, and the refusal is answered all the same."
  {:evidence "test" :owner pr-land* :reads [pr-land*] :kind "guarantee" :source "judged"})

(Claim verification-stays-off-brian
  "Every GitHub call land-pr!, squash-pr!, pr-stack, pr-branches, unstack!, retarget-pr! and head-contains? make goes through sh!, the one function that runs gh, so a test reaches no real gh once it stubs sh! or the calls above it that it would make; every test of landing a PR or a stack stubs one or the other."
  {:evidence "round" :owner github-client :reads [land-pr! squash-pr! pr-stack pr-branches unstack! retarget-pr! head-contains?] :kind "guarantee" :source "judged"})
