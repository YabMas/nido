(ns canvas.claims.ask-comments
  "The claims the ask-comments design (workstream ws-20261125-c09dbf) commits nido to, declared
   where they live on: a person's comment on one question of an ask, sent with a choice or on its
   own, and heard by whoever asked. Each Claim's name is the claim's id, its docstring the
   statement, and its :reads the elements it is about."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.reading.card :refer [core-ask-card]]
            [canvas.coordinator.work :refer [coordinator-work core-resolve! person-says!]]
            [canvas.core.ask-tool :refer [core-ask-tool]]
            [canvas.core.buffer :refer [core-buffer]]
            [canvas.core.domain :refer [core-domain]]
            [canvas.ui.surface :refer [ui-components-ask ui-server]]))

(Claim conductor-hears-the-answer
  "When the person answers an operator ask, the conductor's :ask-answered inbox item carries the answer value, and decide never reads the value's content. The one exception is the conductor's stop ask (:conductor-stopped): answering it lifts the stop and puts no item in the inbox."
  {:evidence "test" :owner core-domain :reads [canvas.core.domain/decide canvas.core.domain/evolve] :kind "guarantee" :source "judged"})

(Claim conductor-hears-the-answer-in-brief
  "The conductor's brief prints an :ask-answered item's answer value beside the ask's id."
  {:evidence "test" :owner canvas.core.buffer/brief :reads [canvas.core.buffer/brief] :kind "guarantee" :source "judged"})

(Claim askers-told-notes-may-push-back
  "The ask guidance every ask tool and raise_operator_ask describes says that an answer may carry the person's comment on a question, with or without an option, and tells its reader to answer a comment that disputes the question or its options by re-asking or reframing, not by proceeding on an option nobody chose."
  {:evidence "test" :owner core-ask-tool :reads [canvas.core.ask-tool/briefing core-ask-tool] :kind "guarantee" :source "judged"})

(Claim askers-told-notes-may-push-back-in-brief
  "The conductor's brief says that an answer may carry the person's comment on a question, with or without an option, and tells the conductor to answer a comment that disputes the question or its options by re-asking or reframing, not by proceeding on an option nobody chose."
  {:evidence "test" :owner canvas.core.buffer/brief :reads [canvas.core.buffer/brief] :kind "guarantee" :source "judged"})

(Claim pick-is-choice-and-or-note
  "The dashboard decodes a Send answers post into one pick per question, in question order, each a map holding a letter, a note, both, or neither; a note is the trimmed words, and blank words are no note."
  {:evidence "test" :owner ui-server :reads [ui-server] :kind "guarantee" :source "judged"})

(Claim answer-text-ties-note-to-question
  "core-resolve! answers Send answers with one string. For content putting one question that offers no options, that is the person's words alone, as a free answer gives them. In any other, a question with a note shows, under that question, the chosen option or an explicit statement that no option was chosen, then the note, marked as the person's comment on that question. A question with a note and no option counts as answered. The submit is refused only when no question has an option or a note. An answer whose questions carry no note reads exactly as before: for content without :questions, the chosen option's label alone, as its option action answered; for content with :questions, one or several, the per-question lines Send answers renders today."
  {:evidence "test" :owner core-resolve! :reads [core-resolve!] :kind "guarantee" :source "judged"})

(Claim words-paths-unchanged
  "The ask-wide Answer box (:reply), which a card offers wherever the ask is more than one question without options, tell and blocker:answer answer an ask with the same text the same words gave before this change, tied to no question."
  {:evidence "test" :owner coordinator-work :reads [core-resolve! person-says!] :kind "guarantee" :source "judged"})

(Claim every-core-ask-chooses-then-sends
  "Every core ask's card, whatever its number of questions, has Send answers (:answer-questions) as its submit, and none of its options carries a gate action of its own; the submit's descriptor says it records notes."
  {:evidence "test" :owner core-ask-card :reads [core-ask-card] :kind "guarantee" :source "judged"})

(Claim every-question-takes-a-note
  "On a card whose submit records notes, every question renders its own note field beside its options, held under the card's signal by question index; Send posts each question's choice and note in question order. On a card whose submit does not record notes, a question with options has no text field, as before."
  {:evidence "test" :owner ui-components-ask :reads [ui-components-ask] :kind "guarantee" :source "judged"})
