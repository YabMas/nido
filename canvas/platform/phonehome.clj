(ns canvas.platform.phonehome
  "Self-spec: `nido.platform.phonehome` — a fire-and-forget message from a clutch to the
   mothership, or, on a machine not yet adopted, to the legacy home, which holds the nido project.

   How the message travels is this module's secret. Today it is a spool in the destination's
   home, which that home's intake host drains; adoption carries it into ~/.nido/homes/mothership with
   the rest of the legacy home. A message stays pending until it is acknowledged, so the reader
   emits before it acknowledges and a crash in between costs nothing but a second emit. A
   mothership on another machine would want another backing, and send!, pending and ack! are the
   only things that would change."
  (:require [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.vocab.code.module :refer [Module]]
            [canvas.platform.clutch :as clutch]
            [canvas.platform.secrets :as secrets]))

(Module platform-phonehome
  "Hand a message to the mothership without waiting for it to be read."
  (Operation send!
    "Hand {:kind :body} from the current clutch to the mothership — the legacy home on a machine
     not yet adopted — and return once it is handed off, whether or not that home's services run.
     The kind is :defect, and any other is refused. Under a given id, a message
     already handed off under it is not handed off again."
    {:signature [:=> [:catn [:message :map]] :map]
     :delegates [clutch/current clutch/clutches origin]})
  (Operation origin
    "The clutch a message sent from this process names as its origin: the current clutch's name,
     or legacy on a machine not yet adopted. A defect's id is derived with it, so one defect from
     two clutches is two messages."
    {:signature [:=> [:catn] :string]
     :delegates [clutch/current]})
  (Operation pending
    "In the destination home, the messages handed off and not yet acknowledged, oldest first — each
     with its id, origin clutch, kind and body. A message of a kind no release sends any more — a
     :daily-report, from a clutch on an older release — is acknowledged and not answered."
    {:signature [:=> [:catn] [:sequential :map]]
     :delegates [clutch/current ack!]})
  (Operation ack!
    "In the destination home, acknowledge the pending message with this id, after which pending no
     longer answers it. Acknowledging one already acknowledged changes nothing."
    {:signature [:=> [:catn [:id :string]] :any]
     :delegates [clutch/current]})
  (Operation ssh-argv
    "The argv that runs a command on an ssh host, never prompting — with the ssh config, the public
     half of the one identity and the files of known host keys it is given. Pure."
    {:signature [:=> [:catn [:host :string] [:command :string] [:given [:map [:config {:optional true} [:maybe :string]] [:pub {:optional true} [:maybe :string]] [:known {:optional true} [:sequential :string]]]]] [:vector :string]]})
  (Operation agent-argv
    "An argv run beside an ssh-agent of its own that holds the private key read from stdin and ends
     within seconds of it: the key is in no file and no argv. Pure."
    {:signature [:=> [:catn [:pub :string] [:argv [:sequential :string]]] [:vector :string]]})
  (Operation with-ssh!
    "What a function does that is handed the argv of a command on an ssh host and the way to run a
     program using such, with the clutch's own ssh config, key and known host keys."
    {:signature [:=> [:catn [:f fn?]] :any]
     :delegates [secrets/read-secret]})
  (Operation remote-command
    "The command line that runs a POSIX shell script on a remote machine's machine directory —
     in a short container holding its machine volume where the remote runs nido's runtime."
    {:signature [:=> [:catn [:remote :map] [:script :string]] :string]}))
