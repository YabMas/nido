(ns nido.coordinator.lane.notion-sync-test
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is are testing]]
   [nido.platform.core :as core]
   [nido.boot.intake :as intake]
   [nido.coordinator.lane.notion-sync :as ns-sync]
   [nido.coordinator.source.notion-pages :as np]
   [nido.coordinator.record.entry :as entry]
   [nido.core.client :as client]
   [nido.coordinator.record.workstream :as ws]
   [nido.notion.client :as notion]))

(def ^:private me "me-id")

(defn- poll-and-react!
  "One :notion-pages pass over the project's linked pages, each event handed to the Lane's
   consumer as the intake host hands it — every page, since no pass has been seen before."
  [project cfg]
  (np/pass {:type :notion-pages :project project} {} "tok"
           (fn [{:keys [payload event-id]}]
             ;; the fixture pages carry no edit time; a pass of one edit is what this reads
             (ns-sync/on-page-changed! project (assoc payload :event-id event-id
                                                      :edited-time (or (:edited-time payload) "2026-11-27T10:00:00Z"))
                                       cfg)
             :delivered)
           intake/linked-pages))

(defn- action
  "Convenience: run sync-action with the defaults and a given status/ballholders/stage."
  [status ballholders current-stage]
  (ns-sync/sync-action {:status         status
                        :ballholder-ids (set ballholders)
                        :me             me
                        :terminal       ns-sync/default-terminal
                        :status->stage  ns-sync/default-status->stage
                        :current-stage  current-stage}))

(deftest sync-action-truth-table
  (testing "terminal statuses close :done regardless of ball holder"
    (are [status bh] (= :close-done (action status bh :triage))
      "Done"     []
      "Not Done" [me]
      "Done"     ["someone-else"]))
  (testing "non-terminal, claimed by someone else → drop"
    (is (= :close-dropped (action "In progress" ["someone-else"] :triage)))
    (is (= :close-dropped (action "Review" ["a" "b"] :triage))))
  (testing "non-terminal, mine or unassigned → advance to mapped stage"
    (is (= [:advance :in-progress] (action "In progress" [me] :triage)))
    (is (= [:advance :in-progress] (action "In progress" [] :triage)))
    (is (= [:advance :ready]       (action "Not Started" [] :triage)))
    (is (= [:advance :ready]       (action "On Hold" [] :in-progress)))
    (is (= [:advance :done]        (action "Review" [me] :in-progress))))
  (testing "idempotent: mapped stage already current → no-op"
    (is (= :noop (action "In progress" [] :in-progress)))
    (is (= :noop (action "Needs verification" [] :triage))))
  (testing "unknown / missing status, mine or unassigned → no-op"
    (is (= :noop (action "Some Weird Status" [] :triage)))
    (is (= :noop (action nil [] :triage))))
  (testing "unknown status but claimed by other still drops"
    (is (= :close-dropped (action "Some Weird Status" ["other"] :triage)))))

(defn- with-tmp
  "Run f with a fresh temp nido-root (mirrors github_merge_test)."
  [f]
  (let [tmp (fs/create-temp-dir)]
    (try (with-redefs [core/nido-root (constantly (str tmp))]
           (f tmp))
         (finally (fs/delete-tree tmp)))))

(defn- write-config! [tmp project m]
  (let [p (fs/path tmp "projects" (name project) "notion-sync.edn")]
    (fs/create-dirs (fs/parent p))
    (spit (str p) (pr-str m))))

(deftest load-config-absent-returns-nil
  (with-tmp (fn [_] (is (nil? (ns-sync/load-config :brian))))))

(deftest load-config-without-me-returns-nil
  (with-tmp
    (fn [tmp]
      (write-config! tmp :brian {:poll "10m"})
      (is (nil? (ns-sync/load-config :brian))
          ":me is required — no way to tell 'claimed by me' from 'by someone else'"))))

(deftest load-config-merges-defaults
  (with-tmp
    (fn [tmp]
      (write-config! tmp :brian {:me "me-id"})
      (let [c (ns-sync/load-config :brian)]
        (is (= "me-id" (:me c)))
        (is (= ns-sync/default-terminal (:terminal c)))
        (is (= ns-sync/default-status->stage (:status->stage c)))
        (is (= "10m" (:poll c)))
        (is (false? (:dry-run? c)))))))

