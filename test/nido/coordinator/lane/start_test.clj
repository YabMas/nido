(ns nido.coordinator.lane.start-test
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.lane.brief :as brief]
   [nido.session.lifecycle :as lifecycle]
   [nido.coordinator.lane.start :as start]
   [nido.coordinator.record.standing :as standing]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.workstream :as ws]
   [nido.github.client :as gh]
   [nido.notion.client :as notion]
   [nido.platform.config :as config]
   [nido.platform.core :as core]))

(defn- with-tmp [f]
  (let [tmp (fs/create-temp-dir)]
    (try (with-redefs [core/nido-root (constantly (str tmp))]
           (cstate/ensure-dirs!) (f))
         (finally (fs/delete-tree tmp)))))

(defn- kinds [ws-id] (mapv :kind (:entries (ws/read-ws :brian ws-id))))

(def ^:private real-ticket-brief brief/ticket-brief)

(defn- with-start
  "Call `f` with the external legs of a start stubbed, given {:briefs}: the Notion page
   reads as one word, and each read is recorded in :briefs."
  [f]
  (let [briefs (atom [])]
    (with-redefs [brief/ticket-brief             (fn [ref _tok]
                                                   (swap! briefs conj ref)
                                                   {:brief "words"})
                  notion/keychain-token          (constantly "tok")
                  notion/update-page-properties! (fn [& _] {:ok true})
                  config/read-projects           (constantly {})]
      (f {:briefs briefs}))))

;; ── start-ticket! ───────────────────────────────────────────────────────────

