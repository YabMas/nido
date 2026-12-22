(ns canvas.claims.chat-images
  "The claims the chat-images design commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements it
   is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.integration.acp :refer [acp-transcript Item prompt-blocks prompt! accepts-images?]]
            [canvas.session.chat :refer [send!]]
            [canvas.ui.chat-host :refer [ui-chat-host parse-image]]
            [canvas.ui.side-chat :refer [ui-side-chat]]
            [canvas.ui.catalog-chat :refer [ui-catalog-chat]]
            [canvas.ui.surface :refer [ui-components-chat]]))

(Claim one-door-for-image-bytes
  "parse-image is the only place bytes a browser uploads become an Image: it decides the media type from the bytes' signature, accepts only PNG, JPEG, GIF and WebP up to 5 MB decoded, and answers either an Image or a refusal naming why. The images a host hands send! are Images parse-image made."
  {:evidence "round" :owner ui-chat-host :reads [parse-image ui-chat-host] :kind "guarantee" :source "judged"})

(Claim staged-images-belong-to-the-conversation
  "A host's staged images are held per path prefix beside its streams, not in any page: every panel showing the conversation shows the same staged images, a stage or unstage reaches all of them, and a send takes and clears exactly the images staged when it was accepted."
  {:evidence "round" :owner ui-chat-host :reads [canvas.ui.chat-host/staged? canvas.ui.chat-host/take-staged! canvas.ui.chat-host/handle!] :kind "guarantee" :source "judged"})

(Claim image-reaches-agent-as-image
  "send! prompts with the blocks acp-transcript's prompt-blocks builds: one text block for the message's words and references when they are not empty, then one ACP image block — base64 data and media type — per image, in order, in that one session/prompt. A message of images alone carries only its image blocks, and a message without images the one text block alone."
  {:evidence "round" :owner send! :reads [send!] :kind "guarantee" :source "judged"})

(Claim images-only-to-an-agent-that-sees
  "send! sends images only to an agent whose initialize answer advertised promptCapabilities.image, as acp-client's accepts-images? says; to any other it ends the turn as an error item saying the agent does not accept images, and sends nothing."
  {:evidence "round" :owner send! :reads [send!] :kind "guarantee" :source "judged"})

(Claim transcript-holds-a-message-s-images
  "A :user item carries :images, a vector of Images in order, empty when it has none. Folding the local :user event sets it to the images the message was sent with. Folding a replayed user_message_chunk whose content is of type image appends an Image of that chunk's data and media type to the user item a text chunk with the same messageId would join, starting a user item when there is none; that image does not pass through parse-image. The transcript writes no image to disk."
  {:evidence "round" :owner acp-transcript :reads [acp-transcript Item] :kind "guarantee" :source "judged"})

(Claim log-stays-text-sized
  "The panel never inlines image bytes in markup: a transcript image and a staged image's chip are each an <img> whose src is the host's image route by digest, so a stream's opening log grows with the number of images, not their size."
  {:evidence "round" :owner ui-components-chat :reads [ui-components-chat] :kind "guarantee" :source "judged"})

(Claim log-stays-text-sized-route
  "The host answers its image route by digest from the transcript or its staged images with the image's media type and an immutable cache header."
  {:evidence "round" :owner canvas.ui.chat-host/handle! :reads [canvas.ui.chat-host/handle!] :kind "guarantee" :source "judged"})

(Claim attaching-is-opt-in-per-panel
  "The composer offers attaching — a file picker, paste into the text box, drop onto the panel — and shows staged images as removable chips only for a panel whose props say it attaches, and a panel that does not say so renders no attaching."
  {:evidence "round" :owner ui-components-chat :reads [ui-components-chat] :kind "guarantee" :source "judged"})

(Claim attaching-is-opt-in-per-panel-side-chat
  "Every conversation the side chat's panel shows open, and the empty panel's composer, offers attaching."
  {:evidence "round" :owner canvas.ui.side-chat/panel :reads [canvas.ui.side-chat/panel] :kind "guarantee" :source "judged"})

(Claim attaching-is-opt-in-per-panel-catalog
  "The catalog's chat offers attaching, as the side chat does."
  {:evidence "round" :owner canvas.ui.catalog-chat/page :reads [canvas.ui.catalog-chat/page] :kind "guarantee" :source "judged"})

(Claim refusal-keeps-the-draft
  "A refused image — wrong type, too large, one too many — is said in the composer, beside the chips, and changes neither the draft's words nor the images already staged; the browser refuses by type and size before it uploads."
  {:evidence "round" :owner ui-components-chat :reads [ui-components-chat] :kind "guarantee" :source "judged"})

(Claim refusal-keeps-the-draft-host
  "The host refuses an uploaded image again on its bytes, by type and size, leaving the staged images as they were."
  {:evidence "round" :owner parse-image :reads [parse-image] :kind "guarantee" :source "judged"})
