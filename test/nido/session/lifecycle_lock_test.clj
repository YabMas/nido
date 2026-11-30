(ns nido.session.lifecycle-lock-test
  "Lifecycle verbs on one session never overlap. Every start rolls back what it
   started when it fails, and two overlapping verbs share one PGDATA and one
   local.edn. So a failing verb would stop Postgres and delete local.edn under
   the verb it overlapped."
  (:require
   [babashka.fs :as fs]
   [babashka.process :as p]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.admission :as admission]
   [nido.platform.lock :as lock]
   [nido.session.engine :as engine]
   [nido.session.failure :as failure]
   [nido.session.lifecycle :as lifecycle]
   [nido.session.profiles :as profiles]
   [nido.session.run-link]
   [nido.session.state :as state]))

(def ^:private lock-name "session-brian--feat")

(defn- with-session
  "Call `f` with a worktree that exists, the locks under a temp dir, and every
   collaborator a verb reaches stubbed. `start` and `stop` stand in for the
   engine. Kept failures are appended to the atom passed to `f`."
  [{:keys [start stop] :or {stop (constantly nil)}} f]
  (let [tmp  (fs/create-temp-dir)
        wt   (str (fs/create-dirs (fs/path tmp "feat")))
        kept (atom [])]
    (try
      (with-redefs [lock/locks-dir                              (constantly (fs/path tmp "locks"))
                    lifecycle/resolve-project                   (constantly ["brian" {:directory (str tmp)}])
                    lifecycle/worktree-path                     (constantly wt)
                    nido.session.lifecycle/jj-worktree-poisoned? (constantly false)
                    nido.session.lifecycle/effective-pg-mode    (constantly :isolated)
                    engine/resolve-instance-id                  (constantly "brian--feat")
                    engine/stop-session!                        stop
                    engine/restart-session!                     (fn [wt opts stop! _]
                                                                  (stop!)
                                                                  (engine/start-session! wt opts))
                    engine/start-session!                       start
                    profiles/resolve-profile                    (constantly {:worktree {:strategy :jj}})
                    state/pg-data-dir                           (constantly (str (fs/path tmp "no-pgdata")))
                    failure/record!                             (fn [attempt _]
                                                                  (swap! kept conj attempt)
                                                                  {:id (str "F" (count @kept))})]
        (f kept))
      (finally (fs/delete-tree tmp)))))

(deftest overlapping-verbs-in-one-process-run-one-after-the-other
  (let [inside (atom 0)
        most   (atom 0)
        start  (fn [& _]
                 (swap! most max (swap! inside inc))
                 (Thread/sleep 150)
                 (swap! inside dec)
                 nil)]
    (with-session {:start start}
      (fn [_]
        (let [a (future (lifecycle/up! "feat" {:project "brian"}))
              b (future (lifecycle/reset! "feat" {:project "brian"}))]
          @a @b
          (is (= 1 @most)
              "the reset must not start services while the up is still starting them")
          (is (nil? (lock/holder lock-name)) "the lock is released after both"))))))

(deftest a-sync-and-a-departure-run-one-after-the-other
  ;; A sync reads the runtime's members and refreshes its checkout; a departure between the two
  ;; would have the sync put the departed member's files back.
  (let [inside (atom 0)
        most   (atom 0)
        busy   (fn [& _]
                 (swap! most max (swap! inside inc))
                 (Thread/sleep 150)
                 (swap! inside dec)
                 nil)]
    (with-session {:start (constantly nil) :stop busy}
      (fn [_]
        (with-redefs [engine/sync-runtime! busy]
          (let [a (future (lifecycle/sync! (str (lifecycle/worktree-path "brian" "." "feat"))))
                b (future (lifecycle/down! "feat" {:project "brian"}))]
            @a @b
            (is (= 1 @most) "the sync must not refresh while the departure is under way")
            (is (nil? (lock/holder lock-name)) "the lock is released after both")))))))

