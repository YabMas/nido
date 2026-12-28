(ns canvas.platform.project
  "Self-spec: `nido.platform.project` — registering a project with nido."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.vocab.code.module :refer [Module]]
            [canvas.platform.core :as core]
            [canvas.platform.config :as config]
            [canvas.platform.clutch :as clutch]
            [canvas.platform.jj :as jj]))

(Kind TestCommand
  "How a project's full test suite is run, as its registry entry declares it under :test-command:
   an argv, run in the session's worktree, or the session's declared project-command by its
   reference, run as session-commands runs it.

   HIDES nothing — a value."
  [:or [:vector {:min 1} :string]
       [:map {:closed true} [:project-command :keyword]]])

(Module platform-project
  "Add, remove and look up the projects nido drives."
  {:child [TestCommand]}
  (Operation add-refusal
    "Why add! would refuse registering a project — by its name alone, or at a directory too — or
     nil: the one statement of what add! refuses, so a split asks it of every project it moves before
     anything moves, rather than meeting the refusal in its new clutch after."
    {:signature [:function
                 [:=> [:catn [:name :string]] [:maybe :string]]
                 [:=> [:catn [:name :string] [:directory :string]] [:maybe :string]]]
     :delegates [clutch/current]})
  (Operation add!
    "Register a project and create its definitions directory, with the rest of the entry it had in
     another clutch's registry when given one, as a split gives it. Refuses a directory that does not
     exist — a registry entry pointing nowhere fails later, further from the cause — a name not made of
     letters, digits, dots, dashes and underscores, starting with a letter or a digit, or holding `--`, which would make a runtime's id `<project>--<key>` two projects', or `images`, the chat
     image store's directory beside chats/<project>/, and the nido project in a clutch other than
     the mothership."
    {:signature [:function
                 [:=> [:catn [:name :string] [:directory :string]] :map]
                 [:=> [:catn [:name :string] [:directory :string] [:entry :map]] :map]]
     :delegates [config/update-projects! core/nido-home core/log-step clutch/current]})
  (Operation list-projects
    "The projects map."
    {:signature [:=> [:catn] :map]
     :delegates [config/read-projects]})
  (Operation main-checkout
    "A checkout of a project holding its main as origin has it now: for a jj project the workspace
     nido keeps under the clutch's home, fetched and moved onto main on every call; otherwise, or
     when that cannot be made, the project's own directory, which is a person's checkout."
    {:signature [:=> [:catn [:project :any]] [:maybe :string]]
     :delegates [list-projects core/nido-home jj/repo? jj/on-main!]})
  (Operation remove!
    "Unregister a project, leaving its definitions on disk. True when it was there. Refuses the
     nido project in the mothership."
    {:signature [:=> [:catn [:name :string]] :boolean]
     :delegates [config/read-projects config/update-projects! core/log-step clutch/current]})
  (Operation stores
    "Every git store behind a checkout, absolute, whatever its layout — a jj repository or any
     workspace of one, a git repository of its own, a linked worktree or one whose git directory is
     kept apart — asked of the tool that keeps it. Empty when neither answers, or there is no such
     directory."
    {:signature [:=> [:catn [:dir :string]] [:vector :string]]})
  (Operation get-project
    "One project entry, or nil."
    {:signature [:=> [:catn [:name :string]] [:maybe :map]]
     :delegates [config/read-projects]})
  (Operation landing
    "How a project's work reaches its main, as its registry entry declares it under :landing —
     :pr-auto (auto-merge, else its merge queue), :pr-squash (a direct squash-merge of the PR) or
     :push-main (nido:land) — and :pr-auto when it declares none. Any other value is answered as
     {:error :undeclared-landing :value v}, never read as the default: a misspelt declaration would
     otherwise land by a procedure nobody chose."
    {:signature [:=> [:catn [:name :any]]
                 [:or [:enum :pr-auto :pr-squash :push-main]
                      [:map [:error [:= :undeclared-landing]] [:value :any]]]]
     :delegates [get-project]})
  (Operation qa
    "The QA stage a project takes on, as its registry entry declares it under :qa — :browser, a
     walk of the plan through agent-browser — and nil when it declares none, which reads QA :off
     on every workstream of it. Any other value is answered as {:error :undeclared-qa :value v},
     never as nil."
    {:signature [:=> [:catn [:name :any]]
                 [:or :nil [:enum :browser]
                      [:map [:error [:= :undeclared-qa]] [:value :any]]]]
     :delegates [get-project]})
  (Operation test-command
    "How a project's full test suite is run, as its registry entry declares it under :test-command
     — an argv, or {:project-command <ref>} — and nil when it declares none. Any other value is
     answered as {:error :undeclared-test-command :value v}, never as nil: a misspelt declaration
     would otherwise read as no suite at all."
    {:signature [:=> [:catn [:name :any]]
                 [:or :nil TestCommand
                      [:map [:error [:= :undeclared-test-command]] [:value :any]]]]
     :delegates [get-project]}))
