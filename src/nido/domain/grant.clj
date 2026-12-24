(ns nido.domain.grant
  "A grant: what the person allowed the workstream, a merge or an intent, and it has not yet spent.")

(def Grant
  [:map
   [:grant/id {:doc "named as its kind: the workstream holds one of each at most"} :string]
   [:grant/kind {:doc "what it grants"} [:enum :merge :intent]]])

(def behaviour
  '{:lexicon/behaviour :grant
    :lexicon/doc "What the person granted the workstream, a merge or an intent, and it has not yet spent."
    :lexicon/requirements
    [{:name grant/not-held :doc "The workstream holds no grant of the kind." :params [?k] :refusal :already-granted
      :holds [(not [?g :grant/kind ?k])]}
     {:name grant/held :doc "The workstream holds a grant of the kind." :params [?k] :refusal :not-granted
      :holds [[?g :grant/kind ?k]]}]
    :lexicon/actions
    [{:name :grant/give
      :doc "The person grants the workstream a merge or an intent."
      :by :person
      :input [[:kind ?k [:schema [:enum :merge :intent]]]]
      :requires [(grant/not-held ?k)]
      :effects [[:create _ :grant {:grant/kind ?k}]]
      :enacts {:command :give-grant :keys {:kind :grant} :const {:by "p"}}}
     {:name :grant/spend
      :doc "The conductor spends a grant the workstream holds; a change queued under a spent Land leaves the queue."
      :by :conductor
      :input [[:kind ?k [:schema [:enum :merge :intent]]]]
      :requires [(grant/held ?k) (landing/grant-not-being-pushed ?k)]
      :effects [[:for-each [[?g :grant/kind ?k]] [:delete ?g :grant]]
                [:for-each [[(= ?k :merge)] [?l :landing/step ?s]] [:move ?l :landing/step [?s :withdrawn]]]]
      :enacts {:command :spend-grant :keys {:kind :grant}}}]
    :lexicon/consequences
    [{:name :grant/a-merge-grant-is-heard
      :doc "The conductor hears that the person granted a merge, unless the Land queued the change: nothing else tells a unit to land."
      :when [:completed :grant/give {:kind :merge}]
      :order 2
      :where [[?g :grant/kind :merge] (not [?l :landing/unit-of-work _])]
      :then [[:create _ :inbox-item {:inbox-item/kind :landing-granted :inbox-item/status :unheard}]]}]})

(def scenario
  '{:lexicon/scenario "a merge spends the merge grant"
    :steps [[:grant/give {:kind :merge}]
            [:grant/give {:kind :merge} :refused :already-granted]
            [:unit-of-work/open {:w "ws" :u "u1" :project "p1" :goal "go"}]
            [:unit-of-work/record-merge {:u "u1"}]
            [:grant/spend {:kind :merge} :refused :not-granted]]
    :then [[(not [?g :grant/kind :merge])]]})