(deftest a-verb-another-process-holds-is-waited-for-then-refused
  (let [other (p/process ["sleep" "30"])]
    (try
      (with-session {:start (fn [& _] (throw (ex-info "must not start" {})))}
        (fn [kept]
          (fs/create-dirs (lock/locks-dir))
          (spit (str (fs/path (lock/locks-dir) (str lock-name ".lock")))
                (pr-str {:pid (.pid (:proc other)) :label "reset brian--feat"}))
          (with-redefs [nido.session.lifecycle/session-wait-ms 50]
            (let [e (try (lifecycle/up! "feat" {:project "brian"}) nil
                         (catch Exception e e))]
              (is (re-find #"Could not acquire lock" (str (ex-message e))))
              (is (empty? @kept)
                  "being refused the lock is the caller told no, not a failed start")))))
      (finally (p/destroy other)))))

(deftest a-nested-verb-keeps-the-outer-hold
  (testing "restart! composes down!; the file lock must still be held when the start runs"
    (let [held-at-start (atom nil)]
      (with-session {:start (fn [& _] (reset! held-at-start (lock/holder lock-name)) nil)}
        (fn [_]
          (lifecycle/restart! "feat" {:project "brian"})
          (is (some? @held-at-start))
          (is (nil? (lock/holder lock-name))))))))

(deftest a-restart-keeps-what-the-stop-removes
  (testing "the run link and profile are read before the stop and handed to the start"
    (let [stopped? (atom false)
          started  (atom nil)
          lite     {:services [:process] :worktree {:strategy :jj}}]
      (with-session {:stop  (fn [& _] (reset! stopped? true))
                     :start (fn [_ opts] (reset! started opts) nil)}
        (fn [_]
          (with-redefs [nido.session.run-link/run-dir (fn [_] (when-not @stopped? "/runs/r1"))
                        engine/read-profile-for-session  (fn [_ _] (when-not @stopped? lite))]
            (lifecycle/restart! "feat" {:project "brian" :runtime-key "ws-1"}))
          (is (= "/runs/r1" (:run-dir @started)) "the resume shim's run is written back")
          (is (= lite (:profile @started)) "a lite session does not come back with every service"))))))

(deftest two-starts-of-one-stopped-session-under-different-keys-run-one-at-a-time
  (let [inside (atom 0)
        most   (atom 0)
        start  (fn [& _]
                 (swap! most max (swap! inside inc))
                 (Thread/sleep 150)
                 (swap! inside dec)
                 nil)]
    (with-session {:start start}
      (fn [_]
        (with-redefs [engine/resolve-instance-id (constantly nil)]
          (let [a (future (lifecycle/up! "feat" {:project "brian" :runtime-key "ws-1"}))
                b (future (lifecycle/up! "feat" {:project "brian" :runtime-key "ws-2"}))]
            @a @b
            (is (= 1 @most) "the session's own lock holds whatever runtime each start names")))))))

(deftest opposite-moves-between-two-runtimes-do-not-deadlock
  (let [done (atom [])]
    (with-session {:start (fn [& _] (Thread/sleep 150) nil)}
      (fn [_]
        (let [tmp (str (fs/create-temp-dir))]
          (with-redefs [lifecycle/worktree-path      (fn [_ _ n] (str (fs/create-dirs (fs/path tmp n))))
                        engine/resolve-instance-id   (fn [wt] (if (= "a" (str (fs/file-name wt)))
                                                                "brian--r1" "brian--r2"))
                        nido.session.lifecycle/session-wait-ms 3000]
            (let [a (future (try (lifecycle/restart! "a" {:project "brian" :runtime-key "r2"})
                                 (swap! done conj :a) (catch Exception e (swap! done conj e))))
                  b (future (try (lifecycle/restart! "b" {:project "brian" :runtime-key "r1"})
                                 (swap! done conj :b) (catch Exception e (swap! done conj e))))]
              @a @b
              (is (= #{:a :b} (set @done)) "both moves finish; neither waits out the other"))))))))

(deftest runtimes-whose-ids-fold-alike-keep-distinct-locks
  ;; A lock's file name folds `~` to `_`: the runtime keyed `a/b` and the one keyed `a_b` must
  ;; not share one, or a verb holding both would drop the outer hold when the inner releases.
  (let [lock-name @#'lifecycle/lock-name
        lock-file (comp str @#'lock/lock-path lock-name)]
    (is (not= (lock-file "p--a~b") (lock-file "p--a_b")))
    (let [digest (->> (.digest (java.security.MessageDigest/getInstance "SHA-256")
                               (.getBytes "p--a~b" "UTF-8"))
                      (map #(format "%02x" (bit-and % 0xff)))
                      (apply str))
          ids    ["p--a~b" "p--a_b" "p--a_7Eb" (str "p--a_b-" (subs digest 0 12))]]
      (is (= (count ids) (count (set (map lock-file ids))))
          "no two ids share a lock file, an id shaped like another's escape included"))
    (is (= "session-brian--feat" (lock-name "brian--feat")) "a plain id is its own name")))

(deftest a-start-waits-for-memory-holding-no-lifecycle-lock
  ;; A verb waiting for memory under the session's lock would hold back the `down` that frees it.
  (let [admits (atom []) starts (atom 0)
        start  (fn [& _]
                 (admission/admitted-start :session-start {} #(swap! starts inc)))]
    (with-session {:start start}
      (fn [kept]
        (with-redefs [admission/admit!   (fn [kind _]
                                           (swap! admits conj [kind (lock/holder lock-name)])
                                           {:id "l" :kind kind})
                      admission/release! (constantly nil)]
          (lifecycle/up! "feat" {:project "brian"}))
        (is (= [[:session-start nil]] @admits) "admitted once, with no lifecycle lock held")
        (is (= 1 @starts) "the start ran, under that lease")
        (is (empty? @kept) "asking for the lease is not a failed start")))))

(deftest a-restart-is-admitted-before-it-stops-anything
  ;; A pass unwound after its stop would be run again on a session the stop had taken off its
  ;; runtime: its runtime key and its Run link gone.
  (let [events  (atom [])
        started (atom nil)]
    (with-session {:stop  (fn [& _] (swap! events conj :stop))
                   :start (fn [_ opts]
                            (admission/admitted-start :session-start {}
                                                      #(do (swap! events conj :start)
                                                           (reset! started opts)))
                            nil)}
      (fn [kept]
        (with-redefs [admission/admit!   (fn [kind _] (swap! events conj [:admit kind]) {:id "l" :kind kind})
                      admission/release! (constantly nil)
                      nido.session.run-link/run-dir (fn [_] (when-not (some #{:stop} @events) "/runs/r1"))]
          (lifecycle/restart! "feat" {:project "brian" :runtime-key "ws-1"}))
        (is (= [[:admit :session-start] :stop :start] @events) "admitted once, before the stop")
        (is (= "ws-1" (:runtime-key @started)))
        (is (= "/runs/r1" (:run-dir @started)) "the Run link the stop removes is kept")
        (is (empty? @kept))))))

(deftest a-verb-takes-its-fukan-lease-before-its-locks
  ;; A briefing's design render under the verb's locks runs a fukan reading: its lease is taken
  ;; with the verb's own, holding no lock, and the reading runs under it rather than waiting.
  (let [admits (atom []) argv (atom nil)
        start  (fn [& _]
                 (admission/admitted-start
                  :session-start {}
                  #(reset! argv (admission/wrap-command :fukan ["fukan" "describe"]))))]
    (with-session {:start start}
      (fn [kept]
        (with-redefs [nido.design.check/design-of (constantly {:cmd ["fukan"]})
                      admission/admit!   (fn [kind _]
                                           (swap! admits conj [kind (lock/holder lock-name)])
                                           {:id (str "l-" (name kind)) :kind kind})
                      admission/release! (constantly nil)]
          (lifecycle/up! "feat" {:project "brian"}))
        (is (= [[:session-start nil] [:fukan nil]] @admits) "both admitted, no lifecycle lock held")
        (is (= ["\"l-fukan\""] (->> @argv (drop-while #(not= ":held" %)) rest (take 1)))
            "the reading runs under the verb's fukan lease, waiting for nothing")
        (is (empty? @kept))))))

(deftest a-pass-run-again-reads-where-the-session-is-under-its-lock
  ;; A pass unwound for a lease waits holding nothing; the session may move meanwhile, so the pass
  ;; run again reads its runtime under the lock — and still holds the one its first pass stopped.
  (let [on      (atom "brian--old")
        drops   (atom [])
        held    (atom nil)]
    (with-session {:stop (fn [& _] (clojure.core/reset! on nil))}
      (fn [_]
        (with-redefs [engine/resolve-instance-id         (fn [_] @on)
                      engine/refuse-backing-worktree!    (constantly nil)
                      nido.session.lifecycle/refuse-not-owned! (constantly nil)
                      engine/read-profile-for-session    (constantly {:worktree {:strategy :symlink}})
                      engine/sessions-on                 (constantly [])
                      engine/read-session-edn            (constantly {:services [{:type :test-pg}]})
                      nido.session.test-pg/drop-session-db!
                      (fn [_ {:keys [instance-id]}]
                        (if (empty? @drops)
                          (do (swap! drops conj :signal)
                              (clojure.core/reset! on "brian--new")
                              (throw (ex-info "lease" {::admission/needs-lease :session-start})))
                          (do (swap! drops conj instance-id)
                              (clojure.core/reset! held [(lock/holder "session-brian--new")
                                                         (lock/holder "session-brian--old")]))))
                      lifecycle/remove-symlink-worktree! (constantly nil)
                      admission/admit!                   (fn [kind _] {:id "l" :kind kind})
                      admission/release!                 (constantly nil)]
          (lifecycle/destroy! "feat" {:project "brian"}))
        (is (some #{"brian--new"} @drops) "the pass run again acts on where the session is now")
        (is (every? some? @held) "holding that runtime's lock, and the one its first pass stopped")))))