(deftest a-start-writes-the-tickets-records-and-brings-nothing-up
  (with-tmp
    (fn []
      (with-start (fn [{:keys [briefs]}]
        (let [w   (ws/create! :brian {:external-refs [{:adapter :notion :id "BR-7" :page-id "PG7"
                                                       :title "Firefox loading"}]})
              res (start/start-ticket! :brian {:ws-id (:id w)})
              w'  (ws/read-ws :brian (:id w))]
          (is (= {:decision :started :ws-id (:id w)} res))
          (is (= :in-progress (standing/chosen-stage :brian (:id w) w')))
          (is (some? (standing/person-started-at w')) "the start is a person's")
          (is (empty? (fs/list-dir (cstate/runs-dir))) "no Run is minted")
          (is (= 1 (count @briefs)))
          (is (= :ticket (first (kinds (:id w))))
              "the ticket's words land before the start's own entries")))))))

(deftest a-ticket-already-told-is-not-transcribed-again
  (with-tmp
    (fn []
      (with-start (fn [{:keys [briefs]}]
        (let [w (ws/create! :brian {:external-refs [{:adapter :notion :id "BR-8" :page-id "PG8"}]})]
          (ws/append-entry! :brian (:id w) {:kind :ticket} "already told")
          (is (= :started (:decision (start/start-ticket! :brian {:ws-id (:id w)}))))
          (is (empty? @briefs))))))))

(deftest refusals-write-nothing
  (with-tmp
    (fn []
      (with-start (fn [_]
        (testing "no such workstream"
          (is (= {:decision :no-such-workstream} (start/start-ticket! :brian {:ws-id "ws-nope"}))))
        (testing "closed"
          (let [w (ws/create! :brian {:external-refs [{:adapter :notion :id "BR-9" :page-id "PG9"}]})]
            (ws/close! :brian (:id w) :done)
            (is (= {:decision :closed} (start/start-ticket! :brian {:ws-id (:id w)})))))
        (testing "owed Notion words with no page to read them from"
          (with-redefs [brief/ticket-brief real-ticket-brief]
            (let [w (ws/create! :brian {:external-refs [{:adapter :notion :id "BR-10"}]})]
              (is (= {:decision :ticket-unreadable} (start/start-ticket! :brian {:ws-id (:id w)})))
              (is (empty? (kinds (:id w)))))))
        (testing "a Notion page whose read failed: a session is never handed its title alone"
          (with-redefs [brief/ticket-brief (constantly {:unreadable "Notion answered 502"})]
            (let [w (ws/create! :brian {:external-refs [{:adapter :notion :id "BR-11" :page-id "PG11" :title "T"}]})]
              (is (= {:decision :ticket-unreadable} (start/start-ticket! :brian {:ws-id (:id w)})))
              (is (empty? (kinds (:id w))) "nothing is recorded, so the next start owes its words still"))))
        (testing "an unreadable GitHub issue whose words are owed"
          (with-redefs [gh/view-issue (constantly {:error :not-found})]
            (let [w (ws/create! :nido {:external-refs [{:adapter :github-issue :id "o/r#4"}]})]
              (is (= {:decision :ticket-unreadable} (start/start-ticket! :nido {:ws-id (:id w)}))))))
        (testing "a ticket no workstream carries yet: the refusal leaves none behind"
          (with-redefs [brief/ticket-brief (constantly {:unreadable "Notion answered 502"})]
            (is (= {:decision :ticket-unreadable}
                   (start/start-ticket! :brian {:ref {:adapter :notion :id "BR-12" :page-id "PG12"}})))
            (is (nil? (ws/find-by-ref-id :brian "BR-12"))))))))))

(deftest a-start-by-ref-mints-and-fills-the-page-id-from-the-caller
  (with-tmp
    (fn []
      (with-start (fn [{:keys [briefs]}]
        (let [res (start/start-ticket! :brian {:ref {:adapter :notion :id "BR-11" :page-id "PG11"
                                                     :title "T"}})]
          (is (= :started (:decision res)))
          (is (= "PG11" (:page-id (first @briefs))))
          (is (= [:activated :ticket] (take 2 (kinds (:ws-id res)))))
          (is (= [{:adapter :notion :id "BR-11" :page-id "PG11" :title "T"}]
                 (:external-refs (ws/read-ws :brian (:ws-id res)))))))))))

;; Another start of the same ticket mints and tells it while this one reads the page.
(deftest a-start-uses-the-workstream-another-minted-while-the-ticket-was-read
  (with-tmp
    (fn []
      (with-start (fn [_]
        (let [ref   {:adapter :notion :id "BR-13" :page-id "PG13" :title "T"}
              other (atom nil)]
          (with-redefs [brief/ticket-brief
                        (fn [& _]
                          (let [w (ws/create! :brian {:external-refs [ref]})]
                            (ws/append-entry! :brian (:id w) {:kind :ticket} "told by the other")
                            (reset! other (:id w))
                            {:brief "told by this one"}))]
            (let [res (start/start-ticket! :brian {:ref ref})]
              (is (= {:decision :started :ws-id @other} res))
              (is (= 1 (count (filter #{:ticket} (kinds @other)))) "told once")))))))))

;; Both read the ticket before either mints, and a mint is slow, so nothing but the lock parts them.
(deftest two-starts-of-one-ticket-at-once-make-one-workstream
  (with-tmp
    (fn []
      (with-start (fn [_]
        (let [reading (atom 0)
              both    (promise)
              create! ws/create!]
          (with-redefs [brief/ticket-brief (fn [& _]
                                             (when (= 2 (swap! reading inc)) (deliver both true))
                                             (deref both 5000 nil)
                                             {:brief "words"})
                        ws/create!         (fn [& args] (Thread/sleep 300) (apply create! args))]
            (let [start #(start/start-ticket! :brian {:ref {:adapter :notion :id "BR-14" :page-id "PG14"}})
                  [a b] (mapv deref [(future (start)) (future (start))])]
              (is (= 2 @reading) "neither found a workstream before it read")
              (is (= :started (:decision a) (:decision b)))
              (is (= (:ws-id a) (:ws-id b)))
              (is (= 1 (count (ws/list-ids :brian))))
              (is (= 1 (count (filter #{:ticket} (kinds (:ws-id a))))) "told once")))))))))

(deftest a-github-issue-start-records-the-issue-as-the-brief
  (with-tmp
    (fn []
      (with-start (fn [_]
        (with-redefs [gh/view-issue (constantly {:issue {:title "Crash" :url "https://gh/4" :body "it crashes"}})]
          (let [w   (ws/create! :nido {:external-refs [{:adapter :github-issue :id "o/r#4"}]})
                res (start/start-ticket! :nido {:ws-id (:id w)})]
            (is (= :started (:decision res)))
            (is (= :ticket (first (mapv :kind (:entries (ws/read-ws :nido (:id w))))))))))))))

;; ── the Notion properties a start writes ───────────────────────────────────

(defn- props-for [on-start]
  (let [calls (atom [])]
    (with-redefs [config/read-projects           (constantly {"brian" {:on-start on-start}})
                  notion/keychain-token          (constantly "tok")
                  notion/retrieve-page           (fn [_ _] {:properties {:Participants {:people [{:id "existing-1"}
                                                                                                 {:id "jaap"}]}}})
                  notion/update-page-properties! (fn [pg props _] (swap! calls conj [pg props]) {:ok true})]
      (#'start/write-start-properties! :brian "PAGE1"))
    @calls))

(deftest start-properties-default-the-status-property-name
  (is (= [["PAGE1" {"Status" {:status {:name "In progress"}}}]]
         (props-for {:notion-status "In progress"}))))

(deftest start-properties-honour-an-explicit-property
  (is (= [["PAGE1" {"State" {:status {:name "In progress"}}}]]
         (props-for {:notion-status "In progress" :property "State"}))))

(deftest start-properties-set-ball-holder-and-merge-participants
  (is (= [["PAGE1" {"Status"       {:status {:name "In progress"}}
                    "Ball Holder"  {:people [{:id "jaap"}]}
                    "Participants" {:people [{:id "existing-1"} {:id "jaap"}]}}]]
         (props-for {:notion-status "In progress" :ball-holder "jaap" :add-participants ["jaap"]}))))

(deftest start-properties-skip-participants-when-the-page-is-unreadable
  (let [calls (atom [])]
    (with-redefs [config/read-projects           (constantly {"brian" {:on-start {:notion-status "In progress"
                                                                                  :ball-holder "jaap"
                                                                                  :add-participants ["jaap"]}}})
                  notion/keychain-token          (constantly "tok")
                  notion/retrieve-page           (fn [_ _] {:error :network})
                  notion/update-page-properties! (fn [pg props _] (swap! calls conj [pg props]) {:ok true})]
      (#'start/write-start-properties! :brian "PAGE1"))
    (is (= [["PAGE1" {"Status" {:status {:name "In progress"}} "Ball Holder" {:people [{:id "jaap"}]}}]]
           @calls)
        "participants are never clobbered")))

(deftest start-properties-are-best-effort
  (is (empty? (props-for nil)) "no configuration, no write")
  (with-redefs [config/read-projects           (constantly {"brian" {:on-start {:notion-status "x"}}})
                notion/keychain-token          (constantly "tok")
                notion/update-page-properties! (fn [& _] (throw (ex-info "boom" {})))]
    (is (nil? (#'start/write-start-properties! :brian "PAGE1")) "a throwing client never propagates"))
  (with-redefs [config/read-projects           (constantly {"brian" {:on-start {:notion-status "x"}}})
                notion/keychain-token          (constantly nil)
                notion/update-page-properties! (fn [& _] (throw (ex-info "must not call" {})))]
    (is (nil? (#'start/write-start-properties! :brian "PAGE1")) "no token, no write")))
