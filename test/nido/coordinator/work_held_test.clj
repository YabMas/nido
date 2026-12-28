(ns nido.coordinator.work-held-test
  "The held model: a process that holds its rows answers every board reading from them, and
   only a list refresh, a selection refresh or the sweep moves them — each reaching only the
   rows it is meant to."
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is]]
   [nido.coordinator.lane.pipeline :as pipeline]
   [nido.coordinator.record.activity :as activity]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.workstream :as workstream]
   [nido.coordinator.source.start-failures :as start-failures]
   [nido.coordinator.work :as work]
   [nido.coordinator.work.core :as wcore]
   [nido.core.answers :as answers]
   [nido.core.client :as client]
   [nido.core.local :as local]
   [nido.core.provision :as provision]
   [nido.core.replica :as replica]
   [nido.platform.core :as core]
   [nido.platform.project :as project]
   [nido.test.fake-core :as fake-core]
   [nido.test.sessions :as sessions]))

(defn- with-store
  "Run `f` against an empty store holding project :p, with `live` the session names the
   registry shows up, and this process holding its rows with no sweep thread — the test drives
   `work/sweep!` itself. Releases before the store goes, so nothing held outlives it."
  [live f]
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root                    (constantly (str tmp))
                    project/list-projects             (constantly {:p {}})
                    work/live-session-names           (fn [_ & _] @live)]
        (cstate/ensure-dirs!)
        (try
          (f)
          (finally (work/release!))))
      (finally (fs/delete-tree tmp)))))

(defn- open-one! [_label]
  (let [w (workstream/create! :p {:external-refs []})]
    (workstream/append-entry! :p (:id w) {:kind :scratch} (pr-str {:format :scratch}))
    (:id w)))

(defn- settled-one! [label]
  (let [id (open-one! label)]
    (workstream/close! :p id :done)
    id))


(defn- reads-of
  "The workstream ids `f` reads the records of, in order."
  [f]
  (let [seen (atom [])
        read workstream/read-ws]
    (with-redefs [workstream/read-ws (fn [p id] (swap! seen conj id) (read p id))]
      (f))
    @seen))

(defn- tick
  "Let the filesystem clock move, so a write after a read moves the directory's mtime."
  []
  (Thread/sleep 15))

