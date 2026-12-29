(ns nido.platform.process-test
  (:require
   [babashka.fs :as fs]
   [babashka.process]
   [nido.platform.launch]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [nido.platform.process :as sut]))

;; These tests pin ports outside the run's clutch band, as a machine not yet adopted picks them.
;; The band's own tests put the real reading back, under a clutch of their own.
(def ^:private real-rest-of-band @#'nido.platform.process/rest-of-band)
(use-fixtures :each (fn [f] (with-redefs [nido.platform.process/rest-of-band (constantly nil)] (f))))


;; ---------------------------------------------------------------------------
;; find-available-port — browser-blocked ports
;;
;; Regression: session brian/vp-srf-ch was allocated app port 4045 (lockd).
;; The app bound it, listened on it, and answered curl with a 200, so
;; `session:status` reported "app alive / listening" and every nido surface
;; called the session healthy — while Chrome refused it outright with
;; ERR_UNSAFE_PORT. It presents as a dead session that is provably not dead.
;; ---------------------------------------------------------------------------

(defn- all-free
  "A port-free? that says yes to everything, so these tests exercise only the
   blocked-port rule and never depend on what is really listening."
  [_port]
  true)

(deftest find-available-port-skips-browser-blocked-ports-test
  (testing "walks past a blocked port even when it is free"
    (with-redefs [sut/port-free? all-free]
      (is (= 4046 (sut/find-available-port 4045 50))
          "4045 is lockd — free, bindable, and unopenable by a browser")))

  (testing "walks past a run of consecutive blocked ports"
    (with-redefs [sut/port-free? all-free]
      (is (= 5062 (sut/find-available-port 5060 50))
          "5060 sip and 5061 sips are both blocked")))

  (testing "returns an unblocked free port unchanged"
    (with-redefs [sut/port-free? all-free]
      (is (= 4100 (sut/find-available-port 4100 50)))))

  (testing "blocked and occupied compose"
    ;; 4045 blocked, 4046 occupied -> 4047.
    (with-redefs [sut/port-free? (fn [p] (not= p 4046))]
      (is (= 4047 (sut/find-available-port 4045 50)))))

  (testing "still throws when nothing is available within max-attempts"
    (with-redefs [sut/port-free? (fn [_] false)]
      (is (thrown? clojure.lang.ExceptionInfo
                   (sut/find-available-port 4100 3))))))

(deftest browser-blocked-ports-covers-nido-ranges-test
  (testing "every browser-blocked port inside the app range is listed"
    ;; App ports are drawn from [3100 5100) (see engine/pre-allocate-ports).
    ;; These are the members of Chromium's kRestrictedPorts that fall in it;
    ;; dropping any one of them reopens the trap above.
    (is (= [3659 4045 4190 4444 5060 5061]
           (sort (filter #(and (>= % 3100) (< % 5100))
                         sut/browser-blocked-ports)))))

  (testing "the X11 and irc ports inside the pg range are listed"
    ;; Per-session pg ports come from [5500 7500). Nothing points a browser at
    ;; postgres, but the allocator is shared and walks upward across ranges.
    (is (every? sut/browser-blocked-ports [6000 6566 6665 6697]))))

(deftest the-boot-and-load-come-from-proc
  (let [files {"/proc/sys/kernel/random/boot_id" "a8233b50-fb6b-48ed-8221-ab61a7310362\n"
               "/proc/stat"                      "cpu  1 2 3\nbtime 1795023206\nprocesses 9\n"
               "/proc/loadavg"                   "0.52 0.58 0.59 1/563 98271\n"}]
    (with-redefs [fs/exists?         (fn [p] (contains? files (str p)))
                  fs/read-all-bytes  (fn [p] (.getBytes ^String (get files (str p)) "UTF-8"))
                  nido.platform.launch/sh! (fn [& _] (throw (ex-info "no sysctl on Linux" {})))]
      (is (= {:id "a8233b50-fb6b-48ed-8221-ab61a7310362" :began-at "2026-11-18T17:33:26Z"}
             (sut/host-boot)))
      (is (= 0.52 (sut/load-average))))))

(deftest the-boot-s-id-is-the-kernel-s-own
  (let [f "/proc/sys/kernel/random/boot_id"]
    (if-not (fs/exists? f)
      (println "nido.platform.process-test: this machine has no" f "- reading the real one checked nothing")
      ;; read by another program: what is under test is how nido reads a /proc file
      (let [said (str/trim (:out (nido.platform.launch/call! ["cat" f] {:timeout-ms 5000})))]
        (is (re-matches #"[0-9a-f-]{36}" said))
        (is (= said (:id (sut/host-boot))))))))

;; ---------------------------------------------------------------------------
;; wait-within! — a wall clock on a launched process

(deftest a-process-past-its-budget-is-killed-and-says-so
  (let [proc (.start (ProcessBuilder. ["sleep" "30"]))
        t0   (System/currentTimeMillis)
        out  (sut/wait-within! proc 200)]
    (is (:timed-out? out))
    (is (not (.isAlive proc)))
    (is (< (- (System/currentTimeMillis) t0) 15000) "killed on SIGTERM, not waited out")))

(deftest a-process-inside-its-budget-answers-its-own-exit
  (is (= {:exit 3 :timed-out? false}
         (sut/wait-within! (.start (ProcessBuilder. ["sh" "-c" "exit 3"])) 10000)))
  (is (= {:exit 0 :timed-out? false}
         (sut/wait-within! (.start (ProcessBuilder. ["true"])) nil))
      "nil is no limit"))

(deftest a-pid-s-start-tells-its-process-from-a-later-one
  (let [me (.pid (java.lang.ProcessHandle/current))]
    (testing "a running process answers when it started"
      (is (<= (sut/process-started me) (System/currentTimeMillis))))
    (testing "a pid nothing runs under is gone, not unknown"
      (let [p   (.start (ProcessBuilder. ["true"]))
            pid (.pid p)]
        (.waitFor p)
        (is (= :gone (sut/process-started pid)))))))

;; ---------------------------------------------------------------------------
;; scope names — the owners an older release's systemd scopes carry, read back from history
;; ---------------------------------------------------------------------------

(def ^:private recorded-scopes
  "Scope names an older release placed, as Metrology's history holds them, with the owner each
   was placed for."
  {"nido-run-nido\\x2fws\\x2d20261130\\x2ddc4f70-turn\\x201\\x20first-3-58d76b7c8ee449b4.scope"
   {:kind :run :parts ["nido/ws-20261130-dc4f70" "turn 1 first" "3"]}
   "nido-agent-run\\x2d20261130\\x2dabc-809b4f30a4dc4fac.scope" {:kind :agent :parts ["run-20261130-abc"]}
   "nido-agent--99bd000c903b440a.scope" {:kind :agent :parts [""]}
   "nido-service-brian\\x2d\\x2dfeature\\x2dx-repl-bd0d964cf4f744cc.scope"
   {:kind :service :parts ["brian--feature-x" "repl"]}
   "nido-pg-state-brian\\x2d\\x2da-c5769e2df8194c92.scope" {:kind :pg :parts ["state" "brian--a"]}
   "nido-fukan-check-\\x2fhome\\x2fu\\x2fCode\\x2fnido\\x2dworktrees\\x2fa\\x20b\\x2dc-d3597a3b41c641b8.scope"
   {:kind :fukan :parts ["check" "/home/u/Code/nido-worktrees/a b-c"]}
   "nido-run-p\\x2fws-\\xc3\\xbcn\\xc3\\xafcode\\x20\\xe2\\x9c\\x93\\x20\\x5cx41\\x20\\x2d\\x2d\\x20\\x22q\\x22-1-a1e2494ad4754946.scope"
   {:kind :run :parts ["p/ws" "ünïcode ✓ \\x41 -- \"q\"" "1"]}})

(deftest the-name-gives-back-the-owner
  (doseq [[n o] recorded-scopes]
    (is (= o (sut/scope-owner n)) (str "full form reads back: " n))
    (is (= o (sut/scope-owner (str "/user.slice/user@1000.service/nido.slice/nido-jobs.slice/" n)))
        "read off a cgroup path by its last segment")))

(deftest an-over-long-owner-is-shortened-and-marked-never-misattributed
  (let [d  (apply str (repeat 83 "d"))
        n  (str "nido_s-fukan-check-\\x2fhome\\x2fu\\x2f" d "-a05479d7b8168d1b-80de96a81288469b.scope")
        r  (sut/scope-owner n)]
    (is (= :fukan (:kind r)))
    (is (true? (:shortened r)))
    (is (not (contains? r :parts)) "no :parts, so no reader takes it for a full owner")
    (is (= "a05479d7b8168d1b" (:digest r)))))

(deftest a-name-nido-did-not-build-has-no-owner
  (doseq [u ["nido-core.service" "nido-intake.service" "session-3.scope" "init.scope"
             "nido-run-0123456789abcdef.scope"                 ; the digest name a run carried before
             "nido-session-0123456789abcdef0123456789abcdef.scope" ; the random name a session carried
             "nido-run-a-b-XYZ.scope" "nido-run-a\\x2-0123456789abcdef.scope"
             "nido-run-\\x41-0123456789abcdef.scope"           ; an escape the encoding never writes
             "nido_s-run-a-nothex-0123456789abcdef.scope" "" "nido-.scope"]]
    (is (nil? (sut/scope-owner u)) u)))

;; ---------------------------------------------------------------------------
;; the clutch's band
;; ---------------------------------------------------------------------------

(defn- with-clutch-home
  "Call `f` with a throwaway home for the band tests' clutch, whose port ledger lives under it."
  [f]
  (let [home (str (fs/create-temp-dir {:prefix "band-home-"}))]
    (try (f home) (finally (fs/delete-tree home)))))

(deftest picks-stay-in-the-rest-of-the-band
  (with-clutch-home
   (fn [home]
  (with-redefs [nido.platform.process/rest-of-band real-rest-of-band
                nido.platform.clutch/current (constantly [:clutch {:name "t" :home home :band [31000 31010]
                                                                   :mothership? true}])]
    (testing "a declared range sharing no port with the band yields the whole rest"
      (is (<= 31001 (sut/deterministic-port "seed" 3100 5100) 31010)))
    (testing "a declared range is clipped to the band"
      (is (<= 31005 (sut/deterministic-port "seed" 31005 40000) 31010)))
    (testing "a search never leaves the band, wrapping at its top"
      (let [p (sut/find-available-port 31010 50)]
        (is (<= 31001 p 31010))))
    (testing "a band holds its top port: a pick there answers it when it is free"
      (when (sut/port-free? 31010)
        (is (= 31010 (sut/find-available-port 31010 1)))))))))

(deftest a-refused-clutch-refuses-a-pick
  (with-redefs [nido.platform.process/rest-of-band real-rest-of-band
                nido.platform.clutch/current (constantly [:refused {:why "no clutch resolved" :clutches []}])]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no clutch resolved"
                          (sut/deterministic-port "seed" 3100 5100)))))

(deftest a-reserved-band-is-held-until-released
  (with-clutch-home
   (fn [home]
  (let [owner (str (fs/create-temp-dir {:prefix "child-m-"}))]
    (try
      (with-redefs [nido.platform.process/rest-of-band real-rest-of-band
                    nido.platform.clutch/current (constantly [:clutch {:name "t" :home home :band [31100 31140]
                                                                           :mothership? true}])]
        (let [[lo hi] (sut/reserve-band! owner 5)]
          (is (= 5 (inc (- hi lo))) "a Band holds both its ends")
          (is (<= 31101 lo) "never the band's first port, the dashboard's")
          (is (<= hi 31140))
          (testing "neither a pick nor another reservation answers a reserved port"
            (is (not (<= lo (sut/find-available-port lo 40) hi)))
            (let [[lo2] (sut/reserve-band! (str owner "-other") 5)]
              (is (> lo2 hi))
              (sut/release-ports! (str owner "-other"))))
          (testing "an owner whose directory is gone holds nothing"
            (fs/delete-tree owner)
            (is (= lo (sut/find-available-port lo 1))))
          (sut/release-ports! owner)))
      (finally (fs/delete-tree owner)))))))

(deftest a-band-with-no-rest-answers-no-port
  ;; A one-port band is the dashboard's alone: its rest, [lo+1 lo+1), holds no port, and a pick
  ;; probing past it would answer a port of another clutch's band.
  (with-clutch-home
   (fn [home]
     (with-redefs [nido.platform.process/rest-of-band real-rest-of-band
                   nido.platform.clutch/current (constantly [:clutch {:name "t" :home home :band [31200 31200]
                                                                      :mothership? true}])
                   sut/port-free? (constantly true)]
       (is (thrown-with-msg? clojure.lang.ExceptionInfo #"holds no port"
                             (sut/find-available-port 31201 10)))
       (is (thrown-with-msg? clojure.lang.ExceptionInfo #"holds no port"
                             (sut/deterministic-port "seed" 3100 5100)))
       (is (thrown? clojure.lang.ExceptionInfo (sut/reserve-band! (str home "-child") 1)))))))

(deftest a-project-shell-carries-the-clutch-this-process-acts-for
  ;; It runs in a worktree or nido's checkout, outside the home: a nido verb under it resolves its
  ;; clutch from what it is handed, not from its cwd.
  (with-redefs [sut/inherited-env (constantly {"PATH" "/bin"})
                nido.platform.clutch/current (constantly [:clutch {:name "t" :home "/tmp/m-t" :machine "/tmp/m"}])]
    (let [env (sut/project-shell-env {"X" "1"})]
      (is (= "/tmp/m-t" (get env "NIDO_HOME")))
      (is (= "/tmp/m" (get env "NIDO_MACHINE")))
      (is (= "1" (get env "X"))))))

(deftest a-project-shell-is-the-callers-environment-its-clutch-and-what-the-call-sets
  (with-redefs [sut/inherited-env (constantly {"PATH" "/bin" "BASH_ENV" "env.sh" "ENV" "rc" "NIDO_HOME" "/other"})
                nido.platform.clutch/current (constantly [:clutch {:name "t" :home "/tmp/m-t" :machine "/tmp/m"}])]
    (is (= (merge {"PATH" "/bin"} (nido.platform.clutch/child-env) {"X" "1"})
           (sut/project-shell-env {"X" "1"}))
        "no startup file of the caller's, and nothing else added or lost")
    (is (= "mine.sh" (get (sut/project-shell-env {"BASH_ENV" "mine.sh"}) "BASH_ENV"))
        "the call may still set one")))

(deftest a-restarted-server-takes-its-held-port-again-and-strands-none
  ;; A preview's preference was taken when it first started, so it was handed another port; once
  ;; the preference is free again a restart must not move it and leave the old port held.
  (with-clutch-home
   (fn [home]
     (with-redefs [nido.platform.process/rest-of-band real-rest-of-band
                   nido.platform.clutch/current (constantly [:clutch {:name "t" :home home :band [31200 31240]
                                                                      :mothership? true}])]
       (let [owner "preview:p/s" held #(set (keep (fn [[p o]] (when (= o owner) p))
                                                  (nido.platform.io/read-edn (#'sut/port-ledger-path))))
             first-pick (with-open [_ (java.net.ServerSocket. 31205)]
                          (binding [sut/*port-owner* owner] (sut/find-available-port 31205 30)))]
         (is (not= 31205 first-pick))
         (let [again (binding [sut/*port-owner* owner] (sut/find-available-port 31205 30))]
           (is (= first-pick again) "the held port, not the preference now free")
           (is (= #{first-pick} (held))))
         (testing "a held port nothing holds open is let go of by the owner's next pick"
           (nido.platform.io/update-edn! (#'sut/port-ledger-path) #(assoc % 31230 owner))
           (binding [sut/*port-owner* owner] (sut/find-available-port 31205 30))
           (is (= #{first-pick} (held))))
         (testing "a release keeps a port a server still listens on"
           (with-open [_ (java.net.ServerSocket. (int first-pick))]
             (sut/release-ports! owner)
             (is (= #{first-pick} (held))))
           (sut/release-ports! owner)
           (is (empty? (held)))))))))
