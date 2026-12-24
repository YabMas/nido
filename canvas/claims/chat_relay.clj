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
            [canvas.core.images]
            [canvas.core.turn :refer [core-turn]]
            [canvas.tasks.nido-workstream :refer [tell*]]))

(Claim a-relay-carries-images-by-digest
  "A relay names images by the digests its message's references gave the agent; tell copies each from the side chat's image store into the core's before it sends anything, and refuses, sending nothing, when the side chat keeps no image by a digest or the relay names images with no words."
  {:evidence "round" :owner tell* :reads [tell*] :kind "guarantee" :source "judged"})

(Claim a-relay-carries-images-by-digest-post
  "person-says! posts a relay's images to the conductor's chat on a message carrying its words, also when those words answer the ask awaiting the person, and that chat message names at most four images, each by its digest alone, so no event carries image bytes."
  {:evidence "round" :owner person-says! :reads [person-says!] :kind "guarantee" :source "judged"})

(Claim a-relay-carries-images-by-digest-store
  "The core's image store keeps each image only when its bytes hash to its digest."
  {:evidence "round" :owner canvas.core.images/put! :reads [canvas.core.images/put!] :kind "guarantee" :source "judged"})

(Claim a-relay-carries-images-by-digest-store-relay-only
  "tell is what copies a side chat's images into the core's image store, and it copies none of a relay's unless the side chat keeps every image the relay names, whole."
  {:evidence "test" :owner tell* :reads [tell*] :kind "guarantee" :source "judged"})

(Claim the-conductor-sees-relayed-images
  "A conductor run whose spec carries image digests is first prompted with the brief followed by one image block per image — or, for one the store no longer keeps, a line of text saying so in its place — read from the core's image store at launch into one of the run's files, which the run's own command line redirects to its stdin; a run whose spec carries none is prompted with the brief alone, as an argument, or by the same file when it is too long for one."
  {:evidence "round" :owner executor-claude :reads [canvas.core.executor-claude/call-argv canvas.core.executor-claude/executor] :kind "guarantee" :source "judged"})

(Claim the-conductor-sees-relayed-images-spec
  "A conductor turn that hears a chat message carrying images is given their digests in its spec, each once in order."
  {:evidence "round" :owner canvas.core.buffer/conductor-spec-fn :reads [canvas.core.buffer/conductor-spec-fn] :kind "guarantee" :source "judged"})

(Claim the-conductor-sees-relayed-images-launch
  "The runner launches a conductor run carrying images as any other run."
  {:evidence "round" :owner canvas.core.turn/start :reads [canvas.core.turn/start] :kind "guarantee" :source "judged"})

(Claim history-folds-unchanged
  "A :chat-posted carrying no images folds exactly as it did before images, adding no key to the chat entry or the inbox item, so the upgrade's rebuild leaves every recorded workstream's state as it was."
  {:evidence "round" :owner core-domain :reads [core-domain] :kind "guarantee" :source "judged"})
