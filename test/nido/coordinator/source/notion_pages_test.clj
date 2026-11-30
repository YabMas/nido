(ns nido.coordinator.source.notion-pages-test
  "The :notion-pages adapter: a linked page of an open workstream is an event when its status or
   ball holder changed, keyed by the change; a failed read or delivery is asked again."
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is use-fixtures]]
   [nido.coordinator.source.registry :as sources]
   [nido.coordinator.source.state :as sst]
   [nido.boot.intake :as intake]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.source.notion-pages :as src]
   [nido.notion.client :as notion]
   [nido.platform.core :as core]))

(use-fixtures :each
  (fn [t] (let [d (fs/create-temp-dir)]
            (with-redefs [core/nido-root (fn [] (str d))]
              (cstate/ensure-dirs!) (t)))))

(def sc {:type :notion-pages :project :brian})

(defn- page [status edited & holders]
  {:last_edited_time edited
   :properties {:Status {:status {:name status}}
                (keyword "Ball Holder") {:people (mapv (fn [id] {:id id :name id}) holders)}}})

(defn- linked! [page-id]
  (ws/create! :brian {:external-refs [{:adapter :notion :id (str "BR-" page-id) :page-id page-id}]}))

(defn- pass*
  "One pass, handed the linked-pages reading the intake host composes."
  [prior token deliver]
  (src/pass sc prior token deliver intake/linked-pages))

(defn- collecting [out answer] (fn [e] (swap! out conj e) answer))

(deftest a-changed-page-is-one-event-and-an-unchanged-one-none
  (linked! "p1")
  (let [pages (atom {"p1" (page "In progress" "E1" "me")})]
    (with-redefs [notion/retrieve-page (fn [pid _] (get @pages pid))]
      (let [out (atom [])
            s1  (:state (pass* {} "tok" (collecting out :delivered)))]
        (is (= ["page:p1@E1|In progress|me"] (mapv :event-id @out))
            "a page not seen before reaches the Lane, so one already terminal is not missed")
        (is (= {:kind "page-changed" :page-id "p1" :project "brian" :edited-time "E1"
                :status "In progress" :ballholders [{:id "me" :name "me"}]}
               (:payload (first @out))))
        (reset! out [])
        (let [s2 (:state (pass* s1 "tok" (collecting out :delivered)))]
          (is (empty? @out) "unchanged, nothing delivered")
          (swap! pages assoc "p1" (page "Done" "E2" "me"))
          (pass* s2 "tok" (collecting out :delivered))
          (is (= ["page:p1@E2|Done|me"] (mapv :event-id @out))))))))

(deftest a-failed-delivery-or-read-is-asked-again
  (linked! "p1")
  (with-redefs [notion/retrieve-page (fn [_ _] (page "Done" "E1"))]
    (let [{:keys [result state]} (pass* {} "tok" (constantly :failed))]
      (is (= {:error :deliver-failed} result))
      (is (empty? (:pages state)) "the page's facts do not advance past a failed delivery")))
  (with-redefs [notion/retrieve-page (fn [_ _] {:error :network})]
    (is (= {:error :read-failed} (:result (pass* {} "tok" (constantly :delivered))))))
  (with-redefs [notion/retrieve-page (fn [_ _] {:error :auth})]
    (is (= {:error :auth} (:result (pass* {} "tok" (constantly :delivered)))))))

(deftest a-closed-workstreams-page-is-not-read
  (let [w (linked! "p1")]
    (ws/close! :brian (:id w) :done)
    (with-redefs [notion/retrieve-page (fn [_ _] (throw (ex-info "must not read" {})))]
      (is (= :ok (:result (pass* {} "tok" (constantly :delivered))))))))

(deftest no-token-is-an-auth-failure
  (is (= :auth (-> (pass* {} nil (constantly :delivered)) :result :error))))

(deftest without-the-reading-no-page-is-read
  (linked! "p1")
  (with-redefs [notion/retrieve-page (fn [_ _] (throw (ex-info "must not read" {})))]
    (is (= {:result :ok :state {:pages {}}} (src/pass sc {} "tok" (constantly :delivered))))))

(deftest a-stop-after-a-delivered-change-still-delivers-the-change-back
  ;; [catch-up-or-say-so]: a page's change the queue holds moves its persisted facts with it, so
  ;; a page back at its old status before the restart is a difference the next pass delivers.
  (let [pages (atom {"p1" (page "In progress" "E1" "me")})
        taken (atom #{}) out (atom []) dead? (atom false)
        write sst/write-state!
        deliver (fn [e] (swap! out conj (:event-id e))
                  (if (contains? @taken (:event-id e))
                    :duplicate
                    (do (swap! taken conj (:event-id e))
                        (when (re-find #"Done" (:event-id e)) (reset! dead? true))
                        :delivered)))]
    (with-redefs [notion/retrieve-page (fn [pid _] (get @pages pid))
                  sst/write-state!     (fn [k s] (if @dead? (throw (ex-info "the host stopped" {})) (write k s)))]
      (let [h (src/start-instance! sc deliver {:token "tok" :manual? true
                                               :linked (fn [_] [{:br "BR-p1" :page-id "p1"}])})]
        ((:poll-now! h))
        (swap! pages assoc "p1" (page "Done" "E2" "me"))
        (is (thrown? Exception ((:poll-now! h))) "the host stops after Done is durable")
        (reset! dead? false)
        (swap! pages assoc "p1" (page "In progress" "E3" "me"))
        (reset! out [])
        ((:poll-now! h))
        (is (= ["page:p1@E2|Done|me" "page:p1@E3|In progress|me"] @out)
            "the stopped delivery is settled first — a duplicate — then the change back delivered")
        ((:stop! h))))))