(deftest holding-answers-what-reading-answers
  (let [live (atom #{"c-s"})]
    (with-store live
      (fn []
        (let [_a (open-one! "a")
              _b (settled-one! "b")
              _c (settled-one! "c")
              read-grouped (work/grouped :p)
              read-rows    (work/list-workstreams :p)
              read-gates   (work/gates :p)]
          (work/hold! {:sweep? false})
          (is (work/holding?))
          (is (= (set read-rows) (set (work/list-workstreams :p)))
              "the same rows, read once into the model")
          (is (= read-gates (work/gates :p)))
          (is (= (dissoc read-grouped :winding-down) (dissoc (work/grouped :p) :winding-down)))
          (is (= (set (:winding-down read-grouped)) (set (:winding-down (work/grouped :p))))
              "a finished workstream holding a live session winds down either way"))))))

(deftest a-reading-never-refreshes
  (let [live (atom #{})]
    (with-store live
      (fn []
        (let [a (open-one! "a")]
          (work/hold! {:sweep? false})
          (work/grouped :p)
          (tick)
          (workstream/append-entry! :p a {:kind :note} (pr-str {:format :note :text "x"}))
          (is (empty? (reads-of #(do (work/grouped :p) (work/gates :p) (work/list-workstreams :p)
                                     (work/board-stamp :p))))
              "renders read what is held; only a refresh reads a record"))))))

(deftest a-list-refresh-reaches-the-unsettled-and-not-closed-history
  (let [live (atom #{})]
    (with-store live
      (fn []
        (let [a (open-one! "a")
              b (settled-one! "b")]
          (work/hold! {:sweep? false})
          (work/grouped :p)
          (tick)
          (workstream/append-entry! :p a {:kind :note} (pr-str {:format :note :text "x"}))
          (workstream/append-entry! :p b {:kind :note} (pr-str {:format :note :text "x"}))
          (let [reads (set (reads-of #(work/refresh-list! :p)))]
            (is (contains? reads a) "the open workstream whose stamp moved is recomputed")
            (is (not (contains? reads b)) "the settled one is the sweep's alone"))
          (reset! live #{"b-s"})
          (is (not (contains? (set (reads-of #(work/refresh-list! :p))) b))
              "nor while a session of it is up: a row reads nothing of which sessions are up"))))))

(deftest a-list-refresh-keeps-a-row-whose-stamp-did-not-move
  (let [live (atom #{})]
    (with-store live
      (fn []
        (let [a (open-one! "a")]
          (work/hold! {:sweep? false})
          (work/grouped :p)
          (is (empty? (reads-of #(work/refresh-list! :p)))
              "nothing moved and no liveness came due: nothing is read")
          (is (= [a] (mapv :ws-id (:in-progress (work/grouped :p))))))))))

(deftest a-new-workstream-is-held-at-the-next-list-refresh
  (let [live (atom #{})]
    (with-store live
      (fn []
        (open-one! "a")
        (work/hold! {:sweep? false})
        (work/grouped :p)
        (tick)
        (let [b (open-one! "b")]
          (is (not-any? #(= b (:ws-id %)) (work/list-workstreams :p)) "not until a refresh")
          (work/refresh-list! :p)
          (is (some #(= b (:ws-id %)) (work/list-workstreams :p))))))))

(deftest a-selection-refresh-reaches-the-selected-workstream-alone
  (let [live (atom #{})]
    (with-store live
      (fn []
        (let [a (open-one! "a")
              b (open-one! "b")]
          (work/hold! {:sweep? false})
          (work/grouped :p)
          (tick)
          (workstream/append-entry! :p a {:kind :note} (pr-str {:format :note :text "x"}))
          (workstream/append-entry! :p b {:kind :note} (pr-str {:format :note :text "x"}))
          (is (= #{a} (set (reads-of #(work/refresh-selected! :p a))))))))))

(deftest the-sweep-reaches-settled-rows-and-recomputes-what-moved
  (let [live (atom #{})]
    (with-store live
      (fn []
        (let [b (settled-one! "b")]
          (work/hold! {:sweep? false})
          (work/grouped :p)
          (tick)
          (workstream/reopen! :p b :in-progress)
          (work/refresh-list! :p)
          (is (= :done (:stage (first (filter #(= b (:ws-id %)) (work/list-workstreams :p)))))
              "a list refresh does not reach the settled row")
          ;; The sweep reaches every row, and recomputes the one whose stamp moved.
          (work/sweep!)
          (is (not= :done (:stage (first (filter #(= b (:ws-id %)) (work/list-workstreams :p)))))
              "the sweep found it reopened; list refreshes reach it from now on"))))))

(deftest the-sweep-keeps-a-settled-row-whose-stamp-did-not-move
  (let [live (atom #{})]
    (with-store live
      (fn []
        (let [b (settled-one! "b")]
          (work/hold! {:sweep? false})
          (work/grouped :p)
          (is (not-any? #{b} (reads-of #(work/sweep!)))
              "its stamp is unchanged, so its records are not read"))))))

(deftest board-stamp-moves-only-when-a-row-did
  (let [live (atom #{})]
    (with-store live
      (fn []
        (let [a (open-one! "a")]
          (work/hold! {:sweep? false})
          (let [s0 (work/board-stamp :p)]
            (work/refresh-list! :p)
            (is (= s0 (work/board-stamp :p)) "a refresh that changed nothing leaves it")
            (tick)
            (workstream/close! :p a :done)
            (work/refresh-list! :p)
            (is (not= s0 (work/board-stamp :p)))))))))

(deftest casualties-shown-are-the-sweeps
  (let [live  (atom #{})
        calls (atom 0)]
    (with-store live
      (fn []
        (with-redefs [work/owed-revivals (fn [] (swap! calls inc) {:casualties [{:n @calls}] :unreadable []})]
          (work/hold! {:sweep? false})
          (is (= [{:n 1}] (:casualties (work/shown-revivals))) "the first render waits on one reading")
          (is (= [{:n 1}] (:casualties (work/shown-revivals))) "and then renders read the held copy")
          (work/sweep!)
          (is (= [{:n 2}] (:casualties (work/shown-revivals))) "only the sweep recomputes it"))))))

(deftest a-renders-own-reading-of-casualties-never-replaces-a-sweeps
  ;; A render that found none held is still reading when a sweep ends with a newer reading.
  (with-store (atom #{})
    (fn []
      (work/hold! {:sweep? false})
      (let [sweeping (atom false)]
        (with-redefs [work/owed-revivals (fn []
                                           (if (compare-and-set! sweeping false true)
                                             (do (work/sweep!) {:casualties [{:n :older}] :unreadable []})
                                             {:casualties [{:n :newer}] :unreadable []}))]
          (is (= [{:n :newer}] (:casualties (work/shown-revivals))) "the render shows the held reading")
          (is (= [{:n :newer}] (:casualties (work/shown-revivals)))))))))

(deftest not-holding-reads-the-disk
  (let [live (atom #{})]
    (with-store live
      (fn []
        (let [a (open-one! "a")]
          (work/grouped :p)
          (tick)
          (workstream/close! :p a :done)
          (is (empty? (:in-progress (work/grouped :p)))
              "a process that does not hold sees every write at once, as before"))))))

(deftest a-claim-alone-moves-no-row
  (let [live (atom #{})]
    (with-store live
      (fn []
        (let [a (open-one! "a")]
          (work/hold! {:sweep? false})
          (work/grouped :p)
          (with-redefs [activity/read-live (fn [_ id] (when (= id a) {:kind :diff-review}))]
            (is (empty? (reads-of #(work/refresh-list! :p)))
                "a claim is a lock a process holds, and the row reads it only while the core works")))))))

;; ── phase 2: the snapshot a cold start seeds from ───────────────────────────

(defn- snapshot-file [] (#'work/snapshot-path "p"))

(deftest the-sweep-writes-a-snapshot-a-cold-start-seeds-from
  (let [live (atom #{})]
    (with-store live
      (fn []
        (let [a (open-one! "a")
              _ (settled-one! "b")]
          (work/hold! {:sweep? false})
          (work/sweep!)
          (is (fs/exists? (snapshot-file)) "the sweep wrote it")
          (let [rows (set (work/list-workstreams :p))]
            (work/release!)
            (work/hold! {:sweep? false})
            (is (empty? (reads-of #(work/list-workstreams :p)))
                "a cold start seeds from the snapshot without reading a workstream")
            (is (= rows (set (work/list-workstreams :p))) "and holds the same rows")
            (is (some #(= a (:ws-id %)) (:in-progress (work/grouped :p))))))))))

(deftest a-seeded-row-whose-stamp-moved-is-recomputed
  (let [live (atom #{})]
    (with-store live
      (fn []
        (let [a (open-one! "a")]
          (work/hold! {:sweep? false})
          (work/sweep!)
          (work/release!)
          (tick)
          (workstream/close! :p a :done)
          (work/hold! {:sweep? false})
          ;; Seeded as the sweep seeds it; a list refresh makes no first build or seed.
          (is (some #(= a (:ws-id %)) (:in-progress (work/grouped :p))) "seeded as the snapshot held it")
          (work/refresh-list! :p)
          (is (empty? (:in-progress (work/grouped :p)))
              "the snapshot is a starting point, held as any row is: its stamp moved"))))))

(deftest an-unusable-snapshot-is-discarded-whole
  (doseq [[why spoil] [["does not parse"          #(spit (str (snapshot-file)) "{not transit")]
                       ["another nido revision"   #(with-redefs [work/source-revision (delay "elsewhere")]
                                                     (#'work/write-snapshot! "p" (get-in @@#'work/model [:projects "p"])))]]]
    (let [live (atom #{})]
      (with-store live
        (fn []
          (open-one! "a")
          (work/hold! {:sweep? false})
          (work/sweep!)
          (spoil)
          (work/release!)
          (work/hold! {:sweep? false})
          (is (seq (reads-of #(work/list-workstreams :p))) (str "a snapshot that " why " is rebuilt from the records"))
          (is (not (fs/exists? (snapshot-file))) (str "and one that " why " is deleted")))))))

(deftest a-workstream-the-core-newly-holds-reaches-the-board-at-once
  ;; Which workstreams exist is the core's to say, not the workstreams directory's: a list
  ;; refresh takes membership from the core, so one with no directory beside it is reached too.
  (let [live (atom #{})]
    (with-store live
      (fn []
        (let [a (open-one! "a")]
          (work/hold! {:sweep? false})
          (work/grouped :p)
          (let [b (:id (workstream/create! :p {:external-refs []}))]
            (fs/delete-tree (fs/path (cstate/workstreams-dir :p) b))
            (work/refresh-list! :p)
            (is (= #{a b} (set (map :ws-id (work/list-workstreams :p))))
                "the new workstream is on the board after one list refresh")))))))

(deftest an-ask-the-core-commits-reaches-the-gates-at-the-feeds-refresh
  ;; A commit in the core writes no file under the workstream, so a stamp of files alone kept
  ;; the row the feed's refresh reached as it was: the ask was open in the core and the board
  ;; said nobody owed a move.
  (let [live (atom #{})]
    (with-store live
      (fn []
        (let [a (open-one! "a")]
          (work/hold! {:sweep? false})
          (work/grouped :p)
          (is (empty? (work/gates :p)) "nothing is asked yet")
          (doseq [c (sessions/expand fake-core/asking)]
            (is (wcore/admitted? (wcore/act! :p a c)) (str "the core admits " (:command c))))
          ;; The feed delivers the commit before it calls the refresh; this process follows none,
          ;; and reads its own commands back because it sent them.
          (work/refresh-selected! :p a)
          (is (= [a] (mapv :ws-id (work/gates :p)))
              "the core's ask is a gate after the selection refresh the feed makes")
          (is (= "Ship it?" (get-in (first (work/gates :p)) [:ask :question]))))))))

(def probe (atom :before))
(replica/outside! ::probe (fn [] @probe))

(deftest a-held-row-is-read-again-when-anything-its-reading-read-moved
  ;; Whatever the row's derivation read — another workstream's stream (a drain's slices, a slice's
  ;; drain, a slice it rests on), or an input outside the core — is in its stamp, so a row is
  ;; never kept past a change to it.
  (let [live (atom #{})]
    (with-store live
      (fn []
        (let [a (open-one! "a")
              b (open-one! "b")
              real pipeline/status]
          (with-redefs [pipeline/status (fn [project ws-id]
                                          (when (= a ws-id)
                                            (replica/state (str "p/" b))
                                            (replica/observed [::probe]))
                                          (real project ws-id))]
            (work/hold! {:sweep? false})
            (work/grouped :p)
            (is (not (contains? (set (reads-of #(work/refresh-list! :p))) a)) "nothing moved: kept")
            (local/put! (str "p/" b) #(assoc % :note 1))
            (is (contains? (set (reads-of #(work/refresh-list! :p))) a)
                "another workstream it read moved: read again")
            (is (not (contains? (set (reads-of #(work/refresh-list! :p))) a)) "and kept after")
            (reset! probe :after)
            (is (contains? (set (reads-of #(work/refresh-list! :p))) a)
                "an outside input it read reads otherwise: read again")))))))


(deftest a-held-row-says-a-held-back-rebase-by-the-clock
  ;; [row-follows-own-stamp] [held-rows-staleness]: no commit says that a rebase has been held back
  ;; for an hour, nor that another day began
  (with-store (atom #{})
    (fn []
      (let [zone (java.time.ZoneId/systemDefault)
            at   (fn [s] (.toEpochMilli (.toInstant (.atZone (java.time.LocalDateTime/parse s) zone))))
            now  (atom (at "2026-09-21T22:30:00"))
            a    (open-one! "a")
            b    (open-one! "b")
            row  (fn [id] (first (filter #(= id (:ws-id %)) (work/list-workstreams :p))))]
        ;; a unit the core owes a rebase, tried in vain since half past ten; b's owes none
        (doseq [id [a b]]
          (local/put! (str "p/" id)
                      #(-> % (assoc-in [:mains "p"] {:commit "c1" :at @now})
                           (assoc-in [:units "u"] (cond-> {:id "u" :project "p" :status :open :base "c1"}
                                                    (= a id) (assoc :base "c0" :rebase {:held {:since @now :words "a shell"}}))))))
        (with-redefs [work/now-ms (fn [] @now)]
          (work/hold! {:sweep? false})
          (work/list-workstreams :p)
          (let [sweep (fn [s]
                        (reset! now (at s))
                        (let [ids (set (reads-of #(work/sweep!)))]
                          [(select-keys (:rebase-held-back (row a)) [:words :since-at :today])
                           (contains? ids a) (contains? ids b)]))
                said  (fn [day] {:words "a shell" :since-at "2026-09-21T22:30" :today day})]
            (is (= [{} false false] (sweep "2026-09-21T23:29:59")) "not yet an hour: nothing is computed again")
            (is (= [(said "2026-09-21") true false] (sweep "2026-09-21T23:30:00")) "an hour on, the next sweep says it")
            (is (= [(said "2026-09-21") false false] (sweep "2026-09-21T23:59:59")) "the same line: kept")
            (is (= [(said "2026-09-22") true false] (sweep "2026-09-22T00:00:00")) "another day, said with that day")
            (is (= [(said "2026-09-22") false false] (sweep "2026-09-22T09:00:00")) "and kept again")))))))

(deftest a-failed-starts-card-follows-the-project-registry
  ;; [held-rows-staleness]: what holds a failed start is read from every registered project's
  ;; recoveries, so removing the project whose recovery held it moves no stream the card read.
  (let [projects (atom {:p {} :q {}})]
    (with-store (atom #{})
      (fn []
        (let [a       (open-one! "a")
              session (provision/session-name {:unit "u" :cwd nil})
              note    #(:note (first (work/gates :p)))]
          (with-redefs [project/list-projects          (fn [] @projects)
                        start-failures/kept-index      (constantly [{:id "F1" :project "p" :session session}])
                        start-failures/running-release (constantly "r1")
                        start-failures/recoveries-in-core
                        #(if (contains? @projects :q)
                           [{:entries {:session-phoned-home [{:failures ["F1"] :release "r1"}]}}]
                           [])
                        ;; the card alone is under test: the row needs the person for its failed start
                        answers/failed-start           (constantly {:id "u" :session {:detail "no pg"}})
                        work/with-status               (fn [_ row & _]
                                                         (assoc row :needs-you true
                                                                :status {:needs :system-error}))
                        provision/unit-session-name    (constantly session)]
            (work/hold! {:sweep? false})
            (work/sweep!)
            (is (= [a] (map :ws-id (work/gates :p))))
            (is (re-find #"held on a nido defect" (note)))
            (is (empty? (reads-of work/sweep!)) "nothing moved: kept")
            (swap! projects dissoc :q)
            (work/sweep!)
            (is (not (re-find #"held on a nido defect" (note)))
                "the next sweep reads the card again")))))))

(deftest a-render-of-the-rows-is-touched-when-a-row-moves-and-no-row-reads-the-rows
  ;; A render reading the held rows notes their version, which every row change moves and
  ;; announces; a row's own reading never reads the rows, or every change would recompute all.
  (let [live (atom #{})]
    (with-store live
      (fn []
        (let [a (open-one! "a")
              _ (open-one! "b")
              told (atom [])]
          (work/hold! {:sweep? false})
          (replica/on-commit! ::told #(swap! told conj %))
          (try
            (let [[_ reads] (replica/traced #(work/grouped :p))]
              (is (contains? reads [:outside [:nido.coordinator.work/held-version "p"]])
                  "the render noted the rows' version")
              (is (not-any? (fn [[id e]] (some #(and (vector? %) (= :outside (first %))
                                                     (= :nido.coordinator.work/held-version (first (second %))))
                                               (keys (:reads e))))
                            (get-in @@#'work/model [:projects "p" :entries]))
                  "no row's reading read the rows")
              (workstream/close! :p a :done)
              (work/refresh-list! :p)
              (is (some #{[:outside :nido.coordinator.work/held-version]} @told)
                  "a row change is announced")
              (is (replica/touches? reads #{[:outside :nido.coordinator.work/held-version]})
                  "and touches the render"))
            (finally (replica/on-commit! ::told nil))))))))

(deftest a-render-drawn-before-the-rows-are-built-is-touched-by-the-build
  (let [live (atom #{})]
    (with-store live
      (fn []
        (open-one! "a")
        (work/hold! {:sweep? false})
        (let [[_ reads] (replica/traced #(#'work/held-value :p))]
          (is (contains? reads [:outside [:nido.coordinator.work/held-version "p"]])
              "noted though nothing is held yet")
          (work/grouped :p)
          (is (replica/moved? reads) "and the build moves it"))))))

(deftest a-session-commit-on-the-feed-reads-again-which-sessions-are-up
  ;; Driven through the feed's own delivery (`replica/receive!`), with what hold! gave the feed:
  ;; `wcore/follow!`'s :on-change names workstreams alone, so a Session reaches the rows only
  ;; through `on-commit!`. The sweep does nothing here, so nothing else can move the names.
  (let [live (atom #{"s-1"})
        feed (atom nil)
        up   #(get-in @@#'work/model [:projects "p" :live])
        send! (fn [k] (replica/receive! {:ws k :pos 1 :state {}}
                                        (assoc @feed :core (client/core-identity)) true))
        soon (fn [pred] (loop [n 200] (or (pred) (and (pos? n) (do (Thread/sleep 10) (recur (dec n)))))))]
    (with-store live
      (fn []
        (with-redefs [work/sweep!      (fn [])
                      replica/follow! (fn [opts] (reset! feed opts) nil)]
          (try
            (let [a (open-one! "a")]
              (work/hold!)
              (work/grouped :p)
              (is (= #{"s-1"} (up)))
              (reset! live #{"s-1" "s-2"})
              (send! "work:p/u-1")
              (Thread/sleep 50)
              (is (= #{"s-1"} (up)) "a commit to another stream leaves the names as held")
              (with-redefs [work/compute-entry (fn [& _] (throw (ex-info "a row was recomputed" {})))]
                (send! "session:p/s-2")
                (is (soon #(= #{"s-1" "s-2"} (up))) "a Session moved: its project's names are read again"))
              (is (= [a] (map :ws-id (work/list-workstreams :p))) "and the rows are as they were"))
            (finally (work/on-commit! :nido.coordinator.work/session-liveness nil))))))))

(defn- sweep-with
  "One sweep run during which `(meanwhile)` happens, after the run has read project :p and before
   it installs. Whole reads made in `meanwhile` find `gone` no longer held by the core."
  [gone meanwhile]
  (let [whole workstream/over-project
        run?  (atom true)]
    (with-redefs [workstream/over-project
                  (fn [p f]
                    (if (compare-and-set! run? true false)
                      (let [r (whole p f)] (meanwhile) r)
                      (whole p (fn [records] (f (remove #(contains? gone (:id %)) records))))))]
      (work/sweep!))))

(deftest a-workstream-the-feed-missed-shows-after-a-sweep-another-refresh-overlapped
  ;; [held-rows-staleness]: whatever refresh lands while the run reads, what the run found new is
  ;; installed — a run overlapped every time would otherwise never show it.
  (doseq [[what meanwhile] [["a row refreshed" (fn [a] (work/refresh-selected! :p a))]
                            ["the live names read again" (fn [_] (#'work/refresh-liveness! :p))]]]
    (with-store (atom #{})
      (fn []
        (let [a (open-one! "a")]
          (work/hold! {:sweep? false})
          (work/grouped :p)
          (let [b (open-one! "b")]
            (sweep-with #{} #(meanwhile a))
            (is (= [a b] (map :ws-id (work/list-workstreams :p))) (str what " while the sweep read"))
            (is (some #(= b (:ws-id %)) (:in-progress (work/grouped :p))) "in its band too")))))))

(deftest a-workstream-a-list-refresh-found-gone-stays-gone-past-an-older-sweep-reading
  (doseq [held? [true false]]
    (with-store (atom #{})
      (fn []
        (let [a  (open-one! "a")
              b1 (when held? (open-one! "b"))]
          (work/hold! {:sweep? false})
          (work/grouped :p)
          (let [b (or b1 (open-one! "b"))]
            (sweep-with #{b} #(work/refresh-list! :p))
            (is (= [a] (map :ws-id (work/list-workstreams :p)))
                (str "read later than the run, " (if held? "of a row held before it" "of one the run found")))))))))
