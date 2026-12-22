(ns nido.coordinator.source.github-test
  "The :github adapter: merged pull requests paged back to a persisted cursor, assigned issues
   diffed against the last listing, each change one event; nothing advances past a failed
   delivery."
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [malli.core :as m]
   [nido.coordinator.record.clock :as clock]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.source.github :as src]
   [nido.coordinator.source.registry :as sources]
   [nido.coordinator.source.state :as sst]
   [nido.github.client :as gh]
   [nido.github.config :as gh-config]
   [nido.platform.core :as core]))

(use-fixtures :each
  (fn [t] (let [d (fs/create-temp-dir)]
            (with-redefs [core/nido-root (fn [] (str d))]
              (cstate/ensure-dirs!) (t)))))

(def sc {:type :github :project :brian :repo "o/r"})

(defn- pr [n at] {:number n :url (str "u" n) :title (str "t" n) :merged-at at :base "main"})

(defn- collecting [out answer] (fn [e] (swap! out conj e) answer))

(deftest the-first-listing-sets-the-cursor-and-delivers-nothing
  (with-redefs [gh-config/load-config (fn [_] {:repo "o/r"})
                gh/list-merged-prs    (fn [& _] {:status :ok :prs [(pr 3 "2026-11-26T10:00:00Z")]})
                clock/now-iso         (constantly "2026-11-27T09:00:00Z")]
    (let [out (atom [])
          {:keys [result state]} (src/pass sc {} (collecting out :delivered))]
      (is (= :ok result))
      (is (empty? @out) "the backlog of merges is history, not events")
      (is (= "2026-11-27T09:00:00Z" (:merged-cursor state)) "seeded at the present")
      (testing "the next pass, nothing merged since, delivers no historical merge"
        (with-redefs [gh/list-merged-prs (fn [_ _ since & _]
                                           {:status :ok :prs (filterv #(>= (compare (:merged-at %) since) 0)
                                                                      [(pr 3 "2026-11-26T10:00:00Z")])})]
          (src/pass sc state (collecting out :delivered))
          (is (empty? @out)))))))

(deftest merges-since-the-cursor-are-delivered-oldest-first-and-advance-it
  (let [asked (atom nil)]
    (with-redefs [gh-config/load-config (fn [_] {:repo "o/r"})
                  gh/list-merged-prs    (fn [_ _ since & _] (reset! asked since)
                                          {:status :ok :prs [(pr 5 "2026-11-26T12:00:00Z")
                                                             (pr 4 "2026-11-26T11:00:00Z")]})]
      (let [out (atom [])
            {:keys [result state]} (src/pass sc {:merged-cursor "2026-11-26T10:00:00Z"}
                                             (collecting out :delivered))]
        (is (= "2026-11-26T10:00:00Z" @asked) "a restart reads back to the cursor, however long it was down")
        (is (= :ok result))
        (is (= ["o/r#4" "o/r#5"] (mapv :event-id @out)))
        (is (= {:kind "pr-merged" :repo "o/r" :pr "o/r#4" :number 4 :url "u4" :title "t4"
                :merged-at "2026-11-26T11:00:00Z" :base "main" :project "brian"}
               (:payload (first @out))))
        (is (= "2026-11-26T12:00:00Z" (:merged-cursor state)))))))

