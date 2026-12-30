(ns canvas.session.container
  "Self-spec: `nido.session.container` — a session in nido's runtime as one long-lived container
   (the runtime design, §5)."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]
            [canvas.platform.secrets :as secrets]
            [canvas.vocab.claim :refer [Claim]]))

(Module session-container
  "A session is one container, nido-<c>-<p>-<s>, from its project's session image — built FROM the
   release the clutch runs, so a Job in it has nido's source — on the clutch's network as <s>.<p>,
   with the clutch's volumes at their fixed paths and its CI gate, never restarted by the runtime (a
   reboot leaves it stopped), its credentials by name and a token to ask the core with, mounting no
   secret. It touches a heartbeat every fifteen seconds, which every container of the clutch reads
   it running by. It runs its :session
   services under its own supervision once its setup, run inside it, is done; an :eval service is
   a form sent to another's nREPL. Up makes the container where missing, starts it where stopped
   and leaves it where it runs; down stops it and keeps it; destroy removes it and releases its
   copies of its project's services. A Job working in its worktree runs in its image on the same
   network: a unit's turn reaches its services by name and never execs into it. It publishes no
   port.

   HIDES the container's name, labels, mounts and argv, the session image's build, the supervising
   script, how an :eval service is evaluated and what a container is recorded as made with."
  (Claim session-own-working-copy
    "A session whose profile provisions services runs in one container of its own, working in its worktree: the session services its project declares — all of them, whichever its profile names —, its setup and an agent a person starts in it run there, and no other session, one of the same workstream included, runs in that container or, save where a profile makes the worktree a link to a checkout, or where a person put a link to another session's worktree in the place of its own, has its services run out of that worktree. A unit's turn and a dashboard chat work in the same worktree from containers of their own."
    {:evidence "test" :reads [session-container run-argv up!] :kind "guarantee" :source "judged"})
  (Claim no-program-gives-a-session-another-user
    "No program run in a session's container, a setuid one or one with file capabilities that root in a CI container left in its worktree included, gives a process there a user or a capability that process did not have: the container is made with no-new-privileges."
    {:evidence "test" :reads [session-container run-argv] :kind "guarantee" :source "judged"})
  (Claim an-unread-account-is-not-taken-for-none
    "A Claude agent started from an interactive or login shell of a session's or a Job's container, by its `claude` or by nido work, runs under the account in use then. Where the core could not say which, or that account's token could not be read, it is asked once more, and then the newest token known there is used — the last one that shell learnt, else the one the container was started with — and stderr says so, naming no token. That no account is listed, that all are spent, or that the one in use has no token, is an answer and not a failure: the newest token known there is used, and nothing is said."
    {:evidence "test" :reads [session-container claude-token] :kind "guarantee" :source "judged"})
  (Claim a-projects-services-outlive-its-sessions
    "A project's own services, its Postgres among them, are the project's and no part of any one session: an up starts one that is missing or stopped and leaves one that runs as it is, and neither a down nor a destroy of a session, nor an up of one that fails, stops or removes any of them."
    {:evidence "round" :reads [session-container up! stop-failed! down! destroy!] :kind "guarantee" :source "judged"})
  (Claim a-sessions-container-is-its-own-by-its-labels
    "A container's name says nothing of whose it is: a project's service and its session may be named alike, as may two projects' sessions. An up of a session whose container name is that of a service its project declares, or of a container whose labels name another clutch, project, session or role, is refused naming both, before its container or its copy of any service is made; the verb that names a session's container for a shell reads no labels, and refuses the name of such a service or of another registered session. An up, a down and a destroy that start, stop or remove the session's container do it by the id read with those labels, so another's container is never stopped or removed: a down and a destroy leave it, say so, and go on as for a session that has none, and one that could not be read fails them."
    {:evidence "test" :reads [session-container up! down! destroy! refuse-a-taken-name!] :kind "guarantee" :source "judged"})
  (Claim a-stopped-session-comes-up-with-the-current-settings
    "An up of a session whose container is stopped, and was made before nido last gave another value to, or removed, a credential the container keeps from its start — the name commits are made under, the GitHub token, the Notion token — or under another memory cap than the one it would be given now, makes the container again and runs its setup in the new one, as at a first up. The Claude token is none of these: an agent started later asks for the current one. What is recorded to tell is when each credential changed, and of the container when it was given them and its cap, never a credential nor anything computed from one."
    {:evidence "test" :reads [session-container up!] :kind "guarantee" :source "judged"})
  (Operation session-part
    "A session's name as a container name's and a DNS label's part, one name to one part. Pure."
    {:signature [:=> [:catn [:session :string]] :string]})
  (Operation container-name
    "The name of a session's container in a clutch."
    {:signature [:=> [:catn [:clutch :string] [:project :string] [:session :string]] :string]})
  (Operation host-of
    "The name a session answers to on its clutch's network."
    {:signature [:=> [:catn [:project :string] [:session :string]] :string]})
  (Operation run-argv
    "The runtime argv that starts a session's container. Pure."
    {:signature [:=> [:catn [:s :map]] [:vector :string]]})
  (Operation service-script
    "The script that runs one session service once. Pure."
    {:signature [:=> [:catn [:s :map] [:vars [:map-of :string :any]]] :string]})
  (Operation supervise-script
    "The script a session's container runs: its services, each restarted, once its setup is done.
     Pure."
    {:signature [:=> [:catn [:decl :map] [:state-dir :string] [:worktree :string]] :string]})
  (Operation route-service
    "The session service the dashboard serves as the session's app, or nil. Pure."
    {:signature [:=> [:catn [:decl :map]] [:maybe :map]]})
  (Operation repl-service
    "The session service that is the session's REPL: the one the routed service's :eval is sent
     to, else the one named :repl; nil for none. Pure."
    {:signature [:=> [:catn [:decl :map]] [:maybe :map]]})
  (Operation app-url
    "Where a person's browser reaches a session's app: <s>.<p>.localhost on the port the clutch's
     dashboard is published on."
    {:signature [:=> [:catn [:project :string] [:session :string]] :string]})
  (Operation services-record
    "What a session reaches of its project's services, for its briefings: its container, its
     REPL's host and port, its app's URL and every export as services.<name>.<export>. Pure."
    {:signature [:=> [:catn [:decl :map] [:project :string] [:session :string] [:n :string]] :map]})
  (Operation read-services
    "A session state directory's services record, written by its latest up and removed by its
     down, its destroy and a start handed to the background; nil where there is none."
    {:signature [:=> [:catn [:state-dir :string]] [:maybe :map]]})
  (Operation forget-services!
    "Remove a session state directory's services record."
    {:signature [:=> [:catn [:state-dir :string]] :any]})
  (Operation image-tag
    "The tag of a project's session image, versioned by its Dockerfile and the release. Pure."
    {:signature [:=> [:catn [:project :string] [:dockerfile :string] [:release :string]] :string]})
  (Operation session-image!
    "The image a project's session containers run, made ready, as the content id its build reported
     or its reference first resolved to, recorded on the control volume, so no retag of its tag
     changes what a session runs."
    {:signature [:=> [:catn [:call fn?] [:ctx :map] [:decl :map]] :string]})
  (Operation claude-token
    "The Claude token an agent started now in this container runs under: the account in use now,
     asked of the core where this process reaches no runtime, else the token the container started
     with."
    {:signature [:=> [:cat] [:maybe :string]]})
  (Operation nrepl-eval!
    "Evaluate a form on an nREPL within a deadline."
    {:signature [:=> [:catn [:host :string] [:port :int] [:form :string] [:ms :int]] :map]})
  (Operation running-before
    "The running sessions whose container was made before a credential was last stored or removed,
     and so still has it as it was."
    {:signature [:=> [:catn [:service :string]] [:vector :string]]
     :delegates [secrets/changed-at]})
  (Operation running-before-note
    "What a verb that stored a credential tells the person of those sessions, or nil where there is
     none."
    {:signature [:=> [:catn [:service :string]] [:maybe :string]]
     :delegates [running-before]})
  (Operation refuse-a-taken-name!
    "Refuse a session whose container would have the name of a service its project declares or of
     another registered session's container, naming both. Pure."
    {:signature [:=> [:catn [:ctx :map] [:decl [:maybe :map]] [:entries [:sequential :map]]] :any]})
  (Operation up!
    "Bring a session's container and its project's services up, idempotently, and record what it
     reaches of them for its briefings (services-record)."
    {:signature [:=> [:catn [:call fn?] [:ctx :map] [:decl :map]] :map]})
  (Operation stop-failed!
    "Stop and keep the container a failed bring-up made or started, its log with it; never throws."
    {:signature [:=> [:catn [:call fn?] [:ctx :map]] :any]
     :delegates [down!]})
  (Operation gone?
    "Whether the runtime answered that it holds no such session container — an unanswered call is
     not a container gone."
    {:signature [:=> [:catn [:call fn?] [:cli [:maybe :string]] [:n :string]] :boolean]})
  (Operation runs?
    "Whether a session's container runs, as the runtime says; nil where it did not answer."
    {:signature [:=> [:catn [:call fn?] [:cli [:maybe :string]] [:n :string]] [:maybe :boolean]]})
  (Operation end-chats!
    "End the containers of the dashboard chats whose agents work in a session, whatever they do; how
     many went, and why where one may be left."
    {:signature [:=> [:catn [:call fn?] [:ctx :map]] [:map [:gone :int] [:why {:optional true} :string]]]})
  (Operation down!
    "Stop a session's container and keep it, its dashboard chats ended first."
    {:signature [:=> [:catn [:call fn?] [:ctx :map]] :map]
     :delegates [end-chats!]})
  (Operation destroy!
    "Remove a session's container and release its copies of its project's services."
    {:signature [:=> [:catn [:call fn?] [:ctx :map] [:decl :map]] :map]})
  (Operation refresh!
    "Renew a project service's data by its declared refresh steps, each run as a :service-refresh
     Job opened through the job port (session-service-job's command-runner) — a capped, recorded
     container of the project's session image on the clutch's network, working in the project's
     checkout — never a container run outside the Job model."
    {:signature [:=> [:catn [:call fn?] [:ctx :map] [:decl :map] [:svc :string]] [:vector :string]]}))
