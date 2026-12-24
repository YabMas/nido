(ns nido.domain.operator-ask
  "An operator ask: a decision put to the person. It binds the calls waiting on it — one or several
   units' calls, or the conductor's own — and holds still what it concerns until the person (or the
   conductor) answers or withdraws it, which settles every call it binds.")

(def OperatorAsk
  [:map
   [:operator-ask/id :string]
   [:operator-ask/status {:doc "open until answered or withdrawn"
                          :lexicon/lifecycle {:doc "answered or withdrawn once" :initial #{:open}
                                              :edges {:open #{:answered :withdrawn}} :terminal #{:answered :withdrawn}}}
    [:enum :open :answered :withdrawn]]
   [:operator-ask/binds {:lexicon/ref :job :lexicon/card [1 :n] :lexicon/inverse [0 1]
                         :lexicon/while '[[?self :operator-ask/status :open] (not [?self :operator-ask/kind _])]
                         :verdict/system {:at-least-one :open-ask-binds-nothing :inverse-at-most-one :call-bound-twice}
                         :doc "the calls waiting on its answer"}
    [:set :string]]
   [:operator-ask/kind {:optional true
                        :doc "for a question nido raises itself, which binds no call, holds nothing still and is worded the same each time: what it is about"}
    [:enum :landing-interrupted]]
   [:operator-ask/concerns {:lexicon/ref :unit-of-work :optional true
                            :doc "the unit it is about; none means the whole workstream"} :string]
   [:operator-ask/question {:optional true :doc "the decision, as one question"} :string]
   [:operator-ask/explored {:optional true :doc "the context its answer depends on"} :string]
   [:operator-ask/options {:optional true :doc "the branches of the decision"} [:set :string]]])

(def behaviour
  '{:lexicon/behaviour :operator-ask
    :lexicon/doc "A decision put to the person, binding the calls that wait on its answer."
    :lexicon/queries
    [{:name operator-ask/holds-still
      :doc "an ask holds a unit still: the unit it concerns (every unit when it concerns none), and the unit of each call it binds"
      :params [?a ?u]
      :cases [{:case "the unit it concerns" :where [[?a :operator-ask/concerns ?u] (not [?a :operator-ask/kind _])]}
              {:case "every unit, when it concerns none" :where [[(missing? ?a :operator-ask/concerns)] (not [?a :operator-ask/kind _]) [?u :unit-of-work/id _]]}
              {:case "the unit of each call it binds" :where [[?a :operator-ask/binds ?j] [?j :job/unit-of-work ?u]]}]}
     {:name operator-ask/decision-ready
      :doc "it puts one decision: a well-formed question, the context explored, and options"
      :params [?content]
      :where [[(get ?content :ask/question) ?q] (job/well-formed ?q)
              [(get ?content :ask/explored) ?e] (not [(blank? ?e)])
              [(get ?content :ask/options) ?os] (not [(empty? ?os)])]}
     {:name operator-ask/fit-to-put
      :doc "it is a decision the conductor wrote, or a conductor turn's own call, put as it was asked: its question alone is held to its form"
      :params [?js ?content]
      :cases [{:case "one decision" :where [[(identity ?js) _] (operator-ask/decision-ready ?content)]}
              {:case "a conductor turn's own call"
               :where [[(identity ?js) [?j ...]] (not [?j :job/unit-of-work _])
                       [(get ?content :ask/question) ?q] (job/well-formed ?q)]}]}]
    :lexicon/requirements
    [{:name operator-ask/open :doc "It is open." :params [?a] :refusal :ask-not-open :holds [[?a :operator-ask/status :open]]}
     {:name operator-ask/binds-a-call :doc "It binds at least one call." :params [?js] :refusal :ask-binds-no-call
      :holds [[(count ?js) ?n] [(> ?n 0)]]}
     {:name operator-ask/binds-asked-calls :doc "Every job it binds stopped on a call." :params [?js]
      :refusal :binds-a-job-not-asked
      :holds [(not [(identity ?js) [?j ...]] (not [?j :job/status :asked]))]}
     {:name operator-ask/binds-free-calls :doc "No call it binds is bound already." :params [?js] :refusal :call-already-bound
      :holds [(not [(identity ?js) [?j ...]] (job/bound ?j))]}
     {:name operator-ask/conductors-call-alone :doc "A conductor turn's call is put to the person alone, never with others."
      :params [?js] :refusal :conductor-ask-binds-only-its-own-call
      :holds [(not [(identity ?js) [?j ...]] (not [?j :job/unit-of-work _]) [(count ?js) ?n] [(> ?n 1)])]}
     {:name operator-ask/concerns-an-open-unit :doc "It concerns no unit, or an open one." :params [?c]
      :refusal :concerns-no-open-unit
      :holds [(or [(nil? ?c)] [?c :unit-of-work/status :open])]}
     {:name operator-ask/fit-to-put :doc "It puts one decision to the person, or a conductor turn's own question."
      :params [?js ?content] :refusal :ask-not-decision-ready
      :holds [(operator-ask/fit-to-put ?js ?content)]}]
    :lexicon/actions
    [{:name :operator-ask/raise
      :doc "The conductor puts a decision to the person, binding the calls that wait on it; every running job of the units it holds still is cancelled."
      :by :conductor
      :input [[:a ?a [:mint :operator-ask]] [:js ?js [:refs :job {:max 3}]]
              [:c ?c [:maybe-ref :unit-of-work]] [:content ?content [:schema :ask-content]]]
      :where [[(get ?content :ask/question) ?q] [(get ?content :ask/explored) ?e] [(get ?content :ask/options) ?os]]
      :requires [(operator-ask/binds-a-call ?js) (operator-ask/binds-asked-calls ?js) (operator-ask/binds-free-calls ?js)
                 (operator-ask/conductors-call-alone ?js) (operator-ask/concerns-an-open-unit ?c)
                 (operator-ask/fit-to-put ?js ?content)]
      :effects [[:create ?a :operator-ask {:operator-ask/status :open :operator-ask/binds ?js :operator-ask/concerns ?c
                                           :operator-ask/question ?q :operator-ask/explored ?e :operator-ask/options ?os}]]
      :enacts {:command :raise-operator-ask :keys {:a :ask :js :binds :c :concerns :content :content}}}

     {:name :operator-ask/answer
      :doc "The person (or the conductor) answers an open ask; every call it binds is settled with the answer."
      :by #{:person :conductor}
      :input [[:a ?a [:ref :operator-ask]] [:answer ?x [:schema :text]] [:by ?by [:schema [:enum :person :conductor]]]]
      :requires [(operator-ask/open ?a) (landing/ask-lets-go ?a ?x)]
      :moves {?a {:operator-ask/status [:open :answered]}}
      :effects [[:for-each [[?a :operator-ask/kind :landing-interrupted] [(= ?x "Try the landing again")] [?l :landing/step ?s]]
                 [:move ?l :landing/step [?s :waiting]] [:set ?l :landing/interruptions 0]]
                [:for-each [[?a :operator-ask/kind :landing-interrupted] [(not= ?x "Try the landing again")] [?l :landing/step ?s]]
                 [:move ?l :landing/step [?s :withdrawn]]]
                [:for-each [[?a :operator-ask/kind :landing-interrupted] [(not= ?x "Try the landing again")] [?g :grant/kind :merge]]
                 [:delete ?g :grant]]
                [:for-each [[?a :operator-ask/binds ?j] [?j :job/status :asked]]
                 [:move ?j :job/status [:asked :resolved]] [:retract ?j :job/call]
                 [:set ?j :job/resolution :answered] [:set ?j :job/reply ?x]]]
      :enacts {:command :answer-operator-ask :keys {:a :ask :answer :answer :by :by}}}

     {:name :operator-ask/withdraw
      :doc "The person (or the conductor) withdraws an open ask with a reason; every call it binds is refused with it."
      :by #{:person :conductor}
      :input [[:a ?a [:ref :operator-ask]] [:reason ?x [:schema :text]] [:by ?by [:schema [:enum :person :conductor]]]]
      :requires [(operator-ask/open ?a) (landing/ask-lets-go ?a "withdrawn")]
      :moves {?a {:operator-ask/status [:open :withdrawn]}}
      :effects [[:for-each [[?a :operator-ask/kind :landing-interrupted] [?l :landing/step ?s]]
                 [:move ?l :landing/step [?s :withdrawn]]]
                [:for-each [[?a :operator-ask/kind :landing-interrupted] [?g :grant/kind :merge]] [:delete ?g :grant]]
                [:for-each [[?a :operator-ask/binds ?j] [?j :job/status :asked]]
                 [:move ?j :job/status [:asked :resolved]] [:retract ?j :job/call]
                 [:set ?j :job/resolution :refused] [:set ?j :job/reply ?x]]]
      :enacts {:command :withdraw-operator-ask :keys {:a :ask :reason :reason :by :by}}}]

    :lexicon/consequences
    [{:name :operator-ask/raising-cancels-what-it-holds-still
      :doc "Raising an ask cancels every running job of the units it holds still."
      :when [:completed :operator-ask/raise {:a ?a}]
      :where [(operator-ask/holds-still ?a ?u) [?k :job/unit-of-work ?u] [?k :job/status :running]]
      :moves {?k {:job/status [:running :cancelled]}}}
     {:name :operator-ask/the-persons-answer-is-heard
      :doc "The conductor hears what the person answered, but not that a landing is to be tried again: the queue does that."
      :when [:completed :operator-ask/answer {:a ?a :by :person :answer ?x}]
      :where [(not [?a :operator-ask/kind :landing-interrupted] [(= ?x "Try the landing again")])]
      :then [[:create _ :inbox-item {:inbox-item/kind :ask-answered :inbox-item/ask ?a :inbox-item/status :unheard}]]}
     {:name :operator-ask/the-persons-withdrawal-is-heard
      :doc "The conductor hears that the person withdrew an ask."
      :when [:completed :operator-ask/withdraw {:a ?a :by :person}]
      :then [[:create _ :inbox-item {:inbox-item/kind :ask-answered :inbox-item/ask ?a :inbox-item/status :unheard}]]}]

    :lexicon/obligations
    [{:name :operator-ask/owes-the-persons-decision
      :doc "The person owes every open ask an answer or a withdrawal."
      :actor :person
      :whenever [[?a :operator-ask/status :open]]
      :owes [[:operator-ask/answer {:a ?a :by :person}] [:operator-ask/withdraw {:a ?a :by :person}]]}]

    :lexicon/invariants
    [{:name :operator-ask/binds-only-waiting-calls :system :open-ask-binds-resolved-call
      :doc "An open ask binds only calls still waiting."
      :about [?a :operator-ask]
      :violation [[?a :operator-ask/status :open] [?a :operator-ask/binds ?j] (not [?j :job/status :asked])]}]})

(def scenario
  '{:lexicon/scenario "one ask binds the calls of two units, and its answer settles both"
    :steps [[:unit-of-work/open {:w "ws" :u "u1" :project "p1" :goal "go"}]
            [:unit-of-work/open {:w "ws" :u "u2" :project "p1" :goal "go"}]
            [:session/came-up {:s "u1" :cwd "/w/a"}]
            [:session/came-up {:s "u2" :cwd "/w/b"}]
            [:job/start-in-unit {:j "j1" :u "u1" :instructions "go"}]
            [:job/start-in-unit {:j "j2" :u "u2" :instructions "go"}]
            [:job/asked {:j "j1" :call {:call/key "c1" :call/question "Ship it now?" :call/explored "looked" :call/options ["go"]}}]
            [:job/asked {:j "j2" :call {:call/key "c2" :call/question "Ship it now?" :call/explored "looked" :call/options ["go"]}}]
            [:operator-ask/raise {:a "a1" :js #{} :c nil
                                  :content {:ask/question "Ship both now?" :ask/explored "both asked" :ask/options ["yes"]}}
             :refused :ask-binds-no-call]
            [:operator-ask/raise {:a "a1" :js #{"j1" "j2"} :c nil
                                  :content {:ask/question "Ship both now?" :ask/explored "" :ask/options ["yes"]}}
             :refused :ask-not-decision-ready]
            [:operator-ask/raise {:a "a1" :js #{"j1" "j2"} :c nil
                                  :content {:ask/question "Ship both now?" :ask/explored "both asked" :ask/options ["yes"]}}]
            [:operator-ask/answer {:a "a1" :answer "yes" :by :person}]]
    :then [[["j1" :job/status :resolved]] [["j2" :job/status :resolved]] [["j1" :job/reply "yes"]] [["j2" :job/reply "yes"]]
           [[?i :inbox-item/kind :ask-answered] [?i :inbox-item/ask "a1"]]]})
