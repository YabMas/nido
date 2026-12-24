(ns nido.domain.session
  "A session: where a unit's jobs run. What it should be (its want) follows from its unit and
   workstream; control brings it there and reports what happened. The core never commands it.")

(def Session
  [:map
   [:session/id {:doc "named as the unit that holds it"} :string]
   [:session/unit-of-work {:lexicon/ref :unit-of-work :lexicon/card [1 1]} :string]
   [:session/status {:doc "what control last reported of it"
                     :lexicon/lifecycle {:doc "brought up, failed, stopped or destroyed as control reports; a failed one waits for a retry; one lost with its host is owed again from nothing"
                                         :initial #{:none}
                                         :edges {:none #{:ready :failed} :ready #{:none :stopped :destroyed :failed}
                                                 :stopped #{:destroyed :failed} :failed #{:none :stopped :destroyed :failed}}
                                         :terminal #{:destroyed}}}
    [:enum :none :ready :failed :stopped :destroyed]]
   [:session/cwd {:optional true :doc "where it was brought up, once it was"} :string]
   [:session/want {:lexicon/derived 'session/want :doc "what it should be: up, stopped or destroyed"}
    [:enum :up :stopped :destroyed]]
   ;; what the session verbs and the host name it by; no workstream's state holds them
   [:session/name {:optional true :doc "the work episode's name, as a person and the session verbs name it"} [:maybe :string]]
   [:session/instance-id {:optional true :doc "the runtime instance its services run as, which keys its state on the host"}
    [:maybe :string]]])

(def behaviour
  '{:lexicon/behaviour :session
    :lexicon/doc "Where a unit's jobs run. Owed up while its unit is open or a job of it is active, stopped after, destroyed once the workstream closes or is discarded."
    :lexicon/queries
    [{:name session/workstream-ended :doc "its workstream is closed or discarded" :params [?s]
      :where [[?s :session/unit-of-work ?u] [?u :unit-of-work/workstream ?w]
              (or [?w :workstream/closed? true] [?w :workstream/discarded? true])]}
     {:name session/want
      :doc "destroyed once the workstream is closed or discarded; up while its unit is open, or a job of it is active, which an answer may yet resume; stopped after"
      :params [?s ?want]
      :cases [{:case "the workstream is closed or discarded: destroyed"
               :where [(session/workstream-ended ?s) [(identity :destroyed) ?want]]}
              {:case "its unit is open: up"
               :where [[?s :session/unit-of-work ?u] (not (session/workstream-ended ?s))
                       [?u :unit-of-work/status :open] [(identity :up) ?want]]}
              {:case "its unit is over and a job of it is still active: up"
               :where [[?s :session/unit-of-work ?u] (not (session/workstream-ended ?s))
                       (not [?u :unit-of-work/status :open]) (unit-of-work/busy ?u) [(identity :up) ?want]]}
              {:case "its unit is over and no job of it is active: stopped"
               :where [[?s :session/unit-of-work ?u] (not (session/workstream-ended ?s))
                       (not [?u :unit-of-work/status :open]) (not (unit-of-work/busy ?u)) [(identity :stopped) ?want]]}]}
     {:name session/owed
      :doc "it is not what it should be, and control may act on it now"
      :params [?s ?want]
      :cases [{:case "owed up: never brought up, or taken down (a failed one waits for a retry)"
               :where [[?s :session/want :up] [(identity :up) ?want] [?s :session/status ?st]
                       [(contains? #{:none :stopped :destroyed} ?st)]]}
              {:case "owed stopped: up or failed, with no job of its unit active"
               :where [[?s :session/want :stopped] [(identity :stopped) ?want] [?s :session/status ?st]
                       [(contains? #{:ready :failed} ?st)] [?s :session/unit-of-work ?u] (not (unit-of-work/busy ?u))]}
              {:case "owed destroyed: anything but never brought up, with no job of its unit active"
               :where [[?s :session/want :destroyed] [(identity :destroyed) ?want] [?s :session/status ?st]
                       [(contains? #{:ready :failed :stopped} ?st)] [?s :session/unit-of-work ?u] (not (unit-of-work/busy ?u))]}]}
     {:name session/watched :doc "an open watch waits for it to be ready" :params [?s]
      :where [[?s :session/unit-of-work ?u] (watch/readiness-on ?u)]}]
    :lexicon/requirements
    [{:name session/ready :doc "Control reported it up." :params [?s] :refusal :session-not-ready
      :holds [[?s :session/status :ready]]}
     {:name session/no-job-running :doc "No job of its unit is running in it." :params [?s] :refusal :job-running
      :holds [[?s :session/unit-of-work ?u] (not [?j :job/unit-of-work ?u] [?j :job/status :running])]}
     {:name session/failed :doc "Its last bring-up, stop or destroy failed." :params [?s] :refusal :session-not-failed
      :holds [[?s :session/status :failed]]}
     {:name session/room-to-wait-for-it
      :doc "A retried bring-up waits on a watch for the session to be ready: one is open already, or the workstream has room for one."
      :params [?s] :refusal :too-many-watches
      :holds [(or-join [?s] (not [?s :session/want :up]) (session/watched ?s) (watch/room))]}]
    :lexicon/actions
    [{:name :session/came-up
      :doc "Control reports the session up, at a working copy."
      :by :control
      :input [[:s ?s [:ref :session]] [:cwd ?cwd [:schema [:enum "/w/a" "/w/b"]]]]
      :moves {?s {:session/status [:none :ready]}}
      :effects [[:set ?s :session/cwd ?cwd]]
      :enacts {:command :record-provision-outcome :keys {:s :unit :cwd :cwd} :const {:want :up :outcome :done :attempt "p"}}}

     {:name :session/stopped
      :doc "Control reports the session stopped."
      :by :control
      :input [[:s ?s [:ref :session]]]
      :moves {?s {:session/status [#{:ready :failed} :stopped]}}
      :enacts {:command :record-provision-outcome :keys {:s :unit} :const {:want :stopped :outcome :done :attempt "p"}}}

     {:name :session/destroyed
      :doc "Control reports the session destroyed."
      :by :control
      :input [[:s ?s [:ref :session]]]
      :moves {?s {:session/status [#{:ready :failed :stopped} :destroyed]}}
      :enacts {:command :record-provision-outcome :keys {:s :unit} :const {:want :destroyed :outcome :done :attempt "p"}}}

     {:name :session/lost
      :doc "Control records a ready session lost: the host it ran on booted, and nothing a host ran survives its boot. Its worktree is kept, so bringing it up again brings up the same one. A job running in it reports its end first."
      :by :control
      :input [[:s ?s [:ref :session]]]
      :requires [(session/ready ?s) (session/no-job-running ?s)]
      :moves {?s {:session/status [:ready :none]}}
      :enacts {:command :record-session-lost :keys {:s :unit}}}

     {:name :session/failed
      :doc "Control reports that bringing the session to what it is owed failed."
      :by :control
      :input [[:s ?s [:ref :session]] [:want ?want [:schema [:enum :up :stopped :destroyed]]]]
      :moves {?s {:session/status [#{:none :ready :stopped :failed} :failed]}}
      :enacts {:command :record-provision-outcome :keys {:s :unit :want :want} :const {:outcome :failed :attempt "p"}}}

     {:name :session/retry
      :doc "The conductor retries a failed session: a bring-up is owed again from nothing, and waits on a watch for it to be ready (one already open is the wait); a stop or destroy stays failed, still owed."
      :by :conductor
      :input [[:s ?s [:ref :session]]]
      :where [(now ?t)]
      :requires [(session/failed ?s) (session/room-to-wait-for-it ?s)]
      :cases [{:case "it is owed up, and a watch waits for it already: owed again from nothing"
               :where [[?s :session/want :up] (session/watched ?s)]
               :moves {?s {:session/status [:failed :none]}}}
              {:case "it is owed up: owed again from nothing, and the core watches for it to be ready"
               :where [[?s :session/want :up] (not (session/watched ?s)) [?s :session/unit-of-work ?u]
                       [(+ ?t 86400000) ?until]]
               :moves {?s {:session/status [:failed :none]}}
               :effects [[:create _ :watch {:watch/kind :session :watch/unit-of-work ?u :watch/status :ready :watch/by :core
                                            :watch/set-at ?t :watch/lapses-at ?until}]]}
              {:case "it is owed stopped or destroyed: it stays failed" :where [(not [?s :session/want :up])]}]
      :enacts {:command :retry-provision :keys {:s :unit} :now true}}]

    :lexicon/consequences
    [{:name :session/unit-ready-is-heard
      :doc "The conductor hears that a unit's session came up when nothing of the unit has run yet: nothing else would start it. Once while it waits unheard, and not where a watch waits for the session to be ready: the watch, fired, is what it hears."
      :when [:completed :session/came-up {:s ?s}]
      :where [[?s :session/unit-of-work ?u] (not [?j :job/unit-of-work ?u])
              (not [?i :inbox-item/kind :unit-ready] [?i :inbox-item/unit ?u] [?i :inbox-item/status :unheard])
              (not (watch/readiness-on ?u))]
      :then [[:create _ :inbox-item {:inbox-item/kind :unit-ready :inbox-item/unit ?u :inbox-item/status :unheard}]]}

     {:name :session/failure-is-heard-once
      :doc "The conductor hears a session failure, once while the same failure waits unheard."
      :when [:completed :session/failed {:s ?s :want ?want}]
      :where [[?s :session/unit-of-work ?u]
              (not [?i :inbox-item/kind :session-failed] [?i :inbox-item/unit ?u] [?i :inbox-item/want ?want]
                   [?i :inbox-item/status :unheard])]
      :then [[:create _ :inbox-item {:inbox-item/kind :session-failed :inbox-item/unit ?u :inbox-item/want ?want
                                     :inbox-item/status :unheard}]]}]

    :lexicon/obligations
    [{:name :session/owes-bringing-up
      :doc "Control owes bringing up the session of a unit that is open or has an active job, or reporting that it failed to."
      :actor :control
      :whenever [(session/owed ?s :up)]
      :owes [[:session/came-up {:s ?s}] [:session/failed {:s ?s :want :up}]]}
     {:name :session/owes-stopping
      :doc "Control owes stopping the session of a unit that is over, or reporting that it failed to."
      :actor :control
      :whenever [(session/owed ?s :stopped)]
      :owes [[:session/stopped {:s ?s}] [:session/failed {:s ?s :want :stopped}]]}
     {:name :session/owes-destroying
      :doc "Control owes destroying the sessions of a closed or discarded workstream, or reporting that it failed to."
      :actor :control
      :whenever [(session/owed ?s :destroyed)]
      :owes [[:session/destroyed {:s ?s}] [:session/failed {:s ?s :want :destroyed}]]}
     {:name :session/owes-a-decision-on-its-failure
      :doc "The conductor owes retrying a failed session it still needs."
      :actor :conductor
      :whenever [[?s :session/status :failed] [?s :session/want :up]]
      :owes [[:session/retry {:s ?s}]]}]})

(def scenario
  '{:lexicon/scenario "a session is brought up while its unit is open, and stopped after"
    :steps [[:unit-of-work/open {:w "ws" :u "u1" :project "p1" :goal "go"}]
            [:session/came-up {:s "u1" :cwd "/w/a"}]
            [:unit-of-work/retract {:u "u1"}]
            [:session/stopped {:s "u1"}]]
    :then [[["u1" :session/status :stopped]] [["u1" :session/want :stopped]]]})

(def retried
  '{:lexicon/scenario "a retried bring-up is owed again, and a watch waits for the session to be ready"
    :steps [[:unit-of-work/open {:w "ws" :u "u1" :project "p1" :goal "go"}]
            [:session/retry {:s "u1"} :refused :session-not-failed]
            [:session/failed {:s "u1" :want :up}]
            [:session/retry {:s "u1"}]
            [:session/came-up {:s "u1" :cwd "/w/a"}]]
    :then [[["u1" :session/status :ready]]
           [[?x :watch/kind :session] [?x :watch/unit-of-work "u1"] [?x :watch/status :ready] [?x :watch/by :core]]]})

(def lost
  '{:lexicon/scenario "a session lost with its host is owed again from nothing, once its running job has ended"
    :steps [[:unit-of-work/open {:w "ws" :u "u1" :project "p1" :goal "go"}]
            [:session/lost {:s "u1"} :refused :session-not-ready]
            [:session/came-up {:s "u1" :cwd "/w/a"}]
            [:job/start-in-unit {:j "j1" :u "u1" :instructions "go"}]
            [:session/lost {:s "u1"} :refused :job-running]
            [:job/ended {:j "j1" :outcome :completed :actions-unknown? false}]
            [:session/lost {:s "u1"}]
            [:session/came-up {:s "u1" :cwd "/w/a"}]]
    :then [[["u1" :session/status :ready]] [["u1" :session/want :up]]]})

(def kept-for-an-answer
  '{:lexicon/scenario "a merged unit's session, lost while a job of it waits on an answer, is brought up again for the job to resume in"
    :steps [[:unit-of-work/open {:w "ws" :u "u1" :project "p1" :goal "go"}]
            [:session/came-up {:s "u1" :cwd "/w/a"}]
            [:job/start-in-unit {:j "j1" :u "u1" :instructions "go"}]
            [:unit-of-work/record-merge {:u "u1"}]
            [:job/asked {:j "j1" :call {:call/key "c1" :call/question "Healthy?" :call/explored "looked" :call/options ["yes"]}}]
            [:session/lost {:s "u1"}]
            [:job/answer-call {:j "j1" :answer "yes"}]
            [:job/resume {:j "j1"} :refused :session-not-ready]
            [:session/came-up {:s "u1" :cwd "/w/a"}]
            [:job/resume {:j "j1"}]
            [:job/ended {:j "j1" :outcome :completed :actions-unknown? false}]]
    :then [[["u1" :session/want :stopped]] [["u1" :session/status :ready]] [["j1" :job/status :completed]]]})
