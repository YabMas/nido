(ns canvas.claims.chat-relay
  "The claims the chat-relay design commits nido to: the side chat lives outside the core, and only
   what its agent relays — with the person's images — reaches a conductor.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements it
   is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.work :refer [coordinator-work person-says!]]
            [canvas.core.buffer :refer [core-buffer]]
            [canvas.core.domain :refer [core-domain]]
            [canvas.core.executor-claude :refer [executor-claude]]
            [canvas.core.images :refer [core-images]]
            [canvas.core.turn :refer [core-turn]]
            [canvas.tasks.nido-workstream :refer [tell*]]))

(Claim a-relay-carries-images-by-digest
  "A relay names images by the digests its message's references gave the agent; tell copies each from the side chat's image store into the core's before it sends anything, and refuses, sending nothing, when the side chat keeps no image by a digest or the relay names images with no words."
  {:evidence "round" :owner canvas.tasks.nido-workstream/nido-workstream :reads [tell*] :kind "guarantee" :source "judged"})

(Claim a-relay-carries-images-by-digest-post
  "person-says! posts a relay's images to the conductor's chat on a message carrying its words, also when those words answer the ask awaiting the person, and that chat message names at most four images, each by its digest alone, so no event carries image bytes."
  {:evidence "round" :owner coordinator-work :reads [person-says!] :kind "guarantee" :source "judged"})

(Claim a-relay-carries-images-by-digest-store
  "The core's image store holds only images a relay passed on, each kept only when its bytes hash to its digest."
  {:evidence "round" :owner core-images :reads [canvas.core.images/put!] :kind "guarantee" :source "judged"})

(Claim the-conductor-sees-relayed-images
  "A conductor run whose spec carries image digests is first prompted with the brief followed by one image block per image, read from the core's image store at launch into one of the run's files, which the run's own command line redirects to its stdin; a run whose spec carries none is prompted with the brief alone."
  {:evidence "round" :owner executor-claude :reads [canvas.core.executor-claude/call-argv canvas.core.executor-claude/executor] :kind "guarantee" :source "judged"})

(Claim the-conductor-sees-relayed-images-spec
  "A conductor turn that hears a chat message carrying images is given their digests in its spec, each once in order."
  {:evidence "round" :owner core-buffer :reads [canvas.core.buffer/conductor-spec-fn] :kind "guarantee" :source "judged"})

(Claim the-conductor-sees-relayed-images-launch
  "The runner launches a conductor run carrying images as any other run."
  {:evidence "round" :owner core-turn :reads [canvas.core.turn/start] :kind "guarantee" :source "judged"})

(Claim history-folds-unchanged
  "A :chat-posted carrying no images folds exactly as it did before images, adding no key to the chat entry or the inbox item, so the upgrade's rebuild leaves every recorded workstream's state as it was."
  {:evidence "round" :owner core-domain :reads [core-domain] :kind "guarantee" :source "judged"})
