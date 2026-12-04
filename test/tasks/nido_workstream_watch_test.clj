(ns tasks.nido-workstream-watch-test
  "The watch verb: a person or a unit's process sets, lists and withdraws a watch through the same
   core commands the conductor's tools send."
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.core.buffer :as buffer]
   [nido.core.domain :as d]
   [nido.test.fake-core :as fake-core]
   [tasks.nido-workstream :as task]))

(def ^:private opts {:project "brian" :ws-id "ws-1"})

(deftest a-person-sets-lists-and-withdraws-a-watch
  (fake-core/with-fake-core
    (fn [c]
      (fake-core/seed! c :brian "ws-1" [{:command :create-workstream :identity {:project :brian :created-at "2026-12-05"}}
                                        {:command :open-unit :unit "u" :project "brian" :goal "g" :session-cwd "/w"}])
      (let [out (task/watch* (assoc opts :on "{:kind :review-claim-free}" :why "the review lets go"
                                    :lapse-minutes "90"))
            st  (get @(:states c) "brian/ws-1")
            w   (get-in st [:watches "w1"])]
        (is (str/starts-with? out "Set w1 (set by person"))
        (is (= :person (:by w)))
        (is (= (* 90 60000) (- (:lapses-at w) (:set-at w))))
        (testing "it is the same command the conductor's watch tool sends, by another setter"
          (let [tool ((get-in @#'buffer/tools ["watch" :command]) {:condition {:kind "review-claim-free"} :why "x"})]
            (is (= (dissoc tool :by :why) {:command :set-watch :on {:kind "review-claim-free"}}))
            (is (= (:on w) (#'d/parse-condition (:on tool))) "and both are held as the same parsed condition"))))
      (is (str/includes? (task/watch* opts) "w1") "with nothing else it lists the open watches")
      (let [inbox (:inbox (get @(:states c) "brian/ws-1"))]
        (is (str/includes? (task/watch* (assoc opts :withdraw "w1")) "nobody is woken"))
        (is (empty? (:watches (get @(:states c) "brian/ws-1"))))
        (is (= inbox (:inbox (get @(:states c) "brian/ws-1"))) "the withdrawal put nothing in the inbox"))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no-such-watch" (task/watch* (assoc opts :withdraw "w1"))))
      (is (= "No source instance is recorded running." (task/watch* (assoc opts :sources true)))))))
