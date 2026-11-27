(ns nido.coordinator.source.github-test
  "The :github adapter: merged pull requests paged back to a persisted cursor, assigned issues
   diffed against the last listing, each change one event; nothing advances past a failed
   delivery."
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing use-fixtures]]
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
                gh/list-merged-prs    (fn [& _] {:status :ok :prs [(pr 3 "2026-11-26T10:00:00Z")]})]
    (let [out (atom [])
          {:keys [result state]} (src/pass sc {} (collecting out :delivered))]
      (is (= :ok result))
      (is (empty? @out) "the backlog of merges is history, not events")
      (is (= "2026-11-26T10:00:00Z" (:merged-cursor state))))))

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
  ;; A listing holds only the newest `limit` merges of the interval: the pass lists again below
  ;; the oldest one it held, so the older merges are delivered before the cursor moves past them.
  (let [all   [(pr 1 "2026-11-26T11:00:00Z") (pr 2 "2026-11-26T12:00:00Z")
               (pr 3 "2026-11-26T13:00:00Z") (pr 4 "2026-11-26T14:00:00Z")]
        asked (atom [])]
    (with-redefs [gh-config/load-config (fn [_] {:repo "o/r"})
                  src/merged-page-limit 2
                  gh/list-merged-prs    (fn [_ limit since & [until]]
                                          (swap! asked conj [since until])
                                          {:status :ok
                                           :prs (->> all
                                                     (filter #(and (>= (compare (:merged-at %) since) 0)
                                                                   (or (nil? until) (<= (compare (:merged-at %) until) 0))))
                                                     (sort-by :merged-at #(compare %2 %1))
                                                     (take limit) vec)})]
      (let [out (atom [])
            {:keys [result state]} (src/pass sc {:merged-cursor "2026-11-26T10:00:00Z"}
                                             (collecting out :delivered))]
        (is (= :ok result))
        (is (= ["o/r#1" "o/r#2" "o/r#3" "o/r#4"] (mapv :event-id @out))
            "every merge of the interval, oldest first — none left out by the listing's cap")
        (is (= "2026-11-26T14:00:00Z" (:merged-cursor state)))
        (is (= [nil "2026-11-26T13:00:00Z" "2026-11-26T12:00:00Z" "2026-11-26T11:00:00Z"] (mapv second @asked))
            "each listing again below the oldest it held, its bound inclusive")))))

(deftest the-whole-assigned-set-is-read-past-the-listing-cap
  ;; Three issues stay assigned and one, #1, stops being: a listing capped at one would see only
  ;; part of the set. The pass grows the listing until it comes back short, so the issues past
  ;; the cap are delivered and the real unassignment is too.
  (let [assigned [{:number 2 :updated-at "T2"} {:number 3 :updated-at "T3"} {:number 4 :updated-at "T4"}]]
    (with-redefs [gh-config/load-config   (fn [_] {:repo "o/r" :issues {:assignee "@me"}})
                  gh/list-merged-prs      (fn [& _] {:status :ok :prs []})
                  src/assigned-limit      1
                  gh/list-assigned-issues (fn [_ _ limit] {:status :ok :issues (vec (take limit assigned))})]
      (let [out (atom [])
            s   (:state (src/pass sc {:merged-cursor "c" :assigned {1 {:number 1 :updated-at "T1"}}}
                                  (collecting out :delivered)))]
        (is (= #{"issue-assigned:o/r#2@T2" "issue-assigned:o/r#3@T3" "issue-assigned:o/r#4@T4"
                 "issue-unassigned:o/r#1@T1"}
               (set (map :event-id @out))))
        (is (= #{2 3 4} (set (keys (:assigned s)))))))))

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
                  gh/list-assigned-issues (fn [& _] {:status :ok :issues @listed})]
      (let [out (atom [])
            s1  (:state (src/pass sc {:merged-cursor "c"} (collecting out :delivered)))]
        (is (= ["issue-assigned:o/r#1@T1" "issue-assigned:o/r#2@T2"] (sort (map :event-id @out)))
            "the first listing delivers the backlog: nothing fires on an issue by itself")
        (reset! out [])
        (reset! listed [{:number 2 :url "u2" :title "b" :updated-at "T2"}])
        (let [s2 (:state (src/pass sc s1 (collecting out :delivered)))]
          (is (= ["issue-unassigned:o/r#1@T1"] (mapv :event-id @out)))
          (is (= "issue-unassigned" (-> @out first :payload :kind)))
          (reset! out [])
          (src/pass sc s2 (collecting out :delivered))
          (is (empty? @out) "an unchanged listing delivers nothing"))))))

(deftest a-gh-error-is-the-pass-result-the-poller-settles
  (with-redefs [gh-config/load-config (fn [_] {:repo "o/r"})
                gh/list-merged-prs    (fn [& _] {:error :auth})]
    (is (= {:error :auth} (:result (src/pass sc {:merged-cursor "c"} (fn [_] :delivered)))))
    (testing "through the poller, an auth refusal opens the breaker"
      (let [h (src/start-instance! sc (fn [_] :delivered) {:manual? true})]
        ((:poll-now! h))
        (is (= :open (:breaker (sst/read-state (sources/state-key sc)))))
        ((:stop! h))))))

(deftest a-project-without-github-edn-does-nothing
  (with-redefs [gh-config/load-config (fn [_] nil)
                gh/list-merged-prs    (fn [& _] (throw (ex-info "must not list" {})))]
    (is (= :ok (:result (src/pass sc {} (fn [_] :delivered)))))))
