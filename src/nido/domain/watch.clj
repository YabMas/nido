(ns nido.domain.watch
  "A watch: a standing wait a workstream holds, to wake its conductor when a condition holds or
   when it lapses. It is set by the conductor (or by the core itself, when a retried session is to
   come up), fired by control once its condition holds or its lapse has come, withdrawn, or ended
   with the workstream. Only the conditions decided over the workstream's own state and the clock
   are declared here: a unit's session reaching a status, the review claim being free, a time.")

(def Watch
  [:map
   [:watch/id :string]
   [:watch/kind {:doc "what it waits for"} [:enum :session :review-claim-free :time]]
   [:watch/unit-of-work {:lexicon/ref :unit-of-work :optional true
                         :doc "for a session watch: the unit whose session it waits on"} :string]
   [:watch/status {:optional true :doc "for a session watch: the status it waits for"}
    [:enum :none :ready :failed :stopped :destroyed]]
   [:watch/at {:optional true :doc "for a time watch: the time it waits for"} :int]
   [:watch/by {:doc "who set it"} [:enum :conductor :person :unit :core]]
   [:watch/set-at {:doc "when it was set"} :int]
   [:watch/lapses-at {:doc "when it lapses unfired"} :int]])

(def behaviour
  '{:lexicon/behaviour :watch
    :lexicon/doc "A standing wait: wake the conductor when its condition holds, or when it lapses."
    :lexicon/queries
    [{:name watch/eight-open
      :doc "the workstream holds eight watches (the most it may hold): eight ids, each before the next"
      :params []
      :where [[?a :watch/id _] [?b :watch/id _] [(compare ?a ?b) ?ab] [(< ?ab 0)]
              [?c :watch/id _] [(compare ?b ?c) ?bc] [(< ?bc 0)]
              [?d :watch/id _] [(compare ?c ?d) ?cd] [(< ?cd 0)]
              [?e :watch/id _] [(compare ?d ?e) ?de] [(< ?de 0)]
              [?f :watch/id _] [(compare ?e ?f) ?ef] [(< ?ef 0)]
              [?g :watch/id _] [(compare ?f ?g) ?fg] [(< ?fg 0)]
              [?h :watch/id _] [(compare ?g ?h) ?gh] [(< ?gh 0)]]}
     {:name watch/more-than-eight-open
      :doc "the workstream holds a ninth watch beyond eight"
      :params []
      :where [[?a :watch/id _] [?b :watch/id _] [(compare ?a ?b) ?ab] [(< ?ab 0)]
              [?c :watch/id _] [(compare ?b ?c) ?bc] [(< ?bc 0)]
              [?d :watch/id _] [(compare ?c ?d) ?cd] [(< ?cd 0)]
              [?e :watch/id _] [(compare ?d ?e) ?de] [(< ?de 0)]
              [?f :watch/id _] [(compare ?e ?f) ?ef] [(< ?ef 0)]
              [?g :watch/id _] [(compare ?f ?g) ?fg] [(< ?fg 0)]
              [?h :watch/id _] [(compare ?g ?h) ?gh] [(< ?gh 0)]
              [?i :watch/id _] [(compare ?h ?i) ?hi] [(< ?hi 0)]]}
     {:name watch/room :doc "the workstream holds fewer watches than it may (eight)" :params []
      :where [(not (watch/eight-open))]}
     {:name watch/readiness-on :doc "an open watch waits for the unit's session to be ready" :params [?u]
      :where [[?x :watch/kind :session] [?x :watch/unit-of-work ?u] [?x :watch/status :ready]]}
     {:name watch/lapse :doc "how long a watch waits before it lapses: what its setter named, else a day"
      :params [?named ?lapse]
      :cases [{:case "named" :where [[(some? ?named)] [(identity ?named) ?lapse]]}
              {:case "a day" :where [[(nil? ?named)] [(identity 86400000) ?lapse]]}]}
     {:name watch/holds :doc "what it waits for holds now, over the workstream's own state and the clock" :params [?x]
      :cases [{:case "the unit's session has the status it waits for"
               :where [[?x :watch/kind :session] [?x :watch/unit-of-work ?u] [?x :watch/status ?st]
                       [?u :unit-of-work/session ?s] [?s :session/status ?st]]}
              {:case "nobody holds the review claim"
               :where [[?x :watch/kind :review-claim-free] (not [?c :review-claim/id _])]}
              {:case "its time has come"
               :where [[?x :watch/kind :time] [?x :watch/at ?at] (now ?t) [(>= ?t ?at)]]}]}
     {:name watch/lapsed :doc "its lapse has come" :params [?x]
      :where [[?x :watch/lapses-at ?l] (now ?t) [(>= ?t ?l)]]}]
    :lexicon/requirements
    [{:name watch/on-a-workstream :doc "It is set on a workstream: one recorded, or holding units." :params [?w]
      :refusal :no-such-workstream
      :holds [(or-join [?w] (and [?w :workstream/recorded? true] [?w :workstream/discarded? false])
                       [?u :unit-of-work/id _])]}
     {:name watch/lapse-well-formed :doc "The lapse it names, if any, is a positive number of ms." :params [?named]
      :refusal :lapse-malformed :holds [(or [(nil? ?named)] [(> ?named 0)])]}
     {:name watch/lapse-within-seven-days :doc "It lapses within seven days." :params [?lapse]
      :refusal :lapse-beyond-seven-days :holds [[(<= ?lapse 604800000)]]}
     {:name watch/room :doc "The workstream may hold another watch." :params []
      :refusal :too-many-watches :holds [(watch/room)]}
     {:name watch/room-or-takeover
      :doc "The workstream may hold another watch, or this one takes over the readiness watch open on the same unit."
      :params [?u ?st] :refusal :too-many-watches
      :holds [(or-join [?u ?st] (and [(= ?st :ready)] (watch/readiness-on ?u)) (watch/room))]}
     {:name watch/lapsed :doc "Its lapse has come." :params [?x] :refusal :watch-not-lapsed :holds [(watch/lapsed ?x)]}
     {:name watch/holds :doc "What it waits for holds." :params [?x] :refusal :watch-does-not-hold
      :holds [(watch/holds ?x)]}
     {:name watch/settable
      :doc "A watch may be set on the workstream: in this order, the first that fails is the refusal."
      :params [?w ?named ?lapse]
      :all [watch/on-a-workstream workstream/not-closed watch/lapse-well-formed watch/lapse-within-seven-days]}]
    :lexicon/actions
    [{:name :watch/set-on-session
      :doc "The conductor sets a watch for a unit's session to reach a status. A readiness watch takes over the one open on the same unit."
      :by :conductor
      :input [[:w ?w [:ref :workstream]] [:u ?u [:ref :unit-of-work]] [:status ?st [:schema [:enum :ready :failed]]]
              [:by ?by [:schema [:enum :conductor :person :unit]]] [:lapse-ms ?named [:schema :lapse-ms]]]
      :where [(now ?t) (watch/lapse ?named ?lapse) [(+ ?t ?lapse) ?until]]
      :requires [(watch/settable ?w ?named ?lapse) (watch/room-or-takeover ?u ?st)]
      :effects [[:for-each [[(= ?st :ready)] (watch/readiness-on ?u) [?o :watch/kind :session] [?o :watch/unit-of-work ?u]
                            [?o :watch/status :ready]]
                 [:delete ?o :watch]]
                [:create _ :watch {:watch/kind :session :watch/unit-of-work ?u :watch/status ?st :watch/by ?by
                                   :watch/set-at ?t :watch/lapses-at ?until}]]
      :enacts {:command :set-watch :keys {:u [:on :unit] :status [:on :status] :by :by :lapse-ms :lapse-ms}
               :const {:on {:kind :session} :why "w"} :now true}}

     {:name :watch/set-on-claim
      :doc "The conductor sets a watch for the review claim to be free."
      :by :conductor
      :input [[:w ?w [:ref :workstream]] [:by ?by [:schema [:enum :conductor :person :unit]]]
              [:lapse-ms ?named [:schema :lapse-ms]]]
      :where [(now ?t) (watch/lapse ?named ?lapse) [(+ ?t ?lapse) ?until]]
      :requires [(watch/settable ?w ?named ?lapse) (watch/room)]
      :effects [[:create _ :watch {:watch/kind :review-claim-free :watch/by ?by :watch/set-at ?t :watch/lapses-at ?until}]]
      :enacts {:command :set-watch :keys {:by :by :lapse-ms :lapse-ms} :const {:on {:kind :review-claim-free} :why "w"}
               :now true}}

     {:name :watch/set-at-time
      :doc "The conductor sets a watch for a time to come."
      :by :conductor
      :input [[:w ?w [:ref :workstream]] [:at ?at [:schema [:enum 30 100 300]]]
              [:by ?by [:schema [:enum :conductor :person :unit]]] [:lapse-ms ?named [:schema :lapse-ms]]]
      :where [(now ?t) (watch/lapse ?named ?lapse) [(+ ?t ?lapse) ?until]]
      :requires [(watch/settable ?w ?named ?lapse) (watch/room)]
      :effects [[:create _ :watch {:watch/kind :time :watch/at ?at :watch/by ?by :watch/set-at ?t :watch/lapses-at ?until}]]
      :enacts {:command :set-watch :keys {:at [:on :at] :by :by :lapse-ms :lapse-ms} :const {:on {:kind :time} :why "w"}
               :now true}}

     {:name :watch/withdraw
      :doc "The conductor withdraws a watch it no longer needs."
      :by :conductor
      :input [[:x ?x [:ref :watch]]]
      :effects [[:delete ?x :watch]]
      :enacts {:command :withdraw-watch :keys {:x :watch}}}

     {:name :watch/fire
      :doc "Control fires a watch: once what it waits for holds, or once its lapse has come. The conductor hears it."
      :by :control
      :input [[:x ?x [:ref :watch]] [:how ?how [:schema [:enum :fired :lapsed]]]]
      :cases [{:case "it lapsed" :where [[(= ?how :lapsed)]] :requires [(watch/lapsed ?x)]}
              {:case "what it waits for holds" :where [[(= ?how :fired)]] :requires [(watch/holds ?x)]}]
      :effects [[:delete ?x :watch]
                [:create _ :inbox-item {:inbox-item/kind :watch-fired :inbox-item/status :unheard}]]
      :enacts {:command :fire-watch :keys {:x :watch :how :how} :now true}}]

    :lexicon/obligations
    [{:name :watch/owes-firing
      :doc "Control owes firing a watch whose condition holds."
      :actor :control
      :whenever [(watch/holds ?x)]
      :owes [[:watch/fire {:x ?x :how :fired}]]}
     {:name :watch/owes-lapsing
      :doc "Control owes lapsing a watch whose lapse has come."
      :actor :control
      :whenever [(watch/lapsed ?x) (not (watch/holds ?x))]
      :owes [[:watch/fire {:x ?x :how :lapsed}]]}]

    :lexicon/invariants
    [{:name :watch/at-most-eight :system :too-many-watches
      :doc "A workstream holds at most eight watches."
      :about [?x :watch]
      :violation [(watch/more-than-eight-open)]}
     {:name :watch/one-readiness-per-unit :system :two-readiness-watches
      :doc "At most one watch waits for a unit's session to be ready."
      :about [?x :watch]
      :violation [[?x :watch/kind :session] [?x :watch/status :ready] [?x :watch/unit-of-work ?u]
                  [?y :watch/kind :session] [?y :watch/status :ready] [?y :watch/unit-of-work ?u] [(not= ?x ?y)]]}
     {:name :watch/lapses-within-seven-days :system :watch-lapse-out-of-bounds
      :doc "A watch lapses within seven days of being set."
      :about [?x :watch]
      :violation [[?x :watch/set-at ?s] [?x :watch/lapses-at ?l] [(- ?l ?s) ?d] [(> ?d 604800000)]]}]})

(def scenario
  '{:lexicon/scenario "a watch on a unit's session fires once the session comes up, and the conductor hears it"
    :steps [[:unit-of-work/open {:w "ws" :u "u1" :project "p1" :goal "go"}]
            [:watch/set-on-session {:w "ws" :u "u1" :status :ready :by :conductor :lapse-ms 700000000}
             :refused :lapse-beyond-seven-days]
            [:watch/set-on-session {:w "ws" :u "u1" :status :ready :by :conductor :lapse-ms 100}]
            [:watch/set-on-session {:w "ws" :u "u1" :status :ready :by :person :lapse-ms 100}]
            [:time/passes {:by 5}]
            [:session/came-up {:s "u1" :cwd "/w/a"}]
            [:watch/fire {:x "w2" :how :lapsed} :refused :watch-not-lapsed]
            [:watch/fire {:x "w2" :how :fired}]]
    :then [[(not [?x :watch/id _])] [[?i :inbox-item/kind :watch-fired]]]})
