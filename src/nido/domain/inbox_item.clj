(ns nido.domain.inbox-item
  "An inbox item: something the conductor has to hear. Items are put in the inbox by the
   consequences of what happens (declared beside each trigger's own entity); a conductor turn hears
   every unheard item; a turn that completes disposes of what it heard, one that fails puts it
   back.")

(def InboxItem
  [:map
   [:inbox-item/id :string]
   [:inbox-item/kind {:doc "what happened"}
    [:enum :job-ended :job-asked :ask-answered :landing-granted :landing-needs-work :unit-merged :unit-released :unit-ready
     :session-failed :unknown :watch-fired]]
   [:inbox-item/unit {:lexicon/ref :unit-of-work :optional true :doc "the unit it is about"} :string]
   [:inbox-item/job {:lexicon/ref :job :optional true :doc "the job it is about"} :string]
   [:inbox-item/ask {:lexicon/ref :operator-ask :optional true :doc "the ask it is about"} :string]
   [:inbox-item/want {:optional true :doc "for a session failure: what the session was owed"} [:enum :up :stopped :destroyed]]
   [:inbox-item/status {:doc "unheard until a conductor turn hears it"
                        :lexicon/lifecycle {:doc "heard by a conductor turn, and heard again if that turn fails"
                                            :initial #{:unheard} :edges {:unheard #{:heard} :heard #{:unheard}}}}
    [:enum :unheard :heard]]
   [:inbox-item/heard-by {:lexicon/ref :job :optional true :lexicon/card [1 1]
                          :lexicon/while '[[?self :inbox-item/status :heard]]
                          :doc "the conductor turn hearing it"} :string]])

(def behaviour
  '{:lexicon/behaviour :inbox-item
    :lexicon/doc "Something the conductor has to hear: a job's end or call, a person's answer, a grant, a merge, a release, a session up or failed, an unknown, a watch fired."
    :lexicon/queries
    [{:name inbox-item/something-unheard :doc "the inbox holds something unheard" :params []
      :where [[?i :inbox-item/status :unheard]]}]
    :lexicon/obligations
    [{:name :inbox-item/owes-a-conductor-turn
      :doc "Control owes the conductor a turn whenever the inbox holds something unheard and no turn is running."
      :actor :control
      :whenever [[?w :workstream/closed? false] (inbox-item/something-unheard) (not (job/conductor-running))]
      :owes [[:job/start-conductor-turn {:w ?w}]]}]
    :lexicon/invariants
    [{:name :inbox-item/heard-only-while-heard
      :doc "Only an item being heard names the conductor turn hearing it."
      :about [?i :inbox-item]
      :violation [[?i :inbox-item/heard-by _] (not [?i :inbox-item/status :heard])]}]})

(def scenario
  '{:lexicon/scenario "what a failed conductor turn heard is heard again"
    :steps [[:workstream/create {:w "ws" :project :nido :lands :pr-squash}]
            [:unit-of-work/open {:w "ws" :u "u1" :project "p1" :goal "go"}]
            [:unit-of-work/hold {:u "u1"}]
            [:unit-of-work/release {:u "u1"}]
            [:job/start-conductor-turn {:j "c1" :w "ws"}]
            [:job/start-conductor-turn {:j "c2" :w "ws"} :refused :conductor-job-running]
            [:job/ended {:j "c1" :outcome :failed :actions-unknown? false}]
            [:job/start-conductor-turn {:j "c2" :w "ws"}]
            [:job/ended {:j "c2" :outcome :completed :actions-unknown? false}]]
    :then [[(not [?i :inbox-item/kind _])]]})