(deftest merges-past-a-full-listing-are-paged-back-to-the-cursor
  ;; gh lists merged pull requests newest-CREATED first, not by merge time: a listing that fills
  ;; its cap can leave out a merge of any time in its interval. The pass splits the interval by
  ;; merge time until every listing comes back short, so no merge is left out whatever the order.
  ;; #1 was created first and merged last — the one a merge-time paging would skip for good.
  (let [all   [(pr 1 "2026-11-26T14:00:00Z") (pr 2 "2026-11-26T11:00:00Z")
               (pr 3 "2026-11-26T12:00:00Z") (pr 4 "2026-11-26T13:00:00Z")]
        asked (atom [])]
    (with-redefs [gh-config/load-config (fn [_] {:repo "o/r"})
                  clock/now-iso         (constantly "2026-11-26T15:00:00Z")
                  src/merged-page-limit 2
                  gh/list-merged-prs    (fn [_ limit since & [until]]
                                          (swap! asked conj [since until])
                                          {:status :ok
                                           :prs (->> all
                                                     (filter #(and (>= (compare (:merged-at %) since) 0)
                                                                   (or (nil? until) (<= (compare (:merged-at %) until) 0))))
                                                     (sort-by :number >)       ; gh's order: newest created first
                                                     (take limit) vec)})]
      (let [out (atom [])
            {:keys [result state]} (src/pass sc {:merged-cursor "2026-11-26T10:00:00Z"}
                                             (collecting out :delivered))]
        (is (= :ok result))
        (is (= ["o/r#2" "o/r#3" "o/r#4" "o/r#1"] (mapv :event-id @out))
            "every merge of the interval, oldest merge first — none left out by the listing's cap")
        (is (= "2026-11-26T14:00:00Z" (:merged-cursor state)))
        (is (every? (fn [[since until]] (and since until)) @asked)
            "every listing bounded by merge time at both ends")))))

