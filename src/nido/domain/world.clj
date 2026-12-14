(ns nido.domain.world
  "The world's clock. Time is a fact like any other: `now` is the one attribute of the one `world`
   entity, it only moves forward, and only time passing moves it (`:time/passes`, which a domain
   with a clock has without declaring it). An action reads `now`; a consequence may wait for `now`
   to pass a time an entity holds (`[:passes ?e attribute]`).")

(def World
  [:map
   [:world/id :string]
   [:world/now {:doc "the time now, in ms"} :int]])

(def behaviour
  '{:lexicon/behaviour :world
    :lexicon/doc "The clock every action reads its time from."
    :lexicon/queries
    [{:name now :doc "the time now" :params [?t] :where [["world" :world/now ?t]]}]})
