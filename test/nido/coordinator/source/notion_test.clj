(ns nido.coordinator.source.notion-test
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is]]
   [malli.core :as m]
   [nido.platform.core :as core]
   [nido.coordinator.record.clock :as clock]
   [nido.coordinator.source.registry :as sources]
   [nido.coordinator.source.notion :as notion-src]
   [nido.coordinator.source.state :as sst]
   [nido.coordinator.record.state :as cstate]
   [nido.platform.io :as io]
   [nido.notion.client :as client]))

;; ---------------------------------------------------------------------------
;; Helpers
;; ---------------------------------------------------------------------------

(defn- with-tmp [f]
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (cstate/ensure-dirs!)
        (f tmp))
      (finally (fs/delete-tree tmp)))))

(defn- write-views! [tmp views-edn]
  (fs/create-dirs (str (fs/path tmp "projects" "brian")))
  (io/write-edn! (str (fs/path tmp "projects" "brian" "notion-views.edn"))
                 views-edn))

(def ^:private default-views
  {:database "db1"
   :views    {:open-bugs {:filter {:property "Type" :select {:equals "bug"}}}}})

(defn- stub-page
  ([id] (stub-page id {}))
  ([id extra]
   (merge {:id id :url (str "u" id) :created_time "t" :last_edited_time "t" :properties {}}
          extra)))

(defn- stub-query-result
  "Returns a stub fn for client/data-source-query that returns the given pages."
  [pages]
  (fn [_ds _token _opts]
    {:status 200 :results pages :has_more false}))

(defn- stub-resolve-ds
  "Returns a stub fn for client/resolve-data-source-id."
  ([] (stub-resolve-ds "ds-1"))
  ([id] (fn [_db _token] id)))

;; ---------------------------------------------------------------------------
;; Tests — snapshot / emission behaviour (rewritten using with-redefs)
;; ---------------------------------------------------------------------------

