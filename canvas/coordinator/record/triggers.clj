(ns canvas.coordinator.record.triggers
  "Self-spec: `nido.coordinator.record.triggers` — what a project may fire, and with what."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.record.state :as state]
            [fukan.common.typing.malli]))

(Kind Trigger
  "One thing a project can fire: which source raises it, which skill answers it, the payload
   template that carries the event into the prompt, and the brakes it runs under.

   SHAPELESS here because the schema in the code is the enforced one — a trigger is refused when
   its config is READ, before a session, a worktree and a database have been provisioned for it,
   and a second copy of that shape in the design would be the copy nothing checks.")

(Module record-triggers
  "A project's trigger configuration: load it, find one, fill its payload in.

   Validation happens at the read, not at the launch. A trigger declaring no budget used to pass
   here and be read as infinite at launch time; refusing it when the file is read means the
   failure lands before anything has been spawned."

  {:child [Trigger]}
  (Operation load-for-project
    "Every valid trigger a project declares. Invalid entries are skipped with a warning rather
     than failing the load: one bad trigger should not take the other twelve down with it."
    {:signature [:=> [:catn [:project :project/id]] [:vector Trigger]]
     :delegates [state/triggers-path]})
  (Operation register-builtins!
    "Register the merge of a project's declared triggers with the built-ins nido's code declares
     for it, as the intake host that runs them holds it, so a reader below the host reads the
     triggers the host runs (`effective`)."
    {:signature [:=> [:catn [:f fn?]] :any]})
  (Operation effective
    "Every trigger a project runs: those it declares (`load-for-project`) merged with the built-ins
     registered (`register-builtins!`); its declared ones alone where none are registered."
    {:signature [:=> [:catn [:project :project/id]] [:vector Trigger]]
     :delegates [load-for-project]})
  (Operation find-by-name
    "The trigger with this name among ones already loaded, or nil."
    {:signature [:=> [:catn [:triggers [:vector Trigger]] [:name :keyword]] [:maybe Trigger]]})
  (Operation home-ref
    "How an event names a file of the home that fires it: by its path under that home, which the
     home rendering the event resolves under itself — so an event carried into another clutch's
     home with what it names names it there. A path outside the home is answered as it is."
    {:signature [:=> [:catn [:path :string]] [:or :string [:map [:home-relative :string]]]]})
  (Operation render-payload
    "A payload template with its `{{event/…}}` placeholders filled from the event, a home-ref
     resolved under the home rendering it. A placeholder the event does not fill renders as `?`
     rather than throwing — the prompt is still worth sending, and a blank could not be told apart
     from a value that is genuinely empty."
    {:signature [:=> [:catn [:template :string] [:event :map]] :string]})
  (Operation render-payload-paths
    "`render-payload` for text a later process acts on — a turn's instructions — kept in a record
     adopt or split can carry into another home before it runs. A placeholder whose value is wholly
     a path under this home renders as `{{path/<n>}}`, the path answered under `n` beside the text,
     so it is kept as a whole value, named home-relatively where it is stored, and written into the
     text under the home that launches it."
    {:signature [:=> [:catn [:template :string] [:event :map]]
                 [:tuple :string [:map-of :string :string]]]})
  (Operation payload-problems
    "One sentence for each way a trigger's payload template and the contract the framework states
     for it disagree, given the event about to be rendered into it. Empty when they agree.

     The template is the one part of a trigger nothing else can hold to anything: it is read from
     the project's triggers.edn, outside any repo, and names payload keys that ship with the code,
     so the two can never land together. Reports rather than refuses — both faults it can find
     cost the message a number or a word, not the run."
    {:signature [:=> [:catn [:trigger Trigger] [:event :map]] [:vector :string]]})
  (Operation placeholder-keys
    "The placeholder names a payload template asks for, in order — the fields a fire form has to
     collect. Top-level keys only: a slash-path is not addressable from a form."
    {:signature [:=> [:catn [:payload-template :string]] [:vector :keyword]]}))
