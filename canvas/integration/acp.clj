(ns canvas.integration.acp
  "Self-spec: `nido.acp.*` — the Agent Client Protocol adapter.

   A process and its wire at the bottom, one parse above it, and nothing that knows what a
   session, a workstream or a page is — which is what makes the agent behind it replaceable."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Kind Image
  "An image a person's message carries, trusted: its media type, one of the four the agent accepts,
   its bytes in base64, and the hex SHA-256 of the decoded bytes, which names it."
  [:map [:mime [:enum "image/png" "image/jpeg" "image/gif" "image/webp"]] [:data :string]
        [:digest :string]])

(Kind Item
  "One item of a conversation, tagged by `:kind`. Every item carries its `:id`, its position in
   the conversation (\"i0\", \"i1\", …), which names it for the conversation's life. Text items
   carry `:streaming?` while they grow. A person's message carries the references it was sent
   with, by label, in the order the person numbered them, and the images it carried, in order."
  [:or [:map [:id :string] [:kind [:enum :user]] [:text :string]
             [:refs [:vector [:map [:label :string]]]] [:images [:vector Image]]]
       [:map [:id :string] [:kind [:enum :agent :thought]] [:text :string]]
       [:map [:id :string] [:kind [:enum :tool]] [:title :string]
             [:status [:enum :pending :in-progress :completed :failed]]
             [:body [:maybe :string]] [:diffs [:vector [:map [:path :string] [:new :string]]]]]
       [:map [:id :string] [:kind [:enum :permission]] [:title :string] [:request-id :any]
             [:options [:vector [:map [:id :string] [:name :string]]]] [:answer [:maybe :string]]]
       [:map [:id :string] [:kind [:enum :error]] [:text :string]]])

(Kind Event
  "What a conversation folds in: a message from the agent exactly as the client delivered it — an
   ACP notification or request, which the fold alone reads — or a local event, tagged by `:local`.
   An agent message the fold does not read leaves the conversation as it was."
  [:or [:map [:method :string]]
       [:map [:local [:enum :user]] [:text :string]
             [:refs [:vector [:map [:label :string] [:detail {:optional true} :string]]]]
             [:images {:optional true} [:vector Image]]
             [:at {:optional true} :int]]
       [:map [:local [:enum :turn-ended]]]
       [:map [:local [:enum :error]] [:text :string]]
       [:map [:local [:enum :answered]] [:item-id :string] [:option-id :string]]])

(Kind Conversation
  "A conversation as a reader sees it: its items in order, whether a turn is running, and —
   while one runs and its start was seen here — when it started, in epoch milliseconds.
   Agent-neutral: nothing in it is ACP's shape."
  [:map [:items [:vector Item]] [:busy? :boolean] [:started-at {:optional true} :int]])

(Module acp-client
  "One ACP connection: the agent adapter's process and JSON-RPC 2.0 over its stdio.

   Every request answers with the agent's result, or throws an ex-info naming the method and
   carrying the agent's error — or a timeout, or the process having exited. A throw is the one
   failure outcome; nothing is answered half-done.

   HIDES the process, the framing, request-id correlation and which ACP methods and protocol
   version are spoken. A caller starts sessions and prompts them; every notification and every
   request the agent makes of the client arrives at the one handler it supplied."
  (Operation connect!
    "Start an agent command in a directory, acting for this process's clutch, inside the Enclosure
     it is given — else its clutch's operator Enclosure — and initialize it.
     Given a pid file, its pid is kept there while it runs, so a reader of the home sees it running.
     `on-message` receives every notification and agent request."
    {:signature [:=> [:catn [:opts :map]] :map]})
  (Operation new-session! "Create a session; its id."
    {:signature [:=> [:catn [:conn :map] [:opts :map]] :string]})
  (Operation load-session! "Load an existing session by id, replaying its history to the handler."
    {:signature [:=> [:catn [:conn :map] [:session-id :string] [:opts :map]] :any]})
  (Operation set-mode! "Set a session's permission mode."
    {:signature [:=> [:catn [:conn :map] [:session-id :string] [:mode :string]] :any]})
  (Operation accepts-images? "Whether the connection's agent advertised image prompts when it initialized."
    {:signature [:=> [:catn [:conn :map]] :boolean]})
  (Operation prompt! "Send a prompt — its content blocks, as given; a promise of the turn's stop reason."
    {:signature [:=> [:catn [:conn :map] [:session-id :string] [:blocks [:sequential :map]]] :any]})
  (Operation cancel! "Cancel a session's running turn."
    {:signature [:=> [:catn [:conn :map] [:session-id :string]] :any]})
  (Operation respond! "Answer a request the agent made of the client."
    {:signature [:=> [:catn [:conn :map] [:request-id :any] [:result :any]] :any]})
  (Operation close! "Stop the agent process."
    {:signature [:=> [:catn [:conn :map]] :any]}))

(Module acp-transcript
  "ACP's session updates read as a transcript.

   HIDES ACP's update vocabulary — the sessionUpdate kinds, the chunk and tool-call shapes, and
   which of them nido ignores. The one place an agent's message shape becomes trusted."
  {:child [Image Item Event Conversation]}
  (Operation prompt-text
    "The prompt the agent is sent for the person's words and the references they came with —
     numbered, each a label and its detail — in the form a replayed history is read back from:
     the words and the labels survive a replay, the details only the agent reads."
    {:signature [:=> [:catn [:text :string]
                            [:refs [:sequential [:map [:label :string] [:detail {:optional true} :string]]]]]
                     :string]})
  (Operation prompt-blocks
    "The prompt's content blocks for the person's words, references and images: the one text block
     prompt-text gives, then one image block per image, in order."
    {:signature [:=> [:catn [:text :string] [:refs [:sequential :map]] [:images [:sequential :map]]]
                     [:sequential :map]]
     :delegates [prompt-text]})
  (Operation empty-transcript "A conversation with nothing in it."
    {:signature [:=> [:catn] Conversation]})
  (Operation fold
    "One event folded in: an agent message (an ACP notification or request), or a local one —
     the person's message (which starts a turn, at `:at` when given), a turn ending, an error, a
     permission answered."
    {:signature [:=> [:catn [:transcript Conversation] [:event Event]] Conversation]}))
