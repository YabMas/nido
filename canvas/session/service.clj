(ns canvas.session.service
  "Self-spec: `nido.session.service` — the service protocol every session service implements."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.record.state :refer [Path]]
            [canvas.platform.core :as core]
            [canvas.platform.launch :as launch]
            [canvas.vocab.claim :refer [Claim]]
            [fukan.common.typing.malli]))

(Module session-service
  "Four polymorphic operations and nothing else — the whole contract a session service has to
   satisfy: start it, stop it, say what it is doing, and stop what it left on record when no
   saved state names it.

   Dispatch is on the service's declared `:type`, so adding a kind of service adds its methods
   in its own namespace and changes nothing here. That is what lets a project declare services
   nido has never heard of, and it is why this namespace implements nothing but the no-op
   default of stop-recorded!."
  (Operation start-service!
    "Bring one declared service up, contributing whatever the rest of the session may reference.
     A service that starts a process of its own — :process and private-mode :postgresql among
     them — runs as the Attempt of its own Job, owned by the Session, started through
     platform-launch's start-service! in a :session Enclosure of its own, never a :job one; that
     Job is opened through job-client by the composition-root program bringing the Session up and
     handed in admitted. A service that makes its Session's database in a project-wide cluster
     Sessions share — shared-mode :postgresql and :test-pg — is set up by the Session's bring-up,
     and the cluster, the project's and no Session's, runs in a :session Enclosure of its own
     owned by its clutch's :operator Owner; where the systemd driver encloses, that class places it
     in nido-sessions.slice at oom_score_adj 200 with no memory cap."
    {:signature [:=> [:catn [:service-def :map] [:ctx :map] [:opts :any]] :map]
     :delegates [launch/start-service! core/lasting-source-dir]})
  (Claim front-runs-its-starters-release
    "An on-demand front started by a process that runs a core release is started with that release's own bb.edn."
    {:evidence "round" :kind "guarantee" :source "judged"})
  (Claim front-works-in-its-own-tree
    "An on-demand front's working directory is the tree whose bb.edn it is started with."
    {:evidence "round" :kind "guarantee" :source "judged"})
  (Operation stop-service!
    "Bring one declared service down, given what starting it saved."
    {:signature [:=> [:catn [:service-def :map] [:saved-state :any]] :any]})
  (Operation service-status
    "What one declared service is doing."
    {:signature [:=> [:catn [:service-def :map] [:saved-state :any]] :map]})
  (Operation stop-recorded!
    "Stop what one declared service left on its own record for an instance when no saved state
     names it — a start that never wrote session.edn. A type keeping no such record does nothing."
    {:signature [:=> [:catn [:service-def :map] [:instance-id :string]] :any]})
  (Claim first-call-waits-and-runs
    "Bytes a client sends while the JVM is absent or starting are held and relayed in order once the inner port answers, after the app start form for the app port, and the replies are relayed back unchanged. So the client speaks the protocol it would speak to the JVM directly, and needs no step of its own whenever the JVM is ready within the client read timeout. A client that gives up first sees its call fail, the start goes on, and its retry is relayed like any call."
    {:evidence "round" :kind "guarantee" :source "judged"}))

;; `nido.session.services.config-file` carries ONLY defmethods of the operations above, and
;; `nido.session.services.process` little more: the three functions an on-demand JVM's front
;; calls to start and stop it (`front-config`, `start-jvm!`, `stop-jvm!`), which are that
;; service's own and reach no other module. They are the protocol's implementations and declare no public
;; function of their own, so there is nothing here to model: a Module for either would be a
;; Module with no operations, asserting a boundary that holds nothing.
;;
;; They show on the adoption frontier for that reason, and correctly — the frontier reports
;; unmodelled code the adopted region reaches, and a namespace of pure method bodies is exactly
;; that. Modelling defmethod BODIES is a fukan question (attribution of a polymorphic operation
;; to its implementations), not a nido one; see the judgement list.
