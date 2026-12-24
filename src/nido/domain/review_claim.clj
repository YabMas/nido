(ns nido.domain.review-claim
  "A review claim: the one review loop working on a workstream, under a lease. Control takes,
   renews, releases or lets it lapse; the lease is read against the world's clock.")

(def ReviewClaim
  [:map
   [:review-claim/id {:doc "named as its workstream: a workstream has one claim at most"} :string]
   [:review-claim/workstream {:lexicon/ref :workstream :lexicon/parent true} :string]
   [:review-claim/loop {:doc "the loop holding it"} :string]
   [:review-claim/kind {:doc "what the loop reviews"} [:enum :diff-review :design-round]]
   [:review-claim/lease-until {:doc "when its lease, as taken, runs out"} :int]])

(def behaviour
  '{:lexicon/behaviour :review-claim
    :lexicon/doc "The one review loop working on a workstream, under a lease control renews, releases or lets lapse."
    :lexicon/queries
    [{:name review-claim/held-by :doc "the workstream's claim is held by the loop" :params [?w ?l]
      :where [[?c :review-claim/workstream ?w] [?c :review-claim/loop ?l]]}
     {:name review-claim/passed :doc "the lease the claim was taken under has run out" :params [?w]
      :where [[?c :review-claim/workstream ?w] [?c :review-claim/lease-until ?u] (now ?t) [(<= ?u ?t)]]}]
    :lexicon/requirements
    [{:name review-claim/free-or-mine :doc "Nobody holds the claim, or the loop does." :params [?w ?l] :refusal :claim-held
      :holds [(or (not [?c :review-claim/workstream ?w]) (review-claim/held-by ?w ?l))]}
     {:name review-claim/held :doc "Some loop holds the claim." :params [?w] :refusal :lapse-needs-a-loop-and-lease
      :holds [[?c :review-claim/workstream ?w]]}
     {:name review-claim/mine :doc "The loop holds the claim." :params [?w ?l] :refusal :claim-not-held
      :holds [(review-claim/held-by ?w ?l)]}
     {:name review-claim/passed :doc "Its lease has run out." :params [?w] :refusal :lease-not-passed
      :holds [(review-claim/passed ?w)]}]
    :lexicon/actions
    [{:name :review-claim/take
      :doc "Control takes the claim for a loop, leased from now; its holder taking it again is granted again."
      :by :control
      :input [[:w ?w [:ref :workstream]] [:loop ?l [:schema [:enum "r1" "r2"]]]
              [:kind ?k [:schema [:enum :diff-review :design-round]]] [:lease-ms ?ms [:schema [:enum 50 80]]]]
      :where [(now ?t) [(+ ?t ?ms) ?until]]
      :requires [(workstream/recorded ?w) (review-claim/free-or-mine ?w ?l)]
      :cases [{:case "nobody holds it: taken" :where [(not [?c :review-claim/workstream ?w])]
               :effects [[:create ?w :review-claim {:review-claim/workstream ?w :review-claim/loop ?l :review-claim/kind ?k
                                                    :review-claim/lease-until ?until}]]}
              {:case "the loop holds it: granted again, and nothing recorded changes" :where [(review-claim/held-by ?w ?l)]}]
      :enacts {:command :take-review-claim :keys {:loop :loop :kind :kind :lease-ms :lease-ms} :const {:target nil} :now true}}
     {:name :review-claim/renew
      :doc "Control renews the loop's lease; the renewed lease is control's, and nothing recorded changes."
      :by :control
      :input [[:w ?w [:ref :workstream]] [:loop ?l [:schema [:enum "r1" "r2"]]] [:lease-ms ?ms [:schema [:enum 50 80]]]]
      :requires [(review-claim/mine ?w ?l)]
      :enacts {:command :renew-review-claim :keys {:loop :loop :lease-ms :lease-ms} :now true}}
     {:name :review-claim/release
      :doc "Control releases the loop's claim."
      :by :control
      :input [[:w ?w [:ref :workstream]] [:loop ?l [:schema [:enum "r1" "r2"]]]]
      :requires [(review-claim/mine ?w ?l)]
      :effects [[:for-each [[?c :review-claim/workstream ?w]] [:delete ?c :review-claim]]]
      :enacts {:command :release-review-claim :keys {:loop :loop}}}
     {:name :review-claim/lapse
      :doc "Control lets the loop's claim lapse once its lease has run out."
      :by :control
      :input [[:w ?w [:ref :workstream]] [:loop ?l [:schema [:enum "r1" "r2"]]]]
      :requires [(review-claim/held ?w) (review-claim/mine ?w ?l) (review-claim/passed ?w)]
      :effects [[:for-each [[?c :review-claim/workstream ?w]] [:delete ?c :review-claim]]]
      :enacts {:command :lapse-review-claim :keys {:loop :loop} :now true :stamp :the-held-lease}}]
    :lexicon/obligations
    [{:name :review-claim/owes-a-lapse
      :doc "Control owes letting a claim lapse once its lease has run out."
      :actor :control
      :whenever [(review-claim/passed ?w) [?c :review-claim/workstream ?w] [?c :review-claim/loop ?l]]
      :owes [[:review-claim/lapse {:w ?w :loop ?l}] [:review-claim/release {:w ?w :loop ?l}]]}]})

(def scenario
  '{:lexicon/scenario "a claim lapses only once its lease has run out"
    :steps [[:workstream/create {:w "ws" :project :nido :lands :pr-squash}]
            [:review-claim/take {:w "ws" :loop "r1" :kind :diff-review :lease-ms 50}]
            [:review-claim/take {:w "ws" :loop "r2" :kind :diff-review :lease-ms 50} :refused :claim-held]
            [:review-claim/lapse {:w "ws" :loop "r1"} :refused :lease-not-passed]
            [:time/passes {:by 60}]
            [:review-claim/lapse {:w "ws" :loop "r1"}]]
    :then [[(not [?c :review-claim/workstream "ws"])]]})
