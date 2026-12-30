(ns canvas.platform.chat
  "Self-spec: `nido.platform.chat` and `nido.platform.chat-relay` — a dashboard chat's agent in a
   container of its own, and the program that container runs."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.platform.admission :as admission]
            [canvas.platform.launch :as launch]
            [canvas.vocab.claim :refer [Claim]]
            [fukan.common.typing.malli]))

(Module platform-chat
  "A dashboard chat's agent, in a container of its own: what the core starts for one, what it is
   told apart by, and when it is gone.

   HIDES the container's name, its labels, argv and key, how it is found again, and which
   directories each role works in."
  (Claim a-chats-agent-runs-beside-no-secret
    "The agent of every dashboard chat runs in a container of its own that mounts neither the clutch's secrets nor its control volume and reaches no Docker gate; no agent runs in the dashboard's container, and none runs outside nido's runtime."
    {:evidence "test" :reads [platform-chat run-argv ask!] :kind "guarantee" :source "judged"})
  (Claim no-program-gives-a-chats-agent-another-user
    "No program run in a chat's container, a setuid one or one with file capabilities that root in a CI container left on the code volume included, gives a process there a user or a capability that process did not have: the container is made with no-new-privileges."
    {:evidence "test" :reads [platform-chat run-argv] :kind "guarantee" :source "judged"})
  (Claim a-chats-container-is-the-cores-to-word
    "What a chat's container runs, mounts and is called is the core's alone: a request says which chat, its role, its session and its directory, and is refused where the role is none, the session is not the role's, or the directory, its symlinks resolved, is not the role's own under the clutch's code or home. A chat whose agent runs already is answered with that one, held to the same as it started, whatever role, session or directory the request names, unless the request asks for its end or for a new one in its place. A new one has the role, session and directory of the one that runs: a request for one that names another of these is refused, and the one that runs is left."
    {:evidence "test" :reads [platform-chat ask! refusal run-argv] :kind "guarantee" :source "judged"})
  (Claim only-the-operators-chat-reaches-every-session
    "Of all that asks the core on the socket every container mounts, only the container the core recorded as the operator's chat runs any session verb on any session of the clutch; every other is held to its own session, those of its workstream's units and their probes, and of any other's to a bring-up; upgrade, stop and prune stay the control socket's, for it too."
    {:evidence "test" :reads [platform-chat operator?] :kind "guarantee" :source "judged"})
  (Operation container-name "The name of the container of one chat's agent in a clutch. Pure."
    {:signature [:=> [:catn [:clutch :string] [:chat :string]] :string]})
  (Operation refusal
    "Why a request is not one the core starts an agent for — its role, its session or its directory,
     resolved — or nil."
    {:signature [:=> [:catn [:where :map] [:req :map]] [:maybe :string]]})
  (Operation run-argv "The runtime argv that starts one chat's agent's container. Pure."
    {:signature [:=> [:catn [:s :map] [:req :map]] [:vector :string]]})
  (Operation end! "End and remove one chat's container; nil, or why not."
    {:signature [:=> [:catn [:call fn?] [:cli :string] [:clutch :string] [:chat :string]] [:maybe :string]]
     :delegates [container-name]})
  (Operation sweep!
    "Remove a clutch's chat containers that have ended or never started, or every one of a session's;
     how many went, and why where one may be left."
    {:signature [:=> [:catn [:call fn?] [:cli :string] [:clutch :string] [:session [:? [:maybe :string]]]]
                 [:map {:closed true} [:gone :int] [:why {:optional true} :string]]]})
  (Operation ask!
    "The core's answer to a dashboard asking for a chat's agent: where its relay is reached and with
     what key — of the one that runs, else of one started now, or in its place where a new one is asked for — or why not; or that it has ended."
    {:signature [:=> [:catn [:call fn?] [:s :map] [:req :map]] :map]
     :delegates [container-name refusal run-argv end! sweep!]})
  (Operation operator?
    "Whether a container's labels, as the core gave them, are the operator's chat's. Pure."
    {:signature [:=> [:catn [:labels [:maybe [:map-of :string :string]]]] :boolean]}))

(Module platform-chat-relay
  "The program of a chat's container: it starts the chat's agent adapter as its child and passes ACP
   lines, unchanged, between the child's pipes and the one connection that holds its key.

   HIDES the framing, who holds the relay and which turn runs."
  (Claim an-unkeyed-connection-gets-nothing
    "A connection that has not given the container's key is answered nothing, is closed within seconds or a few hundred bytes, and neither keeps the keyed one out by being held open, however many are, nor displaces it; the key is compared in constant time, and is in no argv, log or variable the agent is given."
    {:evidence "test" :reads [platform-chat-relay serve! agent!] :kind "guarantee" :source "judged"})
  (Claim a-turn-outlives-its-dashboard
    "A turn that runs when its dashboard goes runs to its end, unless its agent falls silent for half an hour with nobody connected [an-abandoned-agent-ends], and a later keyed connection is told so, may answer what the agent still asks and may cancel it."
    {:evidence "test" :reads [platform-chat-relay taken gone said heard] :kind "guarantee" :source "judged"})
  (Claim an-abandoned-agent-ends
    "An agent nobody is connected to ends by itself: a minute after the connection went where no turn runs, and where one does, half an hour after its last word or after the connection went, whichever came later."
    {:evidence "test" :reads [platform-chat-relay due] :kind "guarantee" :source "judged"})
  (Operation waiting "A relay nobody has reached yet. Pure."
    {:signature [:=> [:catn [:now :int]] :map]})
  (Operation taken "The relay once a keyed connection takes it. Pure."
    {:signature [:=> [:catn [:state :map] [:n :int] [:now :int]] :map]})
  (Operation gone "The relay once a connection is gone. Pure."
    {:signature [:=> [:catn [:state :map] [:n :int] [:now :int]] :map]})
  (Operation said "The relay once its holder sent a message, and whether the agent is passed it. Pure."
    {:signature [:=> [:catn [:state :map] [:msg [:maybe :map]]] [:map [:state :map] [:pass? :boolean]]]})
  (Operation heard "The relay once its agent wrote a line, and the line its holder is sent. Pure."
    {:signature [:=> [:catn [:state :map] [:msg [:maybe :map]] [:line :string] [:now :int]]
                 [:map [:state :map] [:pass [:maybe :string]]]]})
  (Operation due "Whether the relay is to end its agent and exit. Pure."
    {:signature [:=> [:catn [:state :map] [:now :int]] :boolean]})
  (Operation serve!
    "Serve the relay on a TCP port for the holder of a key, its agent started for the first."
    {:signature [:=> [:catn [:opts :map]] :map]
     :delegates [waiting taken gone said heard due]})
  (Operation agent!
    "Start the agent once admitted, as this process's own, without the relay's key."
    {:signature [:=> [:catn [:command [:sequential :string]] [:secret :string]] :map]
     :delegates [admission/wrap-command launch/argv-in launch/start-tethered!]}))