(deftest first-poll-seeds-snapshot-and-emits-nothing
  (with-tmp
    (fn [tmp]
      (write-views! tmp default-views)
      (let [emitted (atom [])
            sc      {:type :notion-view :project :brian :view :open-bugs :poll "5m"}]
        (with-redefs [client/resolve-data-source-id (stub-resolve-ds)
                      client/data-source-query
                      (stub-query-result [(stub-page "p1")])]
          (let [handle (notion-src/start-instance!
                         sc
                         (fn [payload] (swap! emitted conj payload))
                         {:token "t" :manual? true})]
            ((:poll-now! handle))
            (is (empty? @emitted))
            (let [s (sst/read-state (sources/state-key sc))]
              (is (= #{"p1"} (:last-rows s))))))))))

(deftest second-poll-emits-additions
  (with-tmp
    (fn [tmp]
      (write-views! tmp default-views)
      (let [emitted      (atom [])
            query-result (atom [(stub-page "p1")])
            sc           {:type :notion-view :project :brian :view :open-bugs :poll "5m"}]
        (with-redefs [client/resolve-data-source-id (stub-resolve-ds)
                      client/data-source-query
                      (fn [_ds _token _opts]
                        {:status 200 :results @query-result :has_more false})]
          (let [handle (notion-src/start-instance!
                         sc
                         (fn [payload] (swap! emitted conj payload))
                         {:token "t" :manual? true})]
            ((:poll-now! handle))    ; seeds
            (reset! query-result [(stub-page "p1") (stub-page "p2")])
            ((:poll-now! handle))
            (is (= 1 (count @emitted)))
            (is (= "p2" (-> @emitted first :payload :page-id)))))))))

(deftest emits-once-not-twice-on-repeated-poll
  (with-tmp
    (fn [tmp]
      (write-views! tmp default-views)
      (let [emitted (atom [])
            sc      {:type :notion-view :project :brian :view :open-bugs :poll "5m"}]
        (with-redefs [client/resolve-data-source-id (stub-resolve-ds)
                      client/data-source-query
                      (stub-query-result [(stub-page "p1") (stub-page "p2")])]
          (let [handle (notion-src/start-instance!
                         sc
                         (fn [p] (swap! emitted conj p))
                         {:token "t" :manual? true})]
            ((:poll-now! handle))    ; seeds
            ((:poll-now! handle))    ; no additions
            ((:poll-now! handle))    ; no additions
            (is (empty? @emitted))))))))

(deftest row-leaves-and-returns-emits-again
  (with-tmp
    (fn [tmp]
      (write-views! tmp default-views)
      (let [emitted (atom [])
            qr      (atom [(stub-page "p1")])
            sc      {:type :notion-view :project :brian :view :open-bugs :poll "5m"}]
        (with-redefs [client/resolve-data-source-id (stub-resolve-ds)
                      client/data-source-query
                      (fn [_ds _token _opts]
                        {:status 200 :results @qr :has_more false})]
          (let [handle (notion-src/start-instance!
                         sc
                         (fn [p] (swap! emitted conj p))
                         {:token "t" :manual? true})]
            ((:poll-now! handle))    ; seeds with p1
            (reset! qr [])
            ((:poll-now! handle))    ; p1 left (snapshot becomes empty set)
            (reset! qr [(stub-page "p1")])
            ((:poll-now! handle))    ; p1 returned — emit
            (is (= 1 (count @emitted)))
            (is (= "p1" (-> @emitted first :payload :page-id)))))))))

(deftest reconcile-mode-delivers-every-member-on-its-first-listing-only
  ;; With :reconcile? true the first listing delivers every member already in the view instead of
  ;; seeding silently. After that it delivers what any view delivers: a failed reaction is the
  ;; retry rule's to re-attempt, never a re-delivery's.
  (with-tmp
    (fn [tmp]
      (write-views! tmp default-views)
      (let [emitted (atom [])
            sc      {:type :notion-view :project :brian :view :open-bugs
                     :poll "5m" :reconcile? true}]
        (with-redefs [client/resolve-data-source-id (stub-resolve-ds)
                      client/data-source-query
                      (stub-query-result [(stub-page "p1") (stub-page "p2")])]
          (let [handle (notion-src/start-instance!
                         sc (fn [p] (swap! emitted conj p)) {:token "t" :manual? true})]
            ((:poll-now! handle))
            (is (= #{"p1" "p2"} (set (map #(-> % :payload :page-id) @emitted)))
                "every current member delivered on the first listing")
            ((:poll-now! handle))
            (is (= 2 (count @emitted)) "and nothing re-delivered after it")))))))

(deftest a-failed-delivery-advances-no-cursor
  (with-tmp
    (fn [tmp]
      (write-views! tmp default-views)
      (let [answer (atom :failed)
            seen   (atom [])
            qr     (atom [])
            sc     {:type :notion-view :project :brian :view :open-bugs :poll "5m"}]
        (with-redefs [client/resolve-data-source-id (stub-resolve-ds)
                      client/data-source-query (fn [_ _ _] {:status 200 :results @qr :has_more false})]
          (let [handle (notion-src/start-instance!
                         sc (fn [e] (swap! seen conj (:event-id e)) @answer) {:token "t" :manual? true})]
            ((:poll-now! handle))                   ; seed
            (reset! qr [(stub-page "p1")])
            ((:poll-now! handle))                   ; delivery fails
            (reset! answer :delivered)
            ((:poll-now! handle))                   ; observed again, delivered
            ((:poll-now! handle))                   ; and then not again
            (is (= ["p1@t" "p1@t"] @seen))))))))

(deftest a-failed-workstream-lookup-keeps-the-status-baseline
  ;; [delivery-is-durable-before-ack]: which workstream carries a page decides what status events
  ;; are delivered, so a lookup that throws delivers nothing and must not advance the cursor.
  (with-tmp
    (fn [tmp]
      (write-views! tmp default-views)
      (let [qr      (atom [(stub-page "p0")])
            lookup? (atom true)
            sc      {:type :notion-view :project :brian :view :open-bugs :poll "5m"}
            state   #(sst/read-state (sources/state-key sc))]
        (with-redefs [client/resolve-data-source-id (stub-resolve-ds)
                      client/data-source-query (fn [_ _ _] {:status 200 :results @qr :has_more false})]
          (let [linked (fn [_] (if @lookup? [] (throw (ex-info "core unavailable" {}))))
                handle (notion-src/start-instance! sc (constantly :delivered) {:token "t" :manual? true :linked linked})]
            ((:poll-now! handle))                   ; seed
            (reset! qr [(stub-page "p0") (stub-page "p1")])
            (reset! lookup? false)
            ((:poll-now! handle))                   ; the lookup fails
            (is (contains? (:status-baseline (state)) "p0")
                "the baseline the pass started from is kept, not cleared")
            (reset! lookup? true)
            ((:poll-now! handle))
            (is (contains? (:status-baseline (state)) "p1") "a pass whose lookup reads advances it")))))))

(deftest breaker-opens-after-3-consecutive-failures
  (with-tmp
    (fn [tmp]
      (write-views! tmp default-views)
      (let [emitted (atom [])
            sc      {:type :notion-view :project :brian :view :open-bugs :poll "5m"}]
        (with-redefs [client/resolve-data-source-id (stub-resolve-ds)
                      client/data-source-query
                      (fn [_ds _token _opts]
                        {:status 503 :error :server})]
          (let [handle (notion-src/start-instance!
                         sc
                         (fn [p] (swap! emitted conj p))
                         {:token "t" :manual? true})]
            (dotimes [_ 3] ((:poll-now! handle)))
            (let [s (sst/read-state (sources/state-key sc))]
              (is (= 3 (:consecutive-failures s)))
              (is (= :open (:breaker s))))))))))

(deftest breaker-opens-immediately-on-401
  (with-tmp
    (fn [tmp]
      (write-views! tmp default-views)
      (let [sc {:type :notion-view :project :brian :view :open-bugs :poll "5m"}]
        (with-redefs [client/resolve-data-source-id (stub-resolve-ds)
                      client/data-source-query
                      (fn [_ds _token _opts]
                        {:status 401 :error :auth})]
          (let [handle (notion-src/start-instance!
                         sc (fn [_]) {:token "t" :manual? true})]
            ((:poll-now! handle))
            (let [s (sst/read-state (sources/state-key sc))]
              (is (= :open (:breaker s)))
              (is (= :auth (-> s :last-poll-result :error))))))))))

(deftest open-breaker-suppresses-polling
  (with-tmp
    (fn [tmp]
      (write-views! tmp default-views)
      (let [calls (atom 0)
            sc    {:type :notion-view :project :brian :view :open-bugs :poll "5m"}]
        (with-redefs [client/resolve-data-source-id (stub-resolve-ds)
                      client/data-source-query
                      (fn [_ds _token _opts]
                        (swap! calls inc)
                        {:status 503 :error :server})]
          (let [handle (notion-src/start-instance!
                         sc (fn [_]) {:token "t" :manual? true})]
            ;; trip the breaker
            (dotimes [_ 3] ((:poll-now! handle)))
            (let [trip-count @calls]
              ;; subsequent polls do nothing
              ((:poll-now! handle))
              ((:poll-now! handle))
              (is (= trip-count @calls)))))))))

(deftest success-after-failures-clears-counter
  (with-tmp
    (fn [tmp]
      (write-views! tmp default-views)
      (let [outcome (atom {:status 503 :error :server})
            sc      {:type :notion-view :project :brian :view :open-bugs :poll "5m"}]
        (with-redefs [client/resolve-data-source-id (stub-resolve-ds)
                      client/data-source-query
                      (fn [_ds _token _opts] @outcome)]
          (let [handle (notion-src/start-instance!
                         sc (fn [_]) {:token "t" :manual? true})]
            ((:poll-now! handle))    ; fail
            ((:poll-now! handle))    ; fail
            (reset! outcome {:status 200 :results [] :has_more false})
            ((:poll-now! handle))    ; ok
            (let [s (sst/read-state (sources/state-key sc))]
              (is (zero? (:consecutive-failures s)))
              (is (nil? (:breaker s))))))))))

(deftest network-errors-do-not-trip-breaker
  ;; Connectivity failures (status 0 / :network) are transient — a sleeping
  ;; laptop or a dropped WiFi must NOT permanently disable the source. The
  ;; breaker stays closed and polling continues; failures are tracked for
  ;; visibility under :network-failures.
  (with-tmp
    (fn [tmp]
      (write-views! tmp default-views)
      (let [calls (atom 0)
            sc    {:type :notion-view :project :brian :view :open-bugs :poll "5m"}]
        (with-redefs [client/resolve-data-source-id (stub-resolve-ds)
                      client/data-source-query
                      (fn [_ds _token _opts]
                        (swap! calls inc)
                        {:status 0 :error :network})]
          (let [handle (notion-src/start-instance! sc (fn [_]) {:token "t" :manual? true})]
            (dotimes [_ 5] ((:poll-now! handle)))
            (let [s (sst/read-state (sources/state-key sc))]
              (is (nil? (:breaker s)) "network errors must not open the breaker")
              (is (= 5 @calls) "polling must continue through connectivity failures")
              (is (= 5 (:network-failures s)) "network failures tracked separately")
              (is (= :network (-> s :last-poll-result :error))))))))))

(deftest open-breaker-probes-and-closes-after-cooldown
  ;; Half-open recovery: a tripped breaker probes once after the cooldown.
  ;; A successful probe closes it — no manual reset needed.
  (with-tmp
    (fn [tmp]
      (write-views! tmp default-views)
      (let [now     (atom (java.time.Instant/parse "2026-01-01T00:00:00Z"))
            outcome (atom {:status 503 :error :server})
            calls   (atom 0)
            sc      {:type :notion-view :project :brian :view :open-bugs :poll "5m"}]
        (with-redefs [clock/now-iso                 (fn [] (str @now))
                      client/resolve-data-source-id (stub-resolve-ds)
                      client/data-source-query
                      (fn [_ds _token _opts] (swap! calls inc) @outcome)]
          (let [handle (notion-src/start-instance! sc (fn [_]) {:token "t" :manual? true})]
            (dotimes [_ 3] ((:poll-now! handle)))      ; trip the breaker
            (is (= :open (:breaker (sst/read-state (sources/state-key sc)))))
            (let [tripped @calls]
              ;; within cooldown — poll is suppressed
              ((:poll-now! handle))
              (is (= tripped @calls) "poll suppressed during cooldown")
              ;; advance past cooldown; connectivity recovers
              (swap! now #(.plusSeconds % 600))
              (reset! outcome {:status 200 :results [] :has_more false})
              ((:poll-now! handle))                    ; probe → success
              (is (= (inc tripped) @calls) "probe polled once after cooldown")
              (let [s (sst/read-state (sources/state-key sc))]
                (is (nil? (:breaker s)) "successful probe closes the breaker")
                (is (zero? (:consecutive-failures s)))))))))))

(deftest failed-probe-rearms-cooldown
  ;; If the half-open probe fails again, the breaker stays open and the
  ;; cooldown is re-armed — we don't fall back to probing every poll.
  (with-tmp
    (fn [tmp]
      (write-views! tmp default-views)
      (let [now   (atom (java.time.Instant/parse "2026-01-01T00:00:00Z"))
            calls (atom 0)
            sc    {:type :notion-view :project :brian :view :open-bugs :poll "5m"}]
        (with-redefs [clock/now-iso                 (fn [] (str @now))
                      client/resolve-data-source-id (stub-resolve-ds)
                      client/data-source-query
                      (fn [_ds _token _opts]
                        (swap! calls inc)
                        {:status 503 :error :server})]
          (let [handle (notion-src/start-instance! sc (fn [_]) {:token "t" :manual? true})]
            (dotimes [_ 3] ((:poll-now! handle)))      ; trip
            (let [tripped @calls]
              (swap! now #(.plusSeconds % 600))
              ((:poll-now! handle))                    ; probe → fails again
              (is (= (inc tripped) @calls) "probe ran once after cooldown")
              (is (= :open (:breaker (sst/read-state (sources/state-key sc))))
                  "still open after a failed probe")
              ;; immediately after, cooldown re-armed → suppressed again
              ((:poll-now! handle))
              (is (= (inc tripped) @calls) "failed probe re-armed the cooldown")
              ;; advance again → probes once more
              (swap! now #(.plusSeconds % 600))
              ((:poll-now! handle))
              (is (= (+ 2 tripped) @calls) "probes again after a second cooldown"))))))))

;; ---------------------------------------------------------------------------
;; Tests — view registry + filter merging (Task 3)
;; ---------------------------------------------------------------------------

(deftest poll-once-uses-view-filter
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (fs/create-dirs (str (fs/path tmp "projects" "brian")))
        (io/write-edn! (str (fs/path tmp "projects" "brian" "notion-views.edn"))
                       {:database "db-1"
                        :views    {:new-reports
                                   {:filter {:property "Status"
                                             :status   {:equals "Needs verification"}}}}})
        (let [captured-filter (atom nil)
              captured-ds     (atom nil)]
          (with-redefs [client/resolve-data-source-id (fn [_db _token] "ds-1")
                        client/data-source-query
                        (fn [ds _token opts]
                          (reset! captured-ds ds)
                          (reset! captured-filter (:filter opts))
                          {:status 200 :results [] :has_more false})]
            (notion-src/poll-once!
              {:type :notion-view :project :brian :view :new-reports} "token" (fn [_]))
            (is (= "ds-1" @captured-ds))
            (is (= {:property "Status" :status {:equals "Needs verification"}}
                   @captured-filter)))))
      (finally (fs/delete-tree tmp)))))

(deftest poll-once-merges-additional-filter
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (fs/create-dirs (str (fs/path tmp "projects" "brian")))
        (io/write-edn! (str (fs/path tmp "projects" "brian" "notion-views.edn"))
                       {:database "db-1"
                        :views    {:bugs {:filter {:property "Type"
                                                   :select   {:equals "bug"}}}}})
        (let [captured-filter (atom nil)]
          (with-redefs [client/resolve-data-source-id (fn [_ _] "ds-1")
                        client/data-source-query
                        (fn [_ds _token opts]
                          (reset! captured-filter (:filter opts))
                          {:status 200 :results [] :has_more false})]
            (notion-src/poll-once!
              {:type              :notion-view
               :project           :brian
               :view              :bugs
               :additional-filter {:property "Effort" :select {:is_empty true}}}
              "token" (fn [_]))
            (is (= {:and [{:property "Type"   :select {:equals "bug"}}
                          {:property "Effort" :select {:is_empty true}}]}
                   @captured-filter)))))
      (finally (fs/delete-tree tmp)))))

;; ---------------------------------------------------------------------------
;; Tests — per-event :priority-from (Task 4)
;; ---------------------------------------------------------------------------

(deftest poll-once-stamps-priority-from-property
  ;; Two-phase: seed with empty result, then a page appears → emit with :priority from formula prop.
  (with-tmp
    (fn [_tmp]
      (write-views! _tmp {:database "db-1" :views {:v {:filter {}}}})
      (let [emitted (atom [])
            pages   (atom [])
            sc      {:type :notion-view :project :brian :view :v
                     :priority-from {:property "severity-calc"}}]
        (with-redefs [client/resolve-data-source-id (fn [_ _] "ds-1")
                      client/data-source-query
                      (fn [_ds _token _opts]
                        {:status 200 :has_more false :results @pages})]
          (let [handle (notion-src/start-instance!
                         sc
                         (fn [event] (swap! emitted conj event))
                         {:token "token" :manual? true})]
            ((:poll-now! handle))   ; seed with empty — no emission
            (reset! pages [{:id "page-1" :url "u"
                            :created_time "t" :last_edited_time "t"
                            :properties {"severity-calc"
                                         {:type "formula"
                                          :formula {:type "number" :number 5}}}}])
            ((:poll-now! handle))   ; page-1 newly appears → emit
            (is (= 1 (count @emitted)))
            (is (= 5 (-> @emitted first :payload :priority))
                "envelope :priority should come from the Notion formula property")))))))

(deftest poll-once-omits-priority-when-priority-from-missing
  ;; Two-phase: seed empty, page appears → emits without :priority when no :priority-from.
  (with-tmp
    (fn [_tmp]
      (write-views! _tmp {:database "db-1" :views {:v {:filter {}}}})
      (let [emitted (atom [])
            pages   (atom [])
            sc      {:type :notion-view :project :brian :view :v}]
        (with-redefs [client/resolve-data-source-id (fn [_ _] "ds-1")
                      client/data-source-query
                      (fn [_ds _token _opts]
                        {:status 200 :has_more false :results @pages})]
          (let [handle (notion-src/start-instance!
                         sc
                         (fn [event] (swap! emitted conj event))
                         {:token "token" :manual? true})]
            ((:poll-now! handle))   ; seed with empty
            (reset! pages [{:id "page-1" :url "u"
                            :created_time "t" :last_edited_time "t"
                            :properties {}}])
            ((:poll-now! handle))   ; page-1 appears → emit
            (is (= 1 (count @emitted)))
            (is (nil? (-> @emitted first :payload :priority))
                "no :priority-from => no :priority stamped on event")
            (is (m/validate notion-src/events (-> @emitted first :payload))
                "a page entering the view is the page-entered variant of the source's union")))))))

;; ---------------------------------------------------------------------------
;; Tests — :pages cache in the source snapshot (Task 3)
;; ---------------------------------------------------------------------------

(deftest poll-stores-pages-cache
  (with-tmp
    (fn [tmp]
      (write-views! tmp default-views)
      (let [source-config {:type :notion-view :view :open-bugs :project :brian}
            pages         [(stub-page "p1" {:properties
                                            {"Status"   {:type "status" :status {:name "Not started"}}
                                             "Priority" {:type "select" :select {:name "2 - Should"}}}})]]
        (with-redefs [client/data-source-query (stub-query-result pages)
                      client/resolve-data-source-id (constantly "ds1")]
          (let [new-state (notion-src/poll-once! source-config "tok" (constantly nil))]
            (is (= {:status "Not started" :priority 2 :ball-ids #{} :ballholders [] :title nil :br nil}
                   (dissoc (get-in new-state [:pages "p1"]) :edited-time))
                ":pages carries parsed per-page facts")
            (is (contains? (:last-rows new-state) "p1")
                ":last-rows stays a set of page-ids (unchanged)")))))))

(deftest a-cleared-status-is-a-page-status-event
  (let [evs (notion-src/status-events :brian
                                      {"p1" {:status nil :br "BR-1" :linked? true :edited-time "2026-11-27T10:03:00Z"
                                             :ballholders []}}
                                      {"p1" {:status "Done" :br "BR-1" :linked? true}})]
    (is (= 1 (count evs)) "clearing a linked page's status is a change the view reports")
    (is (nil? (-> evs first :payload :status)))
    (is (m/validate notion-src/events (-> evs first :payload)) "a variant of the source's union")))

(deftest a-ball-holder-change-is-a-page-status-event
  (let [seen {"p1" {:status "Review" :br "BR-1" :linked? true :edited-time "E1"
                    :ball-ids #{"a"} :ballholders [{:id "a"}]}}
        now  {"p1" {:status "Review" :br "BR-1" :linked? true :edited-time "E2"
                    :ball-ids #{"b"} :ballholders [{:id "b"}]}}]
    (is (= [[{:id "b"}]] (mapv (comp :ballholders :payload) (notion-src/status-events :brian now seen)))
        "the ball passing on a linked page is reported, its status unchanged")
    (is (empty? (notion-src/status-events :brian (assoc-in now ["p1" :linked?] false) seen))
        "a page the linked-pages reading does not name is not")))

(deftest a-failed-entry-delivery-holds-back-only-that-page
  ;; [catch-up-or-say-so]: the rows kept are what each page was last delivered from, so a page
  ;; that left the view while a sibling's entry failed is seen entering again when it returns.
  (with-tmp
    (fn [tmp]
      (write-views! tmp default-views)
      (let [seen (atom [])
            qr   (atom [(stub-page "p0")])
            sc   {:type :notion-view :project :brian :view :open-bugs :poll "5m"}]
        (with-redefs [client/resolve-data-source-id (stub-resolve-ds)
                      client/data-source-query (fn [_ _ _] {:status 200 :results @qr :has_more false})]
          (let [handle (notion-src/start-instance!
                        sc (fn [e] (swap! seen conj (:event-id e))
                             (if (= "p1@t" (:event-id e)) :failed :delivered))
                        {:token "t" :manual? true})]
            ((:poll-now! handle))                   ; seeds with p0
            (reset! qr [(stub-page "p1")])
            ((:poll-now! handle))                   ; p0 leaves; p1's entry fails
            (reset! qr [(stub-page "p0" {:last_edited_time "t2"}) (stub-page "p1")])
            (reset! seen [])
            ((:poll-now! handle))
            (is (= #{"p0@t2" "p1@t"} (set @seen))
                "p0's return is an entry, and p1 is observed entering again")))))))

(deftest a-failed-status-delivery-holds-back-only-that-page
  ;; [catch-up-or-say-so]: a page whose status was delivered advances though a sibling's failed,
  ;; so its change back is a difference the next pass delivers.
  (with-tmp
    (fn [tmp]
      (write-views! tmp default-views)
      (let [seen   (atom [])
            fail   (atom #{})
            qr     (atom [])
            page   (fn [id st ed] {:page-id id :id (str "BR-" id) :status st :edited-time ed})
            sc     {:type :notion-view :project :brian :view :open-bugs :poll "5m"}
            linked (fn [_] [{:br "BR-p1" :page-id "p1"} {:br "BR-p2" :page-id "p2"}])]
        (with-redefs [client/resolve-data-source-id (stub-resolve-ds)
                      client/normalise-page          identity
                      client/data-source-query (fn [_ _ _] {:status 200 :results @qr :has_more false})]
          (let [handle (notion-src/start-instance!
                        sc (fn [e] (swap! seen conj (:event-id e))
                             (if (@fail (:event-id e)) :failed :delivered))
                        {:token "t" :manual? true :linked linked})]
            (reset! qr [(page "p1" "A" "E1") (page "p2" "A" "E1")])
            ((:poll-now! handle))
            (reset! qr [(page "p1" "B" "E2") (page "p2" "B" "E2")])
            (reset! fail #{"page-status:p2@E2|B"})
            ((:poll-now! handle))                   ; p1's B delivered, p2's fails
            (reset! qr [(page "p1" "A" "E3") (page "p2" "B" "E2")])
            (reset! fail #{})
            (reset! seen [])
            ((:poll-now! handle))
            (is (= #{"page-status:p1@E3|A" "page-status:p2@E2|B"} (set @seen))
                "p1's change back is delivered, and p2's failed change again")))))))

(deftest a-failed-status-delivery-of-a-page-never-in-the-view-is-delivered-again
  ;; [catch-up-or-say-so]: a linked page read from outside the view is diffed against what was last
  ;; delivered from it — none, while its delivery failed — not against what the failed pass saw.
  (with-tmp
    (fn [tmp]
      (write-views! tmp default-views)
      (let [seen (atom [])
            fail (atom true)
            sc   {:type :notion-view :project :brian :view :open-bugs :poll "5m"}]
        (with-redefs [client/resolve-data-source-id (stub-resolve-ds)
                      client/normalise-page          identity
                      client/retrieve-page           (fn [_ _] {:id "BR-p9" :status "Review" :edited-time "E1"})
                      client/data-source-query (fn [_ _ _] {:status 200 :results [] :has_more false})]
          (let [handle (notion-src/start-instance!
                        sc (fn [e] (swap! seen conj (:event-id e)) (if @fail :failed :delivered))
                        {:token "t" :manual? true :linked (fn [_] [{:br "BR-p9" :page-id "p9"}])})]
            ((:poll-now! handle))                   ; p9's status read from outside the view, delivery fails
            (reset! fail false)
            (reset! seen [])
            ((:poll-now! handle))
            (is (= ["page-status:p9@E1|Review"] @seen) "observed again, and delivered")))))))

(deftest a-stop-after-a-delivered-status-still-delivers-the-change-back
  ;; [catch-up-or-say-so]: a status the queue holds moves the persisted baseline with it, so a
  ;; page back at its old status before the restart is a difference the next pass delivers.
  (with-tmp
    (fn [tmp]
      (write-views! tmp default-views)
      (let [seen  (atom [])
            taken (atom #{})
            dead? (atom false)
            write sst/write-state!
            qr    (atom [])
            page  (fn [id st ed] {:page-id id :id (str "BR-" id) :status st :edited-time ed})
            sc    {:type :notion-view :project :brian :view :open-bugs :poll "5m"}]
        (with-redefs [client/resolve-data-source-id (stub-resolve-ds)
                      client/normalise-page          identity
                      client/data-source-query (fn [_ _ _] {:status 200 :results @qr :has_more false})
                      sst/write-state! (fn [k s] (if @dead? (throw (ex-info "the host stopped" {})) (write k s)))]
          (let [handle (notion-src/start-instance!
                        sc (fn [e] (swap! seen conj (:event-id e))
                             (if (contains? @taken (:event-id e))
                               :duplicate
                               (do (swap! taken conj (:event-id e))
                                   (when (= "page-status:p1@E2|B" (:event-id e)) (reset! dead? true))
                                   :delivered)))
                        {:token "t" :manual? true :linked (fn [_] [{:br "BR-p1" :page-id "p1"}])})]
            (reset! qr [(page "p1" "A" "E1")])
            ((:poll-now! handle))
            (reset! qr [(page "p1" "B" "E2")])
            (is (thrown? Exception ((:poll-now! handle))) "the host stops after B is durable")
            (reset! dead? false)
            (reset! qr [(page "p1" "A" "E3")])
            (reset! seen [])
            ((:poll-now! handle))
            (is (some #{"page-status:p1@E3|A"} @seen) "the change back to A is delivered")))))))

(deftest a-checkpoint-that-throws-after-a-delivery-keeps-the-advance
  ;; [catch-up-or-say-so]: the save that persists a delivered status throws, and the pass's
  ;; fallback answers the baseline it started from. The advance is the poller's, so it stands: the
  ;; page's change back is still a difference the next pass delivers.
  (with-tmp
    (fn [tmp]
      (write-views! tmp default-views)
      (let [seen   (atom [])
            throw? (atom false)
            write  sst/write-state!
            qr     (atom [])
            page   (fn [id st ed] {:page-id id :id (str "BR-" id) :status st :edited-time ed})
            sc     {:type :notion-view :project :brian :view :open-bugs :poll "5m"}
            state  #(sst/read-state (sources/state-key sc))]
        (with-redefs [client/resolve-data-source-id (stub-resolve-ds)
                      client/normalise-page          identity
                      client/data-source-query (fn [_ _ _] {:status 200 :results @qr :has_more false})
                      sst/write-state! (fn [k s]
                                         (if (and @throw? (not (:pending s)))
                                           (do (reset! throw? false)
                                               (throw (ex-info "the checkpoint save failed" {})))
                                           (write k s)))]
          (let [handle (notion-src/start-instance!
                        sc (fn [e] (swap! seen conj (:event-id e))
                             (when (= "page-status:p1@E2|B" (:event-id e)) (reset! throw? true))
                             :delivered)
                        {:token "t" :manual? true :linked (fn [_] [{:br "BR-p1" :page-id "p1"}])})]
            (reset! qr [(page "p1" "A" "E1")])
            ((:poll-now! handle))
            (reset! qr [(page "p1" "B" "E2")])
            ((:poll-now! handle))                   ; B delivered; its checkpoint save throws
            (is (false? @throw?) "the checkpoint save after the delivery threw")
            (is (= "B" (get-in (state) [:status-baseline "p1" :status]))
                "the pass persisted B, the status it delivered, not the A it started from")
            (is (nil? (:pending (state))))
            (reset! qr [(page "p1" "A" "E3")])
            (reset! seen [])
            ((:poll-now! handle))
            (is (= ["page-status:p1@E3|A"] @seen) "the change back to A is delivered")))))))
