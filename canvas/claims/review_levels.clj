(ns canvas.claims.review-levels
  "The claims the review-levels design commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :about the modules
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.review.core :refer [review-loop]]
            [canvas.review.passes :refer [review-launch review-pass review-stages]]
            [canvas.strata :refer [review-language review-programs]]))

(Claim launch-apart-from-pass
  "review-launch holds only launching a reviewer — which agent judges, running it through coordinator-agent's one-shot call, its stand-in on the refusals the registry names, and why none could be run. The diff pass — one range's prompt and answer schema, its findings normalized and identified, and the range helpers the diff review aims with — lives in review-pass, which launches its reviewer only through run-reviewer! and takes why none could be run from run-reviewer!'s answer."
  {:about [review-launch review-pass] :evidence "round" :reads [review-launch review-pass] :kind "guarantee" :source "judged"})

(Claim review-machinery-levels
  "nido's review machinery is declared as two strata — review-language, which is review-loop and review-launch; and review-programs, every review module but those, review-report, review-provenance, review-render, review-frontend and review-digest — with review-programs resting on review-language, and design:check refuses a call between them that no edge declares, a module in both, and a cycle."
  {:about [review-language review-programs] :evidence "law" :reads [review-language review-programs] :kind "guarantee" :source "computed"})

(Claim engine-names-no-program
  "review-loop runs what its caller passes and names nothing of the programs above it: a program's stage list, the identity its findings are told apart by across rounds, the identity of an attempt at one, and every refusal that ends its run other than the engine's own two about the judge — a review that produced none, a reviewer that could not be run — are passed by the program's caller. The diff review's — its stage list, the warden's handle with its file-line-title fallback, that identity paired with the layer a ruling aimed at, and :stack-unmovable — live with the diff review, in review-stages and among its stage-statuses, and its caller passes them; run-loop has no default finding identity."
  {:about [review-loop review-stages review-language] :evidence "round" :reads [review-loop review-stages review-language] :kind "guarantee" :source "judged"})