(deftest load-config-overrides-defaults
  (with-tmp
    (fn [tmp]
      (write-config! tmp :brian {:me "me-id" :terminal #{"Done"} :dry-run? true :poll "5m"})
      (let [c (ns-sync/load-config :brian)]
        (is (= #{"Done"} (:terminal c)))
        (is (true? (:dry-run? c)))
        (is (= "5m" (:poll c)))))))

(def ^:private page-done
  {:properties {:Status {:status {:name "Done"}}
                (keyword "Ball Holder") {:people []}}})

(def ^:private page-claimed
  {:properties {:Status {:status {:name "In progress"}}
                (keyword "Ball Holder") {:people [{:id "other-id" :name "A Colleague" :object "user"}]}}})

(def ^:private page-mine
  {:properties {:Status {:status {:name "Code Review"}}
                (keyword "Ball Holder") {:people [{:id me :name "Me" :object "user"}]}}})

(def ^:private page-claimed-noname
  {:properties {:Status {:status {:name "In progress"}}
                (keyword "Ball Holder") {:people [{:id "other-id" :object "user"}]}}})

(def ^:private page-no-status
  {:properties {(keyword "Ball Holder") {:people []}}})

(deftest extractors
  (is (= "Done" (ns-sync/page-status page-done)))
  (is (nil? (ns-sync/page-status page-no-status)))
  (is (= #{} (ns-sync/page-ballholder-ids page-done)))
  (is (= #{"other-id"} (ns-sync/page-ballholder-ids page-claimed)))
  (is (= #{me} (ns-sync/page-ballholder-ids page-mine)))
  (is (= "A Colleague" (ns-sync/page-ballholder-name page-claimed me)))
  (is (= "other-id" (ns-sync/page-ballholder-name page-claimed-noname me))
      "no :name on the other holder → falls back to :id")
  (is (= "someone" (ns-sync/page-ballholder-name page-mine me))
      "only ball holder is me → no 'other' holder → 'someone' default"))

(deftest open-notion-workstreams-filters
  (with-tmp
    (fn [_]
      (let [with-ref (ws/create! :brian {:external-refs [{:adapter :notion :id "BR-1" :page-id "P1"}]})
            _no-ref  (ws/create! :brian {:external-refs []})
            closed   (ws/create! :brian {:external-refs [{:adapter :notion :id "BR-2" :page-id "P2"}]})
            done-open (ws/create! :brian {:external-refs [{:adapter :notion :id "BR-3" :page-id "P3"}]})]
        (ws/close! :brian (:id closed) :done)
        (let [ids (set (map :id (ns-sync/open-notion-workstreams :brian)))]
          (is (contains? ids (:id with-ref)) "open + notion ref included")
          (is (contains? ids (:id done-open)) "open workstream at :done STAGE still included (filter is :closed, not stage)")
          (is (not (contains? ids (:id closed))) "closed excluded")
          (is (= 2 (count ids)) "only the two open + notion-ref workstreams; no-ref and closed excluded"))))))

(def ^:private cfg
  {:poll "10m" :me me
   :terminal ns-sync/default-terminal
   :status->stage ns-sync/default-status->stage
   :dry-run? false})

(defn- ws-with [project stage page-id]
  (ws/create! project {:external-refs [{:adapter :notion :id (str "BR-" page-id) :page-id page-id}]}))

(deftest a-report-whose-record-cannot-be-read-is-not-recorded-again
  (with-tmp
    (fn [_]
      (let [id    (:id (ws-with :brian :triage "P-1"))
            event {:event-id "P-1@1" :page-id "P-1" :edited-time "2026-12-26T10:00:00.000Z" :status "In progress"}
            held  #(count (filter (comp #{:notion-status} :kind) (:entries (ws/read-ws :brian id))))]
        (is (true? (ns-sync/record-status! :brian id event)))
        (run! #(reset! % {}) [@#'entry/texts @#'entry/parsed-cache])
        (with-redefs [client/entry-contents (constantly {:error {:message "a blob the log names is not held"} :entries {}})]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"could not be read" (ns-sync/record-status! :brian id event))))
        (is (= 1 (held)))
        (is (false? (ns-sync/record-status! :brian id event)) "read again, it is found")
        (is (= 1 (held)))))))

(deftest a-workstream-whose-record-cannot-be-read-keeps-no-status-from-the-one-behind-it
  (with-tmp
    (fn [_]
      (let [a      (:id (ws-with :brian :triage "P-1"))
            b      (:id (ws-with :brian :triage "P-1"))
            event  (fn [n status] {:event-id (str "P-1@" n) :page-id "P-1" :status status
                                   :edited-time (str "2026-12-26T1" n ":00:00.000Z")})
            status (fn [id] (map :status (ws/entries-of :brian id :notion-status)))
            unread (fn [f] (fn [w kind] (if (and (= a (:id w)) (= :notion-status kind))
                                          (throw (ex-info "could not be read" {}))
                                          (f w kind))))]
        (ns-sync/on-page-status! :brian (event 0 "In progress") nil)
        (with-redefs [entry/every-of (unread entry/every-of)]
          (let [e (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not settled on"
                                        (ns-sync/on-page-status! :brian (event 1 "Review") nil)))]
            (is (= ["could not be read"] (map ex-message (.getSuppressed ^Throwable e))))))
        (is (= ["In progress"] (status a)))
        (is (= ["In progress" "Review"] (status b)))
        (ns-sync/on-page-status! :brian (event 1 "Review") nil)
        (is (= [["In progress" "Review"] ["In progress" "Review"]] (map status [a b]))
            "dispatched again, it reaches the one it missed and doubles nothing")))))

;; The write key's store keeps what a dispatch chose, so an action chosen from a stage that could not
;; be read would be applied, and its note written, once the stage reads again.
(deftest a-stage-that-cannot-be-read-decides-no-action
  (with-tmp
    (fn [_]
      (let [id     (:id (ws-with :brian :triage "P-1"))
            chosen (atom {})
            store  {:refusals (constantly 0) :refused! (constantly nil)
                    :choice   (fn [t k] (get @chosen [t k]))
                    :choose!  (fn [t k ids] (swap! chosen assoc [t k] ids))
                    :marked?  (constantly false) :mark! (constantly nil)}
            event  {:event-id "P-1@1" :page-id "P-1" :status "In progress" :edited-time "2026-12-26T10:00:00.000Z"}
            settle #(ws/with-write-key "event/P-1@1" store
                      (fn [] (ns-sync/on-page-status! :brian event cfg)))
            real   client/entry-contents
            kinds  #(mapv :kind (:entries (ws/read-ws :brian id)))]
        (ws/advance-stage! :brian id :in-progress)
        (run! (fn [c] (reset! c {})) [@#'entry/texts @#'entry/parsed-cache])
        (with-redefs [client/entry-contents (fn [k seqs] (if (some #{1} seqs) {:entries {}} (real k seqs)))]
          (let [e (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not settled on" (settle)))]
            (is (= [[:entry-unread 1 :stage-set]]
                   (map (comp (juxt :reason :seq :kind) ex-data) (.getSuppressed ^Throwable e))))))
        (settle)
        (is (= [:stage-set :notion-status] (kinds)) "already there: no note of a move never made")))))

(deftest poll-reacts-close-drop-advance
  (with-tmp
    (fn [_]
      (let [done    (ws-with :brian :triage "P-done")
            claimed (ws-with :brian :triage "P-claimed")
            mine    (ws-with :brian :triage "P-mine")
            pages   {"P-done" page-done "P-claimed" page-claimed "P-mine" page-mine}]
        (with-redefs [notion/keychain-token (constantly "tok")
                      notion/retrieve-page  (fn [pid _] (get pages pid))]
          (poll-and-react! :brian cfg))
        (is (= :done (:outcome (ws/closure (ws/read-ws :brian (:id done))))))
        (is (= :dropped (:outcome (ws/closure (ws/read-ws :brian (:id claimed))))))
        (let [w (ws/read-ws :brian (:id mine))]
          (is (nil? (ws/closure w)))
          (is (= :in-progress (:stage (ws/newest-choice w))) "Code Review → :in-progress"))
        (testing "actions leave an explanatory ledger entry"
          (is (pos? (count (:entries (ws/read-ws :brian (:id done)))))))))))

(deftest poll-is-idempotent
  (with-tmp
    (fn [_]
      (let [mine  (ws-with :brian :triage "P-mine")
            pages {"P-mine" page-mine}]
        (with-redefs [notion/keychain-token (constantly "tok")
                      notion/retrieve-page  (fn [pid _] (get pages pid))]
          (poll-and-react! :brian cfg)
          (let [after-first (count (:entries (ws/read-ws :brian (:id mine))))]
            (poll-and-react! :brian cfg)
            (let [w (ws/read-ws :brian (:id mine))]
              (is (= :in-progress (:stage (ws/newest-choice w))))
              (is (= after-first (count (:entries w))) "second poll is a no-op, appends nothing"))))))))

(deftest poll-dry-run-mutates-nothing
  (with-tmp
    (fn [_]
      (let [mine  (ws-with :brian :triage "P-mine")
            pages {"P-mine" page-mine}]
        (with-redefs [notion/keychain-token (constantly "tok")
                      notion/retrieve-page  (fn [pid _] (get pages pid))]
          (poll-and-react! :brian (assoc cfg :dry-run? true)))
        (let [w (ws/read-ws :brian (:id mine))]
          (is (nil? (ws/newest-choice w)) "dry-run chooses no stage")
          (is (empty? (:entries w))))))))

(deftest poll-read-error-skips-fail-safe
  (with-tmp
    (fn [_]
      (let [mine  (ws-with :brian :triage "P-mine")
            pages {"P-mine" {:error :http :status 404}}]
        (with-redefs [notion/keychain-token (constantly "tok")
                      notion/retrieve-page  (fn [pid _] (get pages pid))]
          (poll-and-react! :brian cfg))
        (is (nil? (ws/newest-choice (ws/read-ws :brian (:id mine)))) "unreadable page → untouched")))))

(deftest a-failed-settlement-fails-the-dispatch-after-settling-the-rest
  ;; Two workstreams on one page: the first one's settlement throws. The second is still settled,
  ;; and the consumer then throws, so dispatch leaves the envelope claimed to be dispatched again.
  (with-tmp
    (fn [_]
      (let [a (ws-with :brian :triage "P-mine")
            b (ws/create! :brian {:external-refs [{:adapter :notion :id "BR-other" :page-id "P-mine"}]})
            real ws/append-entry!]
        (with-redefs [ws/append-entry! (fn [p id e c] (if (= id (:id a))
                                                        (throw (ex-info "store down" {}))
                                                        (real p id e c)))]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not settled"
                                (ns-sync/on-page-changed! :brian {:event-id "e1" :page-id "P-mine" :status "Code Review"
                                                                  :edited-time "2026-11-27T10:00:00Z"
                                                                  :ballholders [{:id me}]}
                                                          cfg))))
        (is (= :in-progress (:stage (ws/newest-choice (ws/read-ws :brian (:id b)))))
            "the other workstream was settled all the same")))))

(deftest a-page-watched-through-a-url-ref-is-matched-to-its-workstream
  ;; The reading watches the page a ref's URL names when the ref stores no :page-id; the report of
  ;; that page must reach the workstream, or its status changes reach none.
  (with-tmp
    (fn [_]
      (let [url  "https://www.notion.so/team/Fix-the-thing-0123456789abcdef0123456789abcdef"
            pid  (notion/extract-page-id url)
            w    (ws/create! :brian {:external-refs [{:adapter :notion :id "BR-url" :url url}]})]
        (with-redefs [notion/keychain-token (constantly "tok")
                      notion/retrieve-page  (fn [p _] (when (= pid p) page-mine))]
          (poll-and-react! :brian cfg))
        (is (= :in-progress (:stage (ws/newest-choice (ws/read-ws :brian (:id w)))))
            "the report of the page its URL names is settled on it")))))

(deftest load-config-warns-missing-me-only-once
  (with-tmp
    (fn [tmp]
      (reset! @#'ns-sync/!warned-missing-me #{})
      (write-config! tmp :brian {:poll "10m"})   ; config present but no :me
      (let [sw (java.io.StringWriter.)
            pw (java.io.PrintWriter. sw)]
        (binding [*err* pw]
          (is (nil? (ns-sync/load-config :brian)))
          (is (nil? (ns-sync/load-config :brian)))
          (.flush pw))
        (is (= 1 (count (re-seq #"missing :me" (str sw))))
            "warns once per project across repeated ticks, not on every call")))))
