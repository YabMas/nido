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
                 (admission/with-lease :session-start {} #(swap! starts inc)))]
    (with-session {:start start}
      (fn [kept]
        (with-redefs [admission/admit!   (fn [kind _]
                                           (swap! admits conj [kind (lock/holder lock-name)])
                                           {:id "l" :kind kind})
                      admission/release! (constantly nil)]
          (lifecycle/up! "feat" {:project "brian"}))
        (is (= [[:session-start nil]] @admits) "admitted once, with no lifecycle lock held")
        (is (= 1 @starts) "the start ran, under that lease")
        (is (empty? @kept))))))

(deftest a-restart-is-admitted-before-it-stops-anything
  ;; A restart that could not start after its stop would leave the session off its runtime: its
  ;; runtime key and its Run link gone.
  (let [events  (atom [])
        started (atom nil)]
    (with-session {:stop  (fn [& _] (swap! events conj :stop))
                   :start (fn [_ opts]
                            (admission/with-lease :session-start {}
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

(deftest a-stop-takes-no-lease-unless-its-departure-restarts-the-runtime
  ;; A stop frees memory and must not wait for it first; the one start a stop makes — a departure
  ;; restarting the runtime for the sessions still on it — is admitted before its locks.
  (doseq [[restarts? admitted] [[false []] [true [[:session-start nil]]]]]
    (let [admits (atom [])]
      (with-session {:stop (fn [& _] nil)}
        (fn [kept]
          (with-redefs [engine/departure-restarts? (constantly restarts?)
                        admission/admit!   (fn [kind _]
                                             (swap! admits conj [kind (lock/holder lock-name)])
                                             {:id "l" :kind kind})
                        admission/release! (constantly nil)]
            (lifecycle/down! "feat" {:project "brian"}))
          (is (= admitted @admits) (str "a departure that restarts: " restarts?))
          (is (empty? @kept)))))))

(deftest an-up-that-joins-a-running-runtime-in-place-is-admitted-before-its-locks
  ;; `:wait false` joins a runtime already up in place, and a join that asks for a service the
  ;; runtime lacks restarts it under the union of its members' profiles — a start, which under the
  ;; locks would be refused rather than waited for.
  (let [admits (atom []) starts (atom 0)]
    (with-session {:start (fn [& _] (admission/with-lease :session-start {} #(swap! starts inc)))}
      (fn [kept]
        (with-redefs [nido.session.lifecycle/runtime-up? (constantly true)
                      admission/admit!   (fn [kind _]
                                           (swap! admits conj [kind (lock/holder lock-name)])
                                           {:id "l" :kind kind})
                      admission/release! (constantly nil)]
          (lifecycle/up! "feat" {:project "brian" :wait false}))
        (is (= [[:session-start nil]] @admits) "admitted once, with no lifecycle lock held")
        (is (= 1 @starts) "the join's start ran, under that lease")
        (is (empty? @kept)))))
  (with-redefs [nido.session.lifecycle/runtime-up? (constantly false)]
    (is (false? (#'lifecycle/lease-first? :up {:wait false} {:wt-path "/w" :instance-id "brian--feat"}))
        "a cold runtime handed to a boot of its own takes no lease here")
    (with-redefs [nido.session.lifecycle/effective-profile (constantly {:services []})
                  profiles/services-provisioned?           (constantly false)]
      (is (true? (#'lifecycle/lease-first? :up {:wait false}
                                           {:wt-path "/w" :instance-id "brian--feat" :project-name "brian"}))
          "a session that provisions no services is started in place, so its lease is taken first"))))

(deftest an-up-whose-runtime-came-up-after-its-lease-was-read-joins-it-in-place-on-a-lease
  ;; [one-boot-per-session]: read cold before the locks, so no lease was taken; up by the time the
  ;; locks are held. A join in place could restart it under the union of its members' profiles — a
  ;; start refused under the locks — so the up leaves them, takes its lease, and joins in place: no
  ;; boot is spawned.
  (let [reads (atom 0) starts (atom 0) boots (atom 0) admits (atom [])]
    (with-session {:start (fn [& _] (admission/with-lease :session-start {} #(swap! starts inc)))}
      (fn [kept]
        (with-redefs [nido.session.lifecycle/runtime-up?  (fn [_] (< 1 (swap! reads inc)))
                      nido.session.lifecycle/spawn-boot!  (fn [& _] (swap! boots inc) 4242)
                      profiles/services-provisioned?      (constantly true)
                      engine/load-session-edn             (constantly {})
                      nido.session.launcher/write-artifacts! (constantly nil)
                      state/upsert-registry!              (constantly nil)
                      admission/admit!                    (fn [kind _]
                                                            (swap! admits conj [kind (lock/holder lock-name)])
                                                            {:id "l" :kind kind})
                      admission/release!                  (constantly nil)]
          (lifecycle/up! "feat" {:project "brian" :wait false}))
        (is (zero? @boots) "no boot is spawned for a runtime that is up")
        (is (= 1 @starts) "the join ran in place")
        (is (= [[:session-start nil]] @admits) "on a lease taken with no lifecycle lock held")
        (is (empty? @kept))))))

(deftest a-destroy-takes-no-lease-before-its-locks-for-its-test-database
  ;; [admission-at-process-entry]: its stop frees memory, so a destroy waits for none before its
  ;; locks unless its departure restarts the runtime; its test databases are dropped after them.
  (doseq [[restarts? expected] [[true true] [false false]]]
    (with-redefs [engine/departure-restarts? (constantly restarts?)]
      (is (= expected (#'lifecycle/lease-first? :destroy {} {:wt-path "/w" :project-name "brian"}))
          (str "a destroy whose departure restarts its runtime: " restarts?))
      (is (= expected (#'lifecycle/lease-first? :down {} {:wt-path "/w" :project-name "brian"}))))))

(deftest a-background-boot-carries-a-tag-of-its-own-and-no-allocation-of-its-spawner
  ;; [the-boot-is-an-ordinary-up]: where the host has no cgroups an untagged descendant of an
  ;; entered verb is its helper, so the boot runs with a marker no allocation names, and with no
  ;; lease its spawner ran inside.
  (let [tmp (fs/create-temp-dir)
        log (str (fs/path tmp "boot.log"))]
    (try
      (let [r @(p/process {:extra-env {"NIDO_ADMISSION_LEASE" "spawner" "NIDO_ENCLOSURE" "nido-enc-operator-x"}}
                          "sh" "-c" @#'lifecycle/boot-shell log (#'lifecycle/boot-tag) "env")
            env (into {} (keep #(when-let [[_ k v] (re-find #"^([^=]+)=(.*)$" %)] [k v]))
                      (clojure.string/split-lines (slurp log)))]
        (is (zero? (:exit r)))
        (is (nil? (get env "NIDO_ADMISSION_LEASE")) "it is inside no allocation of its spawner's")
        (is (re-matches #"nido-boot-[0-9a-f]{16}" (str (get env "NIDO_ENCLOSURE")))
            "it carries a tag of its own, never none and never its spawner's"))
      (finally (fs/delete-tree tmp)))))

(deftest a-destroy-drops-its-test-databases-after-its-locks-on-a-lease-taken-first
  ;; [admission-at-process-entry]: the drop may start the test cluster, whatever was read of it,
  ;; so it runs once the destroy's locks are left, on a :session-start lease taken before the
  ;; drop's own locks — never waited for under a lock, never retried after a refusal — the
  ;; session's own database, and the runtime's once nobody is on it. A project with no test
  ;; cluster takes no lease.
  (doseq [cluster? [true false]]
    (let [tmp     (fs/create-temp-dir)
          dropped (atom [])
          admits  (atom [])]
      (try
        (with-redefs [lock/locks-dir                          (constantly (fs/path tmp "locks"))
                      nido.platform.core/nido-home            (constantly (str tmp))
                      nido.platform.core/log-step             (constantly nil)
                      lifecycle/resolve-project               (constantly ["p" {}])
                      lifecycle/with-context                  (fn [_ _] {:project-dir (str tmp) :project-name "p" :wt-path (str tmp "/wt")
                                                                         :name "wt" :own-path (str tmp "/wt") :worktrees-dir (str tmp)
                                                                         :branch "b" :instance-id "p--ws-1"})
                      nido.session.lifecycle/test-cluster?    (constantly cluster?)
                      engine/departure-restarts?              (constantly false)
                      engine/refuse-backing-worktree!         (fn [& _] nil)
                      engine/read-profile-for-session         (constantly {:worktree {:strategy :symlink}})
                      engine/read-session-edn                 (constantly {:services [{:name :test-db :type :test-pg}]})
                      engine/sessions-on                      (constantly [])
                      nido.session.test-pg/drop-session-db!   (fn [_ m]
                                                                ;; The cluster is stopped: its drop starts it.
                                                                (admission/with-lease
                                                                 :session-start {}
                                                                 #(swap! dropped conj (:instance-id m))))
                      admission/admit!                        (fn [kind _]
                                                                (swap! admits conj [kind (lock/holder "session-member-p--s")])
                                                                {:id "l" :kind kind})
                      admission/release!                      (constantly nil)
                      lifecycle/remove-symlink-worktree!      (fn [_] nil)
                      nido.session.links/delete-links!        (fn [_] nil)]
          (lifecycle/destroy! "s" {})
          (if cluster?
            (do (is (= ["p--s" "p--ws-1"] @dropped) "both test databases are dropped, on the lease")
                (is (= [[:session-start nil]] @admits) "admitted once, with no lifecycle lock held"))
            (do (is (empty? @dropped) "no test cluster: nothing to drop")
                (is (empty? @admits) "and no lease"))))
        (finally (fs/delete-tree tmp))))))