(deftest merges-of-one-second-that-fill-the-search-cap-are-read-from-the-whole-listing
  ;; More merges in one second than a search answers: no narrower interval exists, so they are
  ;; picked out of the unsearched listing, asked for again with more while it fills its limit.
  (let [all (into [(pr 9 "2026-11-26T09:00:00Z")]
                  (map #(pr % "2026-11-26T12:00:00Z")) (range 1 6))]
    (with-redefs [gh-config/load-config   (fn [_] {:repo "o/r"})
                  clock/now-iso           (constantly "2026-11-26T15:00:00Z")
                  src/merged-page-limit   2
                  src/whole-listing-limit 4
                  gh/list-merged-prs      (fn [_ limit & [since until]]
                                            {:status :ok
                                             :prs (->> all
                                                       (filter #(or (nil? since) (>= (compare (:merged-at %) since) 0)))
                                                       (filter #(or (nil? until) (<= (compare (:merged-at %) until) 0)))
                                                       (take limit) vec)})]
      (let [out (atom [])
            {:keys [result state]} (src/pass sc {:merged-cursor "2026-11-26T10:00:00Z"}
                                             (collecting out :delivered))]
        (is (= :ok result))
        (is (= #{"o/r#1" "o/r#2" "o/r#3" "o/r#4" "o/r#5"} (set (map :event-id @out)))
            "every merge of that second, and none from before the cursor")
        (is (= 5 (count @out)))
        (is (= "2026-11-26T12:00:00Z" (:merged-cursor state)))))))

(deftest an-assigned-listing-is-read-up-to-its-bound-and-one-past-it-is-an-error
  (let [asked  (atom [])
        issues (fn [n] (for [k (range 1 (inc n))]
                         {:number k :url (str "u" k) :title "t" :updated-at "2026-11-26T12:00:00Z"}))
        prior  {9 {:number 9 :url "u9" :title "t" :updated-at "2026-11-26T11:00:00Z"}}
        run    (fn [there prior]
                 (reset! asked [])
                 (let [out (atom [])]
                   (with-redefs [gh-config/load-config      (fn [_] {:repo "o/r" :issues {:assignee "@me"}})
                                 gh/list-merged-prs         (fn [& _] {:status :ok :prs []})
                                 src/assigned-listing-bound 3
                                 gh/list-assigned-issues    (fn [_ _ limit]
                                                              (swap! asked conj limit)
                                                              {:status :ok :issues (vec (take limit (issues there)))})]
                     (assoc (src/pass sc {:merged-cursor "2026-11-26T10:00:00Z" :assigned prior}
                                      (collecting out :delivered))
                            :out @out))))]
    (testing "a listing that ends at the bound is whole"
      (let [{:keys [result state out]} (run 3 {})]
        (is (= :ok result))
        (is (= [4] @asked) "asked for once")
        (is (= 3 (count out)))
        (is (= #{1 2 3} (set (keys (:assigned state)))))))
    (testing "one past the bound delivers nothing and advances nothing"
      (let [{:keys [result state out]} (run 5 prior)]
        (is (= {:error :listing-past-bound} result))
        (is (= [4] @asked) "never asked for more")
        (is (empty? out) "no issue left out is read as departed")
        (is (not (contains? state :assigned)) "the last listing is kept")))))

(deftest assignments-diff-a-complete-listing-and-view-what-departed
  ;; The listing is asked for whole (gh reads it page by page until it ends), and the
  ;; issue that left it is viewed, so its unassignment carries the update time of that change.
  (let [asked (atom [])]
    (with-redefs [gh-config/load-config   (fn [_] {:repo "o/r" :issues {:assignee "@me"}})
                  gh/list-merged-prs      (fn [& _] {:status :ok :prs []})
                  gh/list-assigned-issues (fn [_ _ limit] (swap! asked conj limit)
                                            {:status :ok :issues [{:number 2 :url "u2" :title "b" :updated-at "2026-11-26T12:02:00Z"}]})
                  gh/view-issue           (fn [_ n] {:status :ok :issue {:number n :url "u1" :title "a" :state "OPEN"
                                                                         :assignees [] :updated-at "2026-11-26T12:09:00Z"}})]
      (let [out (atom [])
            s   (:state (src/pass sc {:merged-cursor "2026-11-26T10:00:00Z" :assigned {1 {:number 1 :url "u1" :title "a" :updated-at "2026-11-26T12:01:00Z"}}}
                                  (collecting out :delivered)))]
        (is (and (seq @asked) (every? #{1000001} @asked))
            "every listing asked for once, to one past its bound")
        (is (= #{"issue-assigned:o/r#2@2026-11-26T12:02:00Z" "issue-unassigned:o/r#1@2026-11-26T12:09:00Z"} (set (map :event-id @out))))
        (is (= "2026-11-26T12:09:00Z" (:updated-at (:payload (first (filter #(= "issue-unassigned" (-> % :payload :kind)) @out))))))
        (is (every? #(m/validate src/events (assoc (:payload %) :project "brian")) @out)
            "every issue event is a variant of the source's union, its update time among it")
        (is (= #{2} (set (keys (:assigned s)))))))))

(deftest an-issue-assigned-again-while-its-departure-is-read-is-not-unassigned
  ;; It left the listing, then was assigned again before the view read it: the view's update time
  ;; is the reassignment's, not the unassignment's. Delivered, that unassignment would carry the
  ;; reassignment's version and outrank the real assignment at an equal version for good. Nothing
  ;; is delivered from that pass, nothing advances, and the next pass sees it assigned all along.
  (let [listings (atom [{:status :ok :issues []}
                        {:status :ok :issues [{:number 1 :url "u1" :title "a" :updated-at "T9"}]}])
        prior    {:merged-cursor "2026-11-26T10:00:00Z" :assigned {1 {:number 1 :url "u1" :title "a" :updated-at "T1"}}}]
    (with-redefs [gh-config/load-config   (fn [_] {:repo "o/r" :issues {:assignee "@me"}})
                  gh/list-merged-prs      (fn [& _] {:status :ok :prs []})
                  gh/list-assigned-issues (fn [& _] (let [l (first @listings)]
                                                      (when (next @listings) (swap! listings rest))
                                                      l))
                  gh/view-issue           (fn [_ n] {:status :ok :issue {:number n :url "u1" :title "a" :state "OPEN"
                                                                         :assignees ["me"] :updated-at "T9"}})]
      (let [out (atom [])
            {:keys [result state]} (src/pass sc prior (collecting out :delivered))]
        (is (empty? @out) "no unassignment at the reassignment's version")
        (is (:error result))
        (is (nil? (:assigned state)) "the last complete listing is kept")
        (src/pass sc prior (collecting out :delivered))
        (is (empty? @out) "assigned all along: nothing changed")))))

(deftest an-issue-the-view-cannot-find-departs-at-its-last-listed-update-time
  ;; Its own update time cannot be observed; the version it carries is the one its last complete
  ;; listing reported, a function of the change alone, so two looks at the departure name it
  ;; alike. Issue intake orders an unassignment after an assignment of the same time.
  (with-redefs [gh-config/load-config   (fn [_] {:repo "o/r" :issues {:assignee "@me"}})
                gh/list-merged-prs      (fn [& _] {:status :ok :prs []})
                gh/list-assigned-issues (fn [& _] {:status :ok :issues []})
                gh/view-issue           (fn [& _] {:error :gh :detail "Could not resolve to an issue"})
                clock/now-iso           (constantly "2026-11-27T12:00:00Z")]
    (let [out (atom [])
          s   (:state (src/pass sc {:merged-cursor "2026-11-26T10:00:00Z"
                                    :assigned {1 {:number 1 :url "u1" :title "a" :updated-at "2026-11-26T09:00:00Z"}}}
                                (collecting out :delivered)))]
      (is (= ["issue-unassigned:o/r#1@2026-11-26T09:00:00Z"] (map :event-id @out)))
      (is (= "2026-11-26T09:00:00Z" (-> @out first :payload :updated-at)))
      (is (empty? (:assigned s))))))

(deftest a-failed-assignment-delivery-keeps-only-that-issue-at-the-last-complete-listing
  (with-redefs [gh-config/load-config   (fn [_] {:repo "o/r" :issues {:assignee "@me"}})
                gh/list-merged-prs      (fn [& _] {:status :ok :prs []})
                gh/list-assigned-issues (fn [& _] {:status :ok :issues [{:number 2 :url "u2" :title "b" :updated-at "T2"}
                                                                       {:number 3 :url "u3" :title "c" :updated-at "T3"}]})]
    (let [prior {1 {:number 1 :url "u1" :title "a" :updated-at "T1"}}
          answers (atom [:delivered :failed])
          {:keys [result state]} (with-redefs [gh/view-issue (fn [& _] {:error :gh :detail "Could not resolve to an issue"})]
                                   (src/pass sc {:merged-cursor "2026-11-26T10:00:00Z" :assigned prior}
                                             (fn [_] (let [a (or (first @answers) :delivered)] (swap! answers rest) a))))]
      (is (= {:error :deliver-failed} result))
      (is (= {2 {:number 2 :url "u2" :title "b" :updated-at "T2"}} (:assigned state))
          "#2's assignment and #1's unassignment were delivered and advance; #3's failed and is diffed again")))
  (testing "a delivered unassignment is kept when a sibling fails, so its reassignment is delivered"
    (let [a1     {:number 1 :url "u1" :title "a" :updated-at "T1"}
          listed (atom [{:number 2 :url "u2" :title "b" :updated-at "T2"}])
          out    (atom [])]
      (with-redefs [gh-config/load-config   (fn [_] {:repo "o/r" :issues {:assignee "@me"}})
                    gh/list-merged-prs      (fn [& _] {:status :ok :prs []})
                    gh/list-assigned-issues (fn [& _] {:status :ok :issues @listed})
                    gh/view-issue           (fn [& _] {:status :ok :issue a1})]
        (let [{:keys [state]} (src/pass sc {:merged-cursor "2026-11-26T10:00:00Z" :assigned {1 a1}}
                                        (fn [e] (if (re-find #"assigned:o/r#2" (:event-id e)) :failed :delivered)))
              a1'             (assoc a1 :updated-at "T9")]
          (reset! listed [a1' {:number 2 :url "u2" :title "b" :updated-at "T2"}])
          (src/pass sc state (collecting out :delivered))
          (is (= #{"issue-assigned:o/r#1@T9" "issue-assigned:o/r#2@T2"} (set (map :event-id @out)))
              "#1, unassigned and assigned again, is delivered assigned; #2 is delivered again"))))))

(deftest a-failed-delivery-leaves-the-cursor-before-it
  (with-redefs [gh-config/load-config (fn [_] {:repo "o/r"})
                gh/list-merged-prs    (fn [& _] {:status :ok :prs [(pr 4 "2026-11-26T11:00:00Z")
                                                                   (pr 5 "2026-11-26T12:00:00Z")]})]
    (let [answers (atom [:delivered :failed])
          {:keys [result state]} (src/pass sc {:merged-cursor "2026-11-26T10:00:00Z"}
                                           (fn [_] (let [a (first @answers)] (swap! answers rest) a)))]
      (is (= {:error :deliver-failed} result))
      (is (= "2026-11-26T11:00:00Z" (:merged-cursor state)) "the next pass asks for #5 again"))))

(deftest assignments-are-diffed-against-the-last-listing
  (let [listed (atom [{:number 1 :url "u1" :title "a" :updated-at "T1"}
                      {:number 2 :url "u2" :title "b" :updated-at "T2"}])]
    (with-redefs [gh-config/load-config  (fn [_] {:repo "o/r" :issues {:assignee "@me"}})
                  gh/list-merged-prs     (fn [& _] {:status :ok :prs []})
                  gh/list-assigned-issues (fn [& _] {:status :ok :issues @listed})
                  gh/view-issue          (fn [_ n] {:status :ok :issue {:number n :url "u1" :title "a" :updated-at "T5"}})]
      (let [out (atom [])
            s1  (:state (src/pass sc {:merged-cursor "2026-11-26T10:00:00Z"} (collecting out :delivered)))]
        (is (= ["issue-assigned:o/r#1@T1" "issue-assigned:o/r#2@T2"] (sort (map :event-id @out)))
            "the first listing delivers the backlog: nothing fires on an issue by itself")
        (reset! out [])
        (reset! listed [{:number 2 :url "u2" :title "b" :updated-at "T2"}])
        (let [s2 (:state (src/pass sc s1 (collecting out :delivered)))]
          (is (= ["issue-unassigned:o/r#1@T5"] (mapv :event-id @out)) "its update time as viewed")
          (is (= "issue-unassigned" (-> @out first :payload :kind)))
          (reset! out [])
          (src/pass sc s2 (collecting out :delivered))
          (is (empty? @out) "an unchanged listing delivers nothing"))))))

(deftest a-gh-error-is-the-pass-result-the-poller-settles
  (with-redefs [gh-config/load-config (fn [_] {:repo "o/r"})
                gh/list-merged-prs    (fn [& _] {:error :auth})]
    (is (= {:error :auth} (:result (src/pass sc {:merged-cursor "2026-11-26T10:00:00Z"} (fn [_] :delivered)))))
    (testing "through the poller, an auth refusal opens the breaker"
      (let [h (src/start-instance! sc (fn [_] :delivered) {:manual? true})]
        ((:poll-now! h))
        (is (= :open (:breaker (sst/read-state (sources/state-key sc)))))
        ((:stop! h))))))

(deftest a-project-without-github-edn-does-nothing
  (with-redefs [gh-config/load-config (fn [_] nil)
                gh/list-merged-prs    (fn [& _] (throw (ex-info "must not list" {})))]
    (is (= :ok (:result (src/pass sc {} (fn [_] :delivered)))))))

(deftest a-landing-prs-queue-steps-are-each-one-event-read-only-for-the-prs-the-reading-names
  (let [reads (atom [])
        tl    {:status :ok :merged? false
               :events [{:type :added :id "A1" :at "2026-11-26T12:01:00Z"}
                        {:type :removed :id "R1" :at "2026-11-26T12:02:00Z" :reason "CI failed"}]}]
    (with-redefs [gh-config/load-config   (fn [_] {:repo "o/r"})
                  gh/list-merged-prs      (fn [& _] {:status :ok :prs []})
                  gh/merge-queue-timeline (fn [repo n] (swap! reads conj [repo n]) tl)]
      (let [out (atom [])
            {:keys [result]} (src/pass sc {:merged-cursor "2026-11-26T10:00:00Z"}
                                       (collecting out :delivered)
                                       (fn [project repo] (is (= [:brian "o/r"] [project repo])) [7]))]
        (is (= :ok result))
        (is (= [["o/r" 7]] @reads) "only the PR the landings reading names")
        (is (= [["queue:o/r#7:A1" {:kind "merge-queue-step" :project "brian" :repo "o/r" :pr "o/r#7"
                                   :number 7 :step "added" :queue-event "A1" :at "2026-11-26T12:01:00Z"}]
                ["queue:o/r#7:R1" {:kind "merge-queue-step" :project "brian" :repo "o/r" :pr "o/r#7"
                                   :number 7 :step "removed" :queue-event "R1" :at "2026-11-26T12:02:00Z" :reason "CI failed"}]]
               (mapv (juxt :event-id :payload) @out))
            "each step identified by GitHub's id for it, its removal's reason carried")
        (is (every? #(m/validate src/events (:payload %)) @out))))))

(deftest no-landings-reading-reads-no-queue
  (with-redefs [gh-config/load-config   (fn [_] {:repo "o/r"})
                gh/list-merged-prs      (fn [& _] {:status :ok :prs []})
                gh/merge-queue-timeline (fn [_ _] (throw (ex-info "read" {})))]
    (is (= :ok (:result (src/pass sc {:merged-cursor "2026-11-26T10:00:00Z"} (collecting (atom []) :delivered)))))))

(deftest an-unread-queue-is-warned-about-and-a-failed-step-delivery-fails-the-pass
  (with-redefs [gh-config/load-config (fn [_] {:repo "o/r"})
                gh/list-merged-prs    (fn [& _] {:status :ok :prs []})]
    (with-redefs [gh/merge-queue-timeline (fn [_ _] {:error :gh :detail "boom"})]
      (binding [*err* (java.io.StringWriter.)]
        (is (= :ok (:result (src/pass sc {:merged-cursor "2026-11-26T10:00:00Z"}
                                      (collecting (atom []) :delivered) (constantly [7])))))
        (is (re-find #"o/r#7 unread" (str *err*)))))
    (with-redefs [gh/merge-queue-timeline (fn [_ _] {:status :ok :events [{:type :added :id "A1" :at "t1"}]})]
      (is (= {:error :deliver-failed}
             (:result (src/pass sc {:merged-cursor "2026-11-26T10:00:00Z"}
                                (collecting (atom []) :failed) (constantly [7]))))))))

(deftest a-held-prs-queue-is-read-until-its-steps-are-durable
  (with-redefs [gh-config/load-config   (fn [_] {:repo "o/r"})
                gh/list-merged-prs      (fn [& _] {:status :ok :prs [(pr 7 "2026-11-26T11:00:00Z")]})]
    (let [reads (atom [])
          out   (atom [])
          tl    (fn [_ n] (swap! reads conj n) {:status :ok :events [{:type :added :id "A1" :at "t1"}]})]
      (with-redefs [gh/merge-queue-timeline tl]
        (let [{:keys [result state]} (src/pass sc {:merged-cursor "2026-11-26T10:00:00Z"}
                                               (fn [e] (swap! out conj e)
                                                 (if (= "queue:o/r#7:A1" (:event-id e)) :failed :delivered))
                                               (constantly [7]))]
          (is (= {:error :deliver-failed} result))
          (is (= ["queue:o/r#7:A1" "o/r#7"] (mapv :event-id @out))
              "the merge is delivered: the held PR is read again whatever the reading names")
          (is (= [7] (:held-queues state)))
          (is (= "2026-11-26T11:00:00Z" (:merged-cursor state)))
          (testing "the reading no longer names it — its workstream closed — and its queue is still read"
            (reset! out []) (reset! reads [])
            (let [{:keys [result state]} (src/pass sc state (collecting out :delivered) (constantly []))]
              (is (= :ok result))
              (is (= [7] @reads))
              (is (= ["queue:o/r#7:A1"] (filterv #(re-find #"^queue:" %) (mapv :event-id @out))))
              (is (= [] (:held-queues state)) "its steps durable, it is let go")
              (testing "and once let go, a PR the reading does not name is not read"
                (reset! reads [])
                (src/pass sc state (collecting out :delivered) (constantly []))
                (is (empty? @reads)))))))
      (testing "an unread timeline holds its PR too, the pass only warning"
        (with-redefs [gh/merge-queue-timeline (fn [_ _] {:error :gh :detail "boom"})]
          (binding [*err* (java.io.StringWriter.)]
            (let [{:keys [result state]} (src/pass sc {:merged-cursor "2026-11-26T10:00:00Z"}
                                                   (collecting (atom []) :delivered) (constantly [7]))]
              (is (= :ok result))
              (is (= [7] (:held-queues state))))))))))

(deftest a-released-held-pr-is-let-go-in-the-state-the-poller-persists
  ;; The poller merges a pass's :state over the persisted one, so a pass that releases every held
  ;; PR must say so — an omitted :held-queues would leave the prior holds read forever.
  (let [reads (atom [])
        fail? (atom true)]
    (with-redefs [gh-config/load-config   (fn [_] {:repo "o/r"})
                  gh/list-merged-prs      (fn [& _] {:status :ok :prs []})
                  gh/merge-queue-timeline (fn [_ n] (swap! reads conj n)
                                            {:status :ok :events [{:type :added :id "A1" :at "t1"}]})]
      (sst/write-state! (sources/state-key sc) {:merged-cursor "2026-11-26T10:00:00Z"})
      (let [named (atom [7])
            h     (sources/poller sc #(src/pass sc % (fn [_] (if @fail? :failed :delivered))
                                                (fn [_ _] @named))
                                  {:manual? true})]
        ((:poll-now! h))
        (is (= [7] (:held-queues (sst/read-state (sources/state-key sc)))))
        (reset! fail? false) (reset! named [])
        ((:poll-now! h))
        (is (empty? (:held-queues (sst/read-state (sources/state-key sc))))
            "its steps durable, the persisted state holds it no longer")
        (reset! reads [])
        ((:poll-now! h))
        (is (empty? @reads) "a PR let go and no longer named is not read again")
        ((:stop! h))))))

(deftest a-failed-step-survives-another-repositorys-merge-closing-the-workstream
  ;; One workstream lands PRs in two repositories: o/a#7 and o/b#3, each instance reading the
  ;; landings reading for its own repository. A step of o/a#7 fails to deliver; then o/b's
  ;; instance delivers o/b#3's merge, which closes the workstream, so the reading names neither PR.
  (let [open     (atom true)
        landings (fn [_ repo] (when @open ({"o/a" [7] "o/b" [3]} repo)))
        sc-a     (assoc sc :repo "o/a")
        sc-b     (assoc sc :repo "o/b")
        reads    (atom [])
        out      (atom [])
        fail?    (atom true)
        deliver  (fn [e]
                   (swap! out conj (:event-id e))
                   (cond
                     (and @fail? (= "queue:o/a#7:A1" (:event-id e))) :failed
                     (= "o/b#3" (:event-id e)) (do (reset! open false) :delivered)
                     :else :delivered))]
    (with-redefs [gh-config/load-config   (fn [_] {:repo "o/a"})
                  gh/list-merged-prs      (fn [repo & _]
                                            {:status :ok
                                             :prs (if (= "o/b" repo) [(pr 3 "2026-11-26T11:00:00Z")] [])})
                  gh/merge-queue-timeline (fn [repo n]
                                            (swap! reads conj (str repo "#" n))
                                            {:status :ok :events (if (= "o/a" repo)
                                                                   [{:type :removed :id "A1" :at "t1" :reason "CI failed"}]
                                                                   [])})]
      (let [prior {:merged-cursor "2026-11-26T10:00:00Z"}
            a1    (src/pass sc-a prior deliver landings)
            _b    (src/pass sc-b prior deliver landings)]
        (is (= {:error :deliver-failed} (:result a1)))
        (is (false? @open) "o/b's merge closed the workstream: the reading names no PR")
        (reset! fail? false) (reset! reads [])
        (let [a2 (src/pass sc-a (:state a1) deliver landings)]
          (is (= :ok (:result a2)))
          (is (= ["o/a#7"] @reads) "o/a's instance reads the queue of the PR it held")
          (is (= 2 (count (filter #{"queue:o/a#7:A1"} @out))) "the failed step is delivered again")
          (is (= [] (:held-queues (:state a2)))))))))

(defn- crash-after
  "A deliver! over a queue that takes each identity once, whose state writes fail — the host
   stopping — from the moment it durably took an identity `crash-at?` matches, until `revive!`."
  [crash-at?]
  (let [taken (atom #{}) out (atom []) dead? (atom false)
        write sst/write-state!]
    {:deliver (fn [e] (swap! out conj (:event-id e))
                (if (contains? @taken (:event-id e))
                  :duplicate
                  (do (swap! taken conj (:event-id e))
                      (when (crash-at? (:event-id e)) (reset! dead? true))
                      :delivered)))
     :write   (fn [k s] (if @dead? (throw (ex-info "the host stopped" {})) (write k s)))
     :out out
     :revive! #(reset! dead? false)}))

(deftest a-stop-after-a-delivered-unassignment-still-delivers-the-reassignment
  ;; [catch-up-or-say-so]: an unassignment the queue holds moves the persisted listing with it,
  ;; so the issue assigned again before the restart is a difference the next pass delivers.
  (let [a1     {:number 1 :url "u1" :title "a" :updated-at "T1"}
        listed (atom [])
        {:keys [deliver write out revive!]} (crash-after #(re-find #"^issue-unassigned" %))]
    (with-redefs [gh-config/load-config   (fn [_] {:repo "o/r" :issues {:assignee "@me"}})
                  gh/list-merged-prs      (fn [& _] {:status :ok :prs []})
                  gh/list-assigned-issues (fn [& _] {:status :ok :issues @listed})
                  gh/view-issue           (fn [& _] {:status :ok :issue (assoc a1 :updated-at "T5")})
                  sst/write-state!        write]
      (sst/write-state! (sources/state-key sc) {:merged-cursor "2026-11-26T10:00:00Z" :assigned {1 a1}})
      (let [h (src/start-instance! sc deliver {:manual? true})]
        (is (thrown? Exception ((:poll-now! h))) "the host stops after the unassignment is durable")
        (revive!)
        (reset! listed [(assoc a1 :updated-at "T6")])
        (reset! out [])
        ((:poll-now! h))
        (is (= ["issue-unassigned:o/r#1@T5" "issue-assigned:o/r#1@T6"] @out)
            "the stopped delivery is settled first — a duplicate — then the reassignment delivered")
        (is (= "T6" (get-in (sst/read-state (sources/state-key sc)) [:assigned 1 :updated-at])))
        ((:stop! h))))))

(deftest a-hold-is-persisted-before-a-merge-that-ends-its-reading
  ;; [landing-steps-observed]: a step that failed holds its PR; the merge delivered after it in
  ;; the same pass closes the workstream, so a stop then must not lose the hold.
  (let [named (atom [7])
        fail? (atom true)
        reads (atom [])
        {:keys [deliver write revive!]} (crash-after #{"o/r#7"})
        deliver' (fn [e] (if (and @fail? (= "queue:o/r#7:A1" (:event-id e)))
                           :failed
                           (let [a (deliver e)] (when (= "o/r#7" (:event-id e)) (reset! named [])) a)))]
    (with-redefs [gh-config/load-config   (fn [_] {:repo "o/r"})
                  gh/list-merged-prs      (fn [& _] {:status :ok :prs [(pr 7 "2026-11-26T11:00:00Z")]})
                  gh/merge-queue-timeline (fn [_ n] (swap! reads conj n)
                                            {:status :ok :events [{:type :added :id "A1" :at "t1"}]})
                  sst/write-state!        write]
      (sst/write-state! (sources/state-key sc) {:merged-cursor "2026-11-26T10:00:00Z"})
      (let [h (sources/poller sc #(src/pass sc % deliver' (fn [_ _] @named)) {:manual? true :deliver deliver'})]
        (is (thrown? Exception ((:poll-now! h))) "the host stops after the merge is durable")
        (revive!) (reset! fail? false) (reset! reads [])
        ((:poll-now! h))
        (is (= [7] @reads) "the held PR's queue is read though no reading names it")
        ((:stop! h))))))
