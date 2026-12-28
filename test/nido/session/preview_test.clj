(ns nido.session.preview-test
  (:require [org.httpkit.server :as http-kit]
            [babashka.classpath :as cp]
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.core :as core]
   [nido.platform.enclosure :as enclosure]
   [nido.platform.enclosure.container :as container]
   [nido.platform.launch :as launch]
   [nido.platform.process :as proc]
   [nido.session.container :as csession]
   [nido.session.lifecycle :as lifecycle]
   [nido.session.preview :as pv]
   [nido.session.state :as state]
   [nido.test.lifecycle :as test-lifecycle]
   [org.httpkit.client :as http]))

(deftest releasing-a-preview-forgets-every-copy-of-its-port
  ;; A refresh that fails releases the preview's port; a later start must pick one again, never
  ;; bind the cached or recorded copy another owner may since have been handed.
  (let [k ["p" (str "s-" (random-uuid))] released (atom [])
        f (#'pv/pid-file k)]
    (with-redefs [proc/release-ports! (fn [o] (swap! released conj o))]
      (swap! @#'pv/previews assoc k {:port 4242 :pid nil})
      (fs/create-dirs (fs/parent f))
      (spit f (pr-str {:pid 999999999 :port 4242}))
      (#'pv/release! k)
      (is (nil? (get @@#'pv/previews k)) "the cached entry is gone")
      (is (not (fs/exists? f)) "the recorded port is gone")
      (is (= [(str "preview:" (first k) "/" (second k))] @released)))))

(deftest a-recorded-port-is-never-bound-again
  ;; A record carried from another band — adopt moves the legacy home's — names a port no ledger of
  ;; this clutch holds: a start takes the port platform-process picks.
  (let [k ["p" (str "s-" (random-uuid))] started (atom nil)
        f (#'pv/pid-file k)]
    (fs/create-dirs (fs/parent f))
    (spit f (pr-str {:pid 999999999 :port 24242}))
    (with-redefs [pv/free-port (constantly 9123)
                  pv/code-dir  (constantly "/code")
                  pv/start!    (fn [_ _ port] (reset! started port) {:pid 1 :port port})]
      (pv/url "p" (second k))
      (is (= 9123 @started))
      (is (not (fs/exists? f)) "the record is forgotten"))))

(deftest a-preview-that-will-not-start-gives-its-port-back
  ;; The port is held for the preview from the pick; a start that throws leaves nothing on it.
  (let [k ["p" (str "s-" (random-uuid))] released (atom [])]
    (with-redefs [pv/free-port          (constantly 9124)
                  pv/code-dir           (constantly "/code")
                  pv/start!             (fn [& _] (throw (ex-info "load error" {})))
                  proc/release-ports!   (fn [o] (swap! released conj o))]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"load error" (pv/url "p" (second k))))
      (is (= [(str "preview:" (first k) "/" (second k))] @released)))))

(deftest a-start-that-throws-after-caching-its-process-stops-it-before-letting-the-port-go
  ;; The pid record is written after the process is cached; a start that throws in between has
  ;; recorded it nowhere else, so the cleanup must stop the cached one before releasing its port.
  (let [k ["p" (str "s-" (random-uuid))]
        live (.start (ProcessBuilder. ^java.util.List ["sleep" "30"]))]
    (try
      (with-redefs [pv/free-port        (constantly 9125)
                    pv/code-dir         (constantly "/code")
                    pv/start!           (fn [k _ port]
                                          (swap! @#'pv/previews assoc k (merge {:port port :pid (.pid ^Process live)}
                                                                               (#'pv/identity-of (.pid ^Process live))))
                                          (throw (ex-info "pid file not written" {})))
                    proc/release-ports! (fn [_] nil)]
        (is (thrown? clojure.lang.ExceptionInfo (pv/url "p" (second k))))
        (is (not (.isAlive ^Process live)) "the cached process is stopped")
        (is (nil? (get @@#'pv/previews k))))
      (finally (.destroyForcibly ^Process live)))))

(deftest a-preview-serves-the-whole-dashboard-from-the-sessions-code
  ;; A real preview of a tree holding what this one holds, so a library the dashboard comes to
  ;; require is on its classpath or this fails, whichever library it is.
  (let [wt (str (fs/create-temp-dir)) session (str "s-" (random-uuid))]
    (try
      (doseq [d ["src" "resources" "libraries"]]
        (fs/create-sym-link (fs/path wt d) (fs/path (core/loaded-root) d)))
      (with-redefs [pv/code-dir (constantly wt)]
        (let [cp (#'pv/classpath wt)
              r  @(http/get (str (pv/url "p" session) "/_catalog") {:timeout 15000})]
          (is (not (str/includes? cp (str (core/loaded-root) "/"))) "nothing of the code this process runs")
          (is (= 200 (:status r)) (str (:error r)))))
      (finally (pv/stop! "p" session)
               (fs/delete-tree wt)))))

(deftest a-preview-started-from-a-release-runs-none-of-the-release
  ;; A dashboard runs a release's copy of nido, whose marked source is the checkout it was copied
  ;; from: what is the session's to supply is told by the copy, never by the checkout.
  (with-redefs [core/loaded-root     (constantly "/home/core/releases/r1")
                core/nido-source-dir (constantly "/checkout")
                cp/get-classpath     (constantly (str/join ":" ["/home/core/releases/r1/src"
                                                                "/home/core/releases/r1/resources"
                                                                "/home/core/releases/r1/test"
                                                                "/m2/malli.jar"
                                                                "/gitlibs/lexicon/src"
                                                                "/home/core/releases/r1/libraries/dock/src"
                                                                "/home/core/releases/r1/libraries/dock/resources"]))]
    (is (= ["/wt/src" "/wt/resources" "/wt/test" "/m2/malli.jar" "/gitlibs/lexicon/src"
            "/wt/libraries/dock/src" "/wt/libraries/dock/resources"]
           (str/split (#'pv/classpath "/wt") #":")))))

(deftest a-preview-started-through-a-link-to-a-release-runs-none-of-the-release
  ;; The installed dashboard runs `core/dashboard`, a link to its release: its own paths name the
  ;; link, and its libraries' the release the link points at.
  (let [home (str (fs/canonicalize (fs/create-temp-dir)))
        rel  (str (fs/path home "releases" "r1"))
        link (str (fs/path home "dashboard"))]
    (try
      (fs/create-dirs (fs/path rel "libraries" "dock" "src"))
      (fs/create-sym-link link rel)
      (with-redefs [core/loaded-root (constantly link)
                    cp/get-classpath (constantly (str/join ":" [(str link "/src") (str link "/resources")
                                                                (str link "/test") "/m2/malli.jar"
                                                                (str rel "/libraries/dock/src")]))]
        (is (= ["/wt/src" "/wt/resources" "/wt/test" "/m2/malli.jar" "/wt/libraries/dock/src"]
               (str/split (#'pv/classpath "/wt") #":"))))
      (finally (fs/delete-tree home)))))

(deftest in-the-runtime-a-preview-is-opened-by-name-never-at-a-port-of-the-container
  (let [s "chat-1"]
    (with-redefs-fn {#'pv/start-if-none! (constantly {:port 9126})}
      (fn []
        (with-redefs [container/runtime? (constantly false)]
          (is (= "http://127.0.0.1:9126" (pv/url "nido" s))))
        (with-redefs [container/runtime? (constantly true)]
          (is (re-matches #"http://chat-1\.nido\.preview\.localhost(:\d+)?" (pv/url "nido" s)))
          (is (not (re-find #"9126" (pv/url "nido" s)))))))))

(defn- with-listener
  "`f` called with the port of a socket that listens on the loopback."
  [f]
  (with-open [ss (java.net.ServerSocket. 0 50 (java.net.InetAddress/getByName "127.0.0.1"))]
    (f (.getLocalPort ss))))

(deftest a-running-preview-is-found-by-the-name-its-url-gives-it
  (with-listener
    (fn [port]
      (let [s "explore/x" part (csession/session-part s)]
        (swap! @#'pv/previews assoc ["nido" s] {:port port :pid 1} ["nido" "dead"] {:port 1 :pid 999999999})
        (try
          (is (= {:host "127.0.0.1" :port port} (pv/running-at part "nido") (pv/running-at part "NIDO")))
          (is (nil? (pv/running-at "explore-x" "nido")) "not another session's")
          (is (nil? (pv/running-at "dead" "nido")) "one that answers no more is none")
          (finally (swap! @#'pv/previews dissoc ["nido" s] ["nido" "dead"])))))))

(deftest a-recorded-pid-another-process-has-now-is-forgotten-never-signalled
  ;; r11-sessions I2: a replaced dashboard's container numbers its processes from 1 again, so the
  ;; recorded pid is some other process's
  (let [k ["p" (str "s-" (random-uuid))] f (#'pv/pid-file k)
        other (.start (ProcessBuilder. ^java.util.List ["sleep" "30"]))
        pid (.pid ^Process other)
        mine (#'pv/identity-of pid)
        stop! (fn [m] (spit f (pr-str m)) (with-redefs [proc/release-ports! (constantly nil)] (pv/stop! "p" (second k))))]
    (fs/create-dirs (fs/parent f))
    (try
      (doseq [[what m] {"an earlier release's record"      {:pid pid :port 4242}
                        "one of a process started earlier" (assoc mine :pid pid :port 4242 :started (dec (:started mine)))
                        "one of another container"         (assoc mine :pid pid :port 4242 :host "gone")}]
        (stop! m)
        (is (.isAlive ^Process other) what)
        (is (not (fs/exists? f)) (str what " is forgotten")))
      (stop! (assoc mine :pid pid :port 4242))
      (is (not (.isAlive ^Process other)) "the very process recorded is stopped")
      (finally (.destroyForcibly ^Process other)))))

(deftest in-the-runtime-a-preview-runs-in-a-container-of-its-own
  ;; r11-sessions I1: the dashboard's container holds the secrets and the control socket, so no
  ;; session's code runs in it
  (with-listener
    (fn [port]
      (let [k ["p" (str "s-" (random-uuid))] started (atom nil) ended (atom [])
            run (fn [runtime?]
                  (with-redefs [container/runtime?          (constantly runtime?)
                                launch/operator-enclosure   (constantly {:id "op" :class :operator :owner {:kind :operator :id "o"}})
                                enclosure/make              (fn [owner class opts] {:id "nido-b-job-1" :class class :owner owner :caps (:caps opts)})
                                enclosure/reached-at        (constantly "127.0.0.1")
                                enclosure/end!              (fn [_ id] (swap! ended conj id) {:ended true})
                                enclosure/remove!           (fn [_ id] (swap! ended conj [:removed id]) {:removed true})
                                launch/start-owned!         (fn [enc argv _ _] (reset! started {:enc enc :argv argv}) {:started true :pid 999999999})
                                proc/release-ports!         (constantly nil)
                                pv/free-port                (constantly port)
                                pv/code-dir                 (constantly (System/getProperty "java.io.tmpdir"))]
                    (pv/refresh! "p" (second k))
                    (let [r {:enc (:enc @started) :argv (:argv @started) :record (read-string (slurp (#'pv/pid-file k)))}]
                      (when runtime?
                        (testing "one a replaced dashboard left is still reached, and is ended by id"
                          (swap! @#'pv/previews dissoc k)
                          (is (= {:host "127.0.0.1" :port port} (pv/running-at (csession/session-part (second k)) "p")))
                          (pv/stop! "p" (second k))
                          (is (= ["nido-b-job-1" [:removed "nido-b-job-1"]] @ended))))
                      (swap! @#'pv/previews dissoc k)
                      r)))]
        (let [{:keys [enc argv record]} (run true)]
          (is (= [:job {:kind :operator :id "o"}] ((juxt :class :owner) enc)))
          (is (some #{"NIDO_UI_BIND=0.0.0.0"} argv) "reached over the clutch's network")
          (is (some #{(str "NIDO_PREVIEW=" (csession/host-of "p" (second k)) ".preview.localhost 127.0.0.1")} argv)
              "it is told the names it is reached by: a browser's, and its container's")
          (is (not-any? #(re-find #"SECRETS|CTL_SOCKET|/nido/(secrets|ctl)" (str %)) argv))
          (is (= {:enclosure "nido-b-job-1" :port port} record)))
        (let [{:keys [enc argv]} (run false)]
          (is (= :operator (:class enc)) "a host has the one Enclosure")
          (is (some #{"NIDO_PREVIEW=127.0.0.1"} argv))
          (is (some #{"NIDO_UI_BIND=127.0.0.1"} argv)))))))

(deftest a-container-still-being-started-is-not-one-that-ended
  ;; until the run that starts it returns, the runtime holds no such container
  (let [k ["p" (str "s-" (random-uuid))] starter (.start (ProcessBuilder. ^java.util.List ["sleep" "1"]))
        asked-while-starting (atom false) ended (atom [])]
    (with-redefs [container/runtime?        (constantly true)
                  launch/operator-enclosure (constantly {:id "op" :class :operator :owner {:kind :operator :id "o"}})
                  enclosure/make            (fn [owner class _] {:id "nido-ctr-1" :class class :owner owner})
                  enclosure/reached-at      (constantly "127.0.0.1")
                  enclosure/exit-status     (fn [& _] (when (.isAlive ^Process starter) (reset! asked-while-starting true)) {:gone true})
                  enclosure/end!            (fn [_ id] (swap! ended conj id) {:ended true})
                  enclosure/remove!         (constantly {:removed true})
                  launch/start-owned!       (fn [& _] {:started true :pid (.pid ^Process starter)})
                  proc/release-ports!       (constantly nil)
                  pv/free-port              (constantly 1)
                  pv/code-dir               (constantly (System/getProperty "java.io.tmpdir"))]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"exited while starting" (pv/refresh! "p" (second k))))
      (is (not @asked-while-starting) "judged only once its start has returned")
      (is (= ["nido-ctr-1"] (distinct @ended)) "and what was started is ended")
      (is (not (fs/exists? (#'pv/pid-file k)))))))

(deftest a-previews-redirect-is-not-followed-in-its-stead
  (let [seen (atom [])
        stop (http-kit/run-server (fn [r] (swap! seen conj (when (pv/for-a-guest? r) (:uri r))) {:status 307 :headers {"location" "/board"} :body ""}) {:port 0 :ip "127.0.0.1"})
        port (:local-port (meta stop))
        s    (str "s-" (random-uuid))]
    (swap! @#'pv/previews assoc ["nido" s] {:port port :pid 1})
    (try
      (doseq [method [:get :post]]
        (is (= [307 "/board" (str "http://127.0.0.1:" port "/x")]
               ((juxt :status #(get-in % [:headers "Location"]) :asked) (pv/forward! "nido" s {:request-method method :uri "/x" :headers {}})))))
      (is (= ["/x" "/x"] @seen))
      (finally (swap! @#'pv/previews dissoc ["nido" s]) (stop :timeout 100)))))

(deftest a-previews-answer-too-large-to-hold-is-refused
  (let [stop (http-kit/run-server (fn [_] {:status 200 :body (apply str (repeat 300000 "x"))}) {:port 0 :ip "127.0.0.1"})
        port (:local-port (meta stop)) s (str "s-" (random-uuid))
        ask  #(pv/forward! "nido" s {:request-method :get :uri "/x" :headers {}})]
    (swap! @#'pv/previews assoc ["nido" s] {:port port :pid 1})
    (try
      (is (= [200 300000] ((juxt :status (comp count :body)) (ask))))
      (with-redefs [pv/answer-limit 1000]
        (let [r (ask)]
          (is (= 502 (:status r)))
          (is (str/includes? (:body r) "answered more than"))
          (is (:asked r) "its own answer's end, not a preview that does not run")))
      (finally (swap! @#'pv/previews dissoc ["nido" s]) (stop :timeout 100)))))

(deftest forwarding-starts-no-preview
  ;; the request that forwards carries no key, and starting one runs a session's code
  (with-redefs [pv/start! (fn [& _] (throw (ex-info "started" {})))]
    (let [r (pv/forward! "p" (str "s-" (random-uuid)) {:request-method :get :uri "/_catalog" :headers {}})]
      (is (= 503 (:status r)))
      (is (str/includes? (:body r) "No preview"))
      (is (nil? (:asked r)) "told from a preview's own 503"))))

;; ── its end, and its admission ───────────────────────────────────────────────

(defn- in-a-container
  "`f` run where previews run in containers of their own, on `port`; `held` collects {:argv :ended}."
  [port held f]
  (with-redefs [container/runtime?        (constantly true)
                launch/operator-enclosure (constantly {:id "op" :class :operator :owner {:kind :operator :id "o"}})
                enclosure/make            (fn [owner class _] {:id "nido-ctr-9" :class class :owner owner})
                enclosure/reached-at      (constantly "127.0.0.1")
                enclosure/exit-status     (fn [_ id] (if (some #{id} (:ended @held)) {:gone true} {}))
                enclosure/end!            (fn [_ id] (swap! held update :ended conj id) {:ended true})
                enclosure/remove!         (constantly {:removed true})
                launch/start-owned!       (fn [_ argv _ _] (swap! held update :argv conj argv) ((:on-start @held (fn []))) {:started true :pid 999999999})
                proc/release-ports!       (constantly nil)
                pv/free-port              (constantly port)
                pv/code-dir               (constantly (System/getProperty "java.io.tmpdir"))]
    (f)))

(deftest a-page-that-opens-as-an-idle-preview-is-stopped-keeps-it-or-finds-none
  ;; [a-preview-ends]
  (with-listener
    (fn [port]
      (let [s (str "s-" (random-uuid)) k ["p" s] part (csession/session-part s) held (atom {:ended [] :argv []})
            later (+ (System/currentTimeMillis) (* 60000 600)) found (atom nil)
            join! #(pv/joined! part "P" (fn [] (reset! found [(some? (pv/running-at part "P")) (:ended @held)])))]
        (in-a-container port held
          (fn []
            (testing "joined once the reaper has looked and before it stops it: kept"
              (pv/refresh! "p" s)
              (reset! held {:ended [] :argv []})
              (let [open (promise) go (promise) looked (atom 0) unused? @#'pv/unused?]
                (with-redefs [pv/unused? (fn [a now]
                                           (let [r (unused? a now)]
                                             ;; the first look found it unused: a page opens now, and stays
                                             (when (and (= a k) (= 1 (swap! looked inc)))
                                               (future (pv/joined! part "P" (fn [] (deliver open true) (deref go 5000 nil))))
                                               (deref open 5000 nil))
                                             r))]
                  (#'pv/reap-idle! later))
                (is (= 2 @looked))
                (is (empty? (:ended @held)))
                (deliver go true)))
            (testing "joined while it is being stopped: it waits, and finds none"
              (let [joiner (promise)]
                (with-redefs [enclosure/end! (fn [_ id]
                                               (deliver joiner (future (join!)))
                                               (Thread/sleep 300)
                                               (is (nil? @found) "it is not handed one about to go")
                                               (swap! held update :ended conj id) {:ended true})]
                  (swap! @#'pv/uses assoc k {:last 0 :open 0})
                  (#'pv/reap-idle! later)
                  (deref (deref joiner 5000 nil) 5000 nil))
                (is (= ["nido-ctr-9"] (:ended @held)))
                (is (= [false ["nido-ctr-9"]] @found))))))))))

(deftest a-preview-nobody-uses-ends-by-itself
  (with-listener
    (fn [port]
      (let [s (str "s-" (random-uuid)) k ["p" s] held (atom {:ended [] :argv []})
            minutes #(* 60000 %) now (System/currentTimeMillis)]
        (in-a-container port held
          (fn []
            (pv/refresh! "p" s)
            (reset! held {:ended [] :argv []})
            (swap! @#'pv/uses assoc k {:last now})
            (#'pv/reap-idle! (+ now (minutes 29)))
            (is (empty? (:ended @held)))
            (testing "a page left open on it keeps it"
              (pv/joined! (csession/session-part s) "P"
                          (fn [] (#'pv/reap-idle! (+ (System/currentTimeMillis) (minutes 600)))))
              (is (empty? (:ended @held))))
            (testing "one a replaced dashboard left counts from when it is first seen"
              (swap! @#'pv/uses dissoc k)
              (swap! @#'pv/previews dissoc k)
              (#'pv/reap-idle! now)
              (#'pv/reap-idle! (+ now (minutes 29)))
              (is (empty? (:ended @held)))
              (#'pv/reap-idle! (+ now (minutes 30)))
              (is (= ["nido-ctr-9"] (:ended @held)))
              (is (not (fs/exists? (#'pv/pid-file k)))))))))))

;; ── its session's end ────────────────────────────────────────────────────────

(defn- with-a-turn
  "`(f run held s)` over session `feat` of brian (`nido.test.lifecycle`) whose preview runs, while a
   chat's turn runs in it that refreshes the preview as it ends — which it does as its agent's
   container is removed, by whichever call removes that. `(run verb)` runs a lifecycle verb on it."
  [opts f]
  (with-listener
    (fn [port]
      (test-lifecycle/with-session opts
        (fn [wt _]
          (let [k ["brian" "feat"] turn? (atom true)
                turn-ends (fn [& _] (when (compare-and-set! turn? true false) (pv/refresh! "brian" "feat")) {:gone 1})
                down csession/down! destroy csession/destroy!
                held (atom {:ended [] :argv [] :ports 0})]
            (in-a-container port held
              (fn []
                (with-redefs-fn {#'pv/code-dir (constantly wt)
                                 #'lifecycle/verb-here? (constantly true)
                                 #'lifecycle/refuse-not-owned! (constantly nil)
                         #'lifecycle/keep-uncommitted-work! (constantly nil)
                                 #'proc/release-ports! (fn [_] (swap! held update :ports inc))
                                 #'csession/end-chats! turn-ends
                                 #'csession/down!    (fn [& a] (turn-ends) (apply down a))
                                 #'csession/destroy! (fn [& a] (turn-ends) (apply destroy a))
                                 #'lifecycle/remove-git-worktree! (fn [_ wt & _] (fs/delete-tree wt))}
                  (fn []
                    (try
                      (pv/refresh! "brian" "feat")
                      ;; the down runs in a container of its own, which knows the preview by its record alone
                      (swap! @#'pv/previews dissoc k)
                      (reset! held {:ended [] :argv [] :ports 0})
                      (f (fn [verb] (verb "feat" {:project "brian"})) held k)
                      (finally (swap! @#'pv/previews dissoc k)))))))))))))

(deftest a-preview-ends-with-its-session-though-a-turn-runs-in-it
  (doseq [[verb run] {"down" lifecycle/down! "destroy" lifecycle/destroy! "reset" lifecycle/reset!}]
    (with-a-turn {}
      (fn [verb! held k]
        (verb! run)
        (is (= ["nido-ctr-9"] (:ended @held)) (str verb ": the one that ran is ended, its lease with it"))
        (is (empty? (:argv @held)) (str verb ": the turn's end started no other"))
        (is (not (fs/exists? (#'pv/pid-file k))) (str verb ": no record is left"))
        (is (nil? (get @@#'pv/previews k)) verb)
        (is (pos? (:ports @held)) (str verb ": its port is given back"))))))

(deftest a-session-that-ended-has-no-preview-until-its-next-up
  (with-a-turn {}
    (fn [verb! held _]
      (verb! lifecycle/down!)
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"is down\. Bring it up first: nido session:up :project" (pv/url "brian" "feat")))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"is down" (pv/ensure! "brian" "feat")))
      (is (nil? (pv/refresh! "brian" "feat")) "a turn's end says nothing of it")
      (is (empty? (:argv @held)))
      (is (= :ran (pv/unless-destroyed "brian" "feat" (constantly :ran))) "its worktree is still worked in")
      (verb! lifecycle/up!)
      (is (string? (pv/url "brian" "feat")) "an up allows it again")
      (is (= 1 (count (:argv @held))))
      (verb! lifecycle/destroy!)
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"has no worktree" (pv/url "brian" "feat")))
      (is (nil? (pv/unless-destroyed "brian" "feat" #(throw (ex-info "jj ran" {})))) "and no jj runs in it")
      (is (not (fs/exists? (#'pv/held-file ["brian" "feat"]))) "nothing is left of it"))))

(deftest a-refresh-that-starts-nothing-is-silent-only-of-a-session-that-is-down
  ;; round 13, 15 and 16
  (let [s (str "s-" (random-uuid)) up? (atom false) entry (atom {:instance-id "x" :boot-verb "v"})]
    (with-redefs [pv/code-dir (constantly (System/getProperty "java.io.tmpdir"))
                  lifecycle/session-coords (constantly {:wt-path "/wt" :instance-id "x"})
                  state/read-registry (fn [] {"/wt" @entry})
                  lifecycle/runtime-of (fn [n opts] (is (= [s {:project "p"}] [n opts])) (when @up? {:instance-id "x"}))]
      (pv/hold! "p" s :down)
      (is (nil? (pv/refresh! "p" s)) "down: nobody looks at it")
      (reset! up? true)
      (is (nil? (pv/refresh! "p" s)) "coming up again: it is being brought up already")
      (reset! entry {:instance-id "x" :container "c"})
      (is (thrown-with-msg? clojure.lang.ExceptionInfo (re-pattern (str "nido session:up :project p " s "$")) (pv/refresh! "p" s))
          "a session that still runs is told why, with a command that works")
      (pv/allow! "p" s))))

(deftest a-worktree-is-not-touched-once-its-destroy-has-begun
  (let [s (str "s-" (random-uuid))]
    (with-redefs [pv/code-dir (constantly (System/getProperty "java.io.tmpdir"))]
      (is (= :ran (pv/unless-destroyed "p" s (constantly :ran))) "of one never up")
      (pv/hold! "p" s :destroy)
      (is (nil? (pv/unless-destroyed "p" s (constantly :ran))))
      (pv/allow! "p" s))))

(deftest a-down-finds-the-preview-whose-start-came-first
  ;; the start holds the session's standing until its container is made and recorded
  (let [s (str "s-" (random-uuid)) held (atom {:ended [] :argv []}) starting (promise) go (promise)]
    (with-listener
      (fn [port]
        (in-a-container port held
          (fn []
            (swap! held assoc :on-start (fn [] (deliver starting true) (deref go 5000 nil)))
            (let [start (future (pv/refresh! "p" s))
                  _     (deref starting 5000 nil)
                  down  (future (pv/hold! "p" s :down) (fs/exists? (#'pv/pid-file ["p" s])))]
              (is (= :waits (deref down 300 :waits)))
              (deliver go true)
              (is (true? (deref down 5000 nil)) "once it may go on, the record is there to end it by")
              (deref start 5000 nil)
              (pv/stop! "p" s)
              (is (= ["nido-ctr-9"] (:ended @held)))
              (pv/allow! "p" s))))))))

(deftest a-down-that-could-not-end-its-chats-or-preview-still-stops-the-container-and-says-so
  (doseq [run [lifecycle/down! lifecycle/destroy! lifecycle/reset!]]
    (test-lifecycle/with-session {}
      (fn [wt {:keys [down destroy up]}]
        (with-redefs-fn {#'csession/end-chats! (fn [& _] {:gone 0 :why "the runtime did not say which chats"})
                         #'pv/stop!            (fn [& _] (throw (ex-info "The preview's container could not be stopped: no answer" {})))
                         #'pv/code-dir         (constantly wt)
                         #'lifecycle/refuse-not-owned! (constantly nil)
                         #'lifecycle/keep-uncommitted-work! (constantly nil)
                         #'lifecycle/remove-git-worktree! (fn [_ wt & _] (fs/delete-tree wt))}
          (fn []
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"(?s)did not say which chats.*could not be stopped"
                                  (run "feat" {:project "brian"})))
            (is (= [1 (if (= run lifecycle/destroy!) 1 0)] [(count @down) (count @destroy)])
                "the session's own container is ended all the same, a destroy's before its worktree is looked at")
            (is (= (if (= run lifecycle/reset!) 1 0) (count @up)) "and a reset brings it up again")))))))

;; ── a start given up ─────────────────────────────────────────────────────────

(deftest a-start-given-up-that-could-not-be-ended-is-tried-again
  (let [s (str "s-" (random-uuid)) k ["p" s] held (atom {:ended [] :argv []}) answers? (atom false)]
    (in-a-container 1 held
      (fn []
        (with-redefs [pv/start-timeout-ms 200
                      pv/used! (constantly nil)
                      enclosure/end! (fn [_ id] (if @answers?
                                                  (do (swap! held update :ended conj id) {:ended true})
                                                  {:ended false :why "the core did not answer"}))]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"(?s)did not start in time.*the core did not answer" (pv/refresh! "p" s)))
          (is (= "nido-ctr-9" (:enclosure (read-string (slurp (#'pv/pid-file k))))) "the record stays")
          (#'pv/reap-idle! (System/currentTimeMillis))
          (is (fs/exists? (#'pv/pid-file k)) "while nothing answers")
          (reset! answers? true)
          (#'pv/reap-idle! (System/currentTimeMillis))
          (is (= ["nido-ctr-9"] (:ended @held)) "the next pass ends it")
          (let [{:keys [status why]} (pv/standing "p" s)]
            (is (= :failed status) "which starts nothing that failed again")
            (is (re-find #"did not start in time" (str why)) "and still says why"))
          (is (not (fs/exists? (#'pv/pid-file k)))))))))

(deftest a-stop-that-could-not-end-its-preview-is-tried-again-at-the-next-pass
  ;; [a-preview-ends]: a chat's reset stops its preview while its session goes on.
  (with-listener
    (fn [port]
      (doseq [replaced? [false true]]
        (let [s (str "s-" (random-uuid)) k ["p" s] held (atom {:ended [] :argv []}) answers? (atom false)]
          (in-a-container port held
            (fn []
              (with-redefs [enclosure/end! (fn [_ id] (if @answers?
                                                        (do (swap! held update :ended conj id) {:ended true})
                                                        {:ended false :why "the core did not answer"}))]
                (pv/refresh! "p" s)
                (when replaced? (swap! @#'pv/previews dissoc k))
                (is (thrown-with-msg? Exception #"the core did not answer" (pv/stop! "p" s)))
                (reset! answers? true)
                (testing "a page opened meanwhile has one of its own, never the one being ended"
                  (reset! held {:ended [] :argv []})
                  (is (true? (pv/ensure! "p" s)))
                  (is (= ["nido-ctr-9"] (:ended @held)))
                  (#'pv/reap-idle! (System/currentTimeMillis))
                  (is (= 1 (count (:ended @held))) "which stays"))
                (reset! answers? false)
                (when replaced? (swap! @#'pv/previews dissoc k))
                (is (thrown? Exception (pv/stop! "p" s)))
                (reset! answers? true)
                (reset! held {:ended [] :argv []})
                (#'pv/reap-idle! (System/currentTimeMillis))
                (is (= ["nido-ctr-9"] (:ended @held)))
                (is (not (fs/exists? (#'pv/pid-file k))))))))))))

(deftest a-preview-the-core-refused-says-why
  (let [s (str "s-" (random-uuid)) held (atom {:ended ["nido-ctr-9"] :argv []}) log (str (fs/create-temp-file))]
    (spit log "container name is taken\n")
    (in-a-container 1 held
      (fn []
        (with-redefs [launch/start-owned! (fn [& _] {:started true :pid 999999999 :start-log log})]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"exited while starting: container name is taken" (pv/refresh! "p" s))))))))

(deftest a-preview-is-admitted-before-it-starts-and-says-when-it-waits
  (with-listener
    (fn [port]
      (let [s (str "s-" (random-uuid)) k ["p" s] wait (#'pv/wait-file k) up? (atom false)
            held (atom {:ended [] :argv [] :on-start #(spit wait "")})]
        (with-redefs [pv/wait-told-ms 100 pv/listening? (fn [_] @up?)]
          (in-a-container port held
            (fn []
              (let [e (try (pv/ensure! "p" s) nil (catch clojure.lang.ExceptionInfo e e))]
                (is (pv/waiting? e))
                (is (re-find #"waits for memory" (ex-message e)) "whoever asked is told"))
              (let [argv (first (:argv @held)) after #(second (drop-while (complement #{%}) argv))]
                (is (= ":preview" (after ":kind")) "it runs under a lease of its kind")
                (is (= ":person" (after ":class")))
                (is (= "true" (after ":endless")) "which says that no start's wait ends it")
                (is (some #{(str "NIDO_ADMISSION_WAIT_FILE=" wait)} argv)))
              (is (empty? (:ended @held)) "and it goes on waiting")
              (is (pv/waiting? (try (pv/ensure! "p" s) nil (catch clojure.lang.ExceptionInfo e e))))
              (is (= 1 (count (:argv @held))) "asked for again, it is the one that waits")
              (is (= {:status :waiting} (pv/standing "p" s)))
              (fs/delete-if-exists wait)
              (is (= {:status :starting} (pv/standing "p" s)))
              (reset! up? true)
              (is (= {:status :serving} (pv/standing "p" s)) "admitted, it starts by itself")
              (is (false? (pv/ensure! "p" s)))
              (testing "stopped, it waits no more"
                (reset! up? false)
                (spit wait "")
                (pv/stop! "p" s)
                (is (= ["nido-ctr-9"] (:ended @held)))
                (is (not (fs/exists? wait)))
                (is (= {:status :stopped} (pv/standing "p" s)))))))))))

(deftest how-a-preview-stands-is-its-newest-starts-whatever-an-older-one-does
  ;; the orderings a page was once told wrongly in: a start that waited and then died, and a newer start
  ;; that waits while the older one's wait still ends
  (let [s (str "s-" (random-uuid)) k ["p" s] wait (#'pv/wait-file k) up? (atom false) log (str (fs/create-temp-file)) n (atom 0)
        held (atom {:ended [] :argv [] :on-start #(spit wait "")})
        waits! (fn [f] (is (pv/waiting? (try (f "p" s) nil (catch clojure.lang.ExceptionInfo e e)))))]
    (with-redefs [pv/wait-told-ms 100 pv/listening? (fn [_] @up?)]
      (in-a-container 1 held
        (fn []
          (with-redefs [enclosure/make (fn [owner class _] {:id (str "nido-ctr-" (swap! n inc)) :class class :owner owner})
                        launch/start-owned! (fn [& _] (spit wait "") {:started true :pid 999999999 :start-log log})]
            (is (= {:status :stopped} (pv/standing "p" s)))
            (waits! pv/ensure!)
            (testing "refreshed while it waits, the newer start is the one that is said"
              (waits! pv/refresh!)
              (is (= ["nido-ctr-1"] (:ended @held)))
              (is (= {:status :waiting} (pv/standing "p" s))))
            (testing "one that waited and then exited has failed, with what it said"
              (spit log "Unable to resolve symbol: rail\n")
              (swap! held update :ended conj "nido-ctr-2")
              (is (= {:status :failed :why "The preview exited while starting: Unable to resolve symbol: rail"} (pv/standing "p" s))))
            (testing "until the next start"
              (waits! pv/refresh!)
              (is (= {:status :waiting} (pv/standing "p" s)))
              (reset! up? true)
              (is (= {:status :serving} (pv/standing "p" s))))
            (testing "one that came up after it waited and ended later is stopped, as any other"
              (fs/delete-if-exists wait)
              (#'pv/reap-idle! (System/currentTimeMillis))
              (reset! up? false)
              (swap! held update :ended conj (str "nido-ctr-" @n))
              (is (= {:status :stopped} (pv/standing "p" s))))
            (testing "one admitted after it waited that never answers did not start"
              (waits! pv/refresh!)
              (let [now (System/currentTimeMillis)]
                (#'pv/reap-idle! (+ now (* 10 60000)))
                (is (= {:status :waiting} (pv/standing "p" s)) "however long it waits")
                (fs/delete-if-exists wait)
                (#'pv/reap-idle! (+ now (* 11 60000)))
                (is (= {:status :starting} (pv/standing "p" s)) "counted from when it was found admitted")
                (#'pv/reap-idle! (+ now (* 12 60000)))
                (is (= {:status :failed :why "The preview did not start in time"} (pv/standing "p" s)))
                (is (= (str "nido-ctr-" @n) (last (:ended @held))) "and none of it is left")))
            (pv/stop! "p" s)
            (reset! up? false)
            (is (= {:status :stopped} (pv/standing "p" s)) "stopped is not failed")
            (testing "a start that fails at once says why; one of a session that has ended was none"
              (with-redefs [launch/start-owned! (fn [& _] {:started false :because "no room"})]
                (is (thrown? Exception (pv/ensure! "p" s))))
              (is (= {:status :failed :why "The preview could not be started: no room"} (pv/standing "p" s)))
              (pv/hold! "p" s :down)
              (is (thrown? Exception (pv/ensure! "p" s)))
              (is (= :ended (:status (pv/standing "p" s))))
              (is (= {:status :ended :why (str "No preview starts: session p/" s " is down.") :run (str "session:up :project p " s)}
                     (pv/standing "p" s)))
              (pv/allow! "p" s))))))))
