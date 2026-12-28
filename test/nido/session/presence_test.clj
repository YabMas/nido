(ns nido.session.presence-test
  "A session's verbs and the core's record of who is up: brought up, stopped beside another and
   stopped last, through the port to a core, under the name its workstream lists it by."
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [nido.boot.jobs :as jobs]
   [nido.coordinator.record.workstream :as workstream]
   [nido.coordinator.work :as work]
   [nido.core.client :as client]
   [nido.core.reconcile :as reconcile]
   [nido.core.replica :as replica]
   [nido.platform.lock :as lock]
   [nido.platform.process :as proc]
   [nido.session.casualties :as casualties]
   [nido.session.container :as csession]
   [nido.session.lifecycle :as lifecycle]
   [nido.session.service-job :as service-job]
   [nido.session.state :as state]
   [nido.test.lifecycle :refer [with-session]]
   [nido.test.units :as units]))

(def ^:private commit-down! service-job/commit-down!)

(defn- with-two
  "Call `(f ws-id)` with sessions `feat` and `other` of one workstream up on its runtime, through the
   port to a core, each in a container named otherwise."
  [f]
  (let [running (atom #{})
        n       #(str "nido-t-brian-" (:session %))]
    (with-session {:up (fn [ctx] (swap! running conj (n ctx)) {:container (n ctx)})}
      (fn [feat _]
        (let [wt #(str (fs/path (fs/parent feat) %))
              id (:id (workstream/create! :brian {:external-refs []}))]
          (fs/create-dirs (wt "other"))
          (units/open-unit! :brian id "u1" {:session "feat"})
          (units/open-unit! :brian id "u2" {:session "other"})
          (binding [service-job/*port* (jobs/port)]
            (with-redefs [lifecycle/worktree-path  (fn [_ _ s] (wt s))
                          lifecycle/worktrees-dir  (fn [& _] (str (fs/parent feat)))
                          service-job/commit-down! commit-down!
                          csession/runs?           (fn [_ _ c] (contains? @running c))
                          csession/down!           (fn [_ ctx] (swap! running disj (n ctx)) {:container (n ctx) :did :stopped})]
              (doseq [s ["feat" "other"]] (lifecycle/up! s {:project "brian" :runtime-key id :wait true}))
              (f id))))))))

(defn- up [] (work/live-session-names :brian))

(deftest a-session-is-up-in-the-log-under-the-name-its-workstream-lists
  (with-two
    (fn [id]
      (is (= #{"feat" "other"} (set (map :name (workstream/sessions :brian id)))))
      (is (= #{"feat" "other"} (up)) "with no heartbeat looked at yet, and by no container's or runtime's name")
      (workstream/close! :brian id :done)
      (is (= [#{"feat" "other"}] (map (comp set :sessions) (work/winding-down :brian (up))))
          "so its finished workstream winds down"))))

(deftest a-stop-is-down-at-once-and-the-other-on-its-runtime-stays-up
  (with-two
    (fn [id]
      (lifecycle/down! "feat" {:project "brian"})
      (is (= #{"other"} (up)))
      (is (nil? (:down-at (client/value! (client/state (client/session-key "brian" (state/keyed-id "brian" id))) :state)))
          "no down of the Session, whose chat is the other's too")
      (lifecycle/down! "other" {:project "brian"})
      (is (= #{} (up)))
      (is (some? (:down-at (client/value! (client/state (client/session-key "brian" (state/keyed-id "brian" id))) :state))))
      (testing "a down made with no entry left names when it looked, and leaves nothing behind"
        (let [said (atom nil)]
          (with-redefs [service-job/commit-down! (fn [_ _ _ stopped] (reset! said stopped) {:answer :committed})]
            (lifecycle/down! "other" {:project "brian"}))
          (is (= "other" (:name @said)))
          (is (nil? (:registered-at @said)))
          (is (some? (java.time.Instant/parse (:looked-at @said))))))
      (testing "a restart comes back up, and is up as it answers"
        (lifecycle/up! "feat" {:project "brian" :runtime-key id :wait true})
        (lifecycle/restart! "feat" {:project "brian"})
        (is (= #{"feat"} (up)))))))

(deftest a-workstream-that-takes-a-running-session-leaves-it-and-its-chat-where-they-run
  ;; [a-session-moves-runtimes-only-over-a-down]: a person activates the workstream from the chat
  ;; they run in the session, and the core then brings that session up for its unit.
  (with-session {:up (fn [_] {:container "c"})}
    (fn [wt _]
      (let [own      "brian--feat"
            ws       (:id (workstream/create! :brian {:external-refs []}))
            key-of   #(client/session-key "brian" %)
            st       #(client/value! (client/state (key-of %)) :state)
            entry    #(get (state/read-registry) wt)
            for-ws   {:project "brian" :runtime-key ws :wait true}
            ;; what the reaper ends: the chat Enclosures opened before a down of their Session
            reaped   #(set (#'reconcile/downed-chat-enclosures
                            (into {} (for [i [own (state/keyed-id "brian" ws)]] [(key-of i) (st i)]))))]
        (binding [service-job/*port* (jobs/port)]
          (with-redefs [service-job/commit-down! commit-down!
                        csession/runs?           (constantly true)]
            (lifecycle/up! "feat" {:project "brian" :wait true})
            (let [chat (service-job/chat-enclosure "brian" own)]
              (units/open-unit! :brian ws "feat" {:session "feat"})
              (lifecycle/up! "feat" for-ws)
              (is (= [own "feat"] ((juxt :instance-id :runtime-key) (entry))))
              (is (= own (:instance-id (lifecycle/runtime-of "feat" {:project "brian"})))
                  "the runtime the provision verb names to the core")
              (is (nil? (:down-at (st own))))
              (is (= #{} (reaped)) "the chat the person types in goes on")
              (is (= (:id chat) (:id (service-job/chat-enclosure "brian" own))) "and is the Session's still")
              (testing "a reboot stops it: the person is offered it, by a core that just started"
                (with-redefs [proc/host-boot (constantly {:id "B2" :began-at "2099-01-01T00:00:00Z"})
                              csession/runs? (constantly false)]
                  (is (= :held (:outcome (casualties/record! (map #(assoc % :host-boot "B1") (vals (state/read-registry)))))))
                  (is (nil? (:refused (client/command! (client/ws-key :brian ws) "lost/feat"
                                                       {:command :record-session-lost :unit "feat"}))))
                  (reset! @#'replica/copies {})
                  (is (= [["feat" wt]] (map (juxt :session :worktree) (:casualties (work/owed-revivals)))))
                  (testing "and brought up again before any down, it is on its runtime still"
                    (lifecycle/up! "feat" for-ws)
                    (is (= own (:instance-id (entry)))))))
              (testing "its next down is its own runtime's, and its next up the workstream's"
                (lifecycle/down! "feat" {:project "brian"})
                (is (some? (:down-at (st own))))
                (is (= #{(:id chat)} (reaped)) "a stop ends the chat, as any does")
                (lifecycle/up! "feat" for-ws)
                (is (= [(state/keyed-id "brian" ws) ws] ((juxt :instance-id :runtime-key) (entry))))))))))))

(deftest one-destroyed-is-down-and-the-other-stays-up
  (with-two
    (fn [_]
      (with-redefs [lifecycle/remove-worktree! (constantly nil)
                    csession/destroy!          (constantly {})]
        (lifecycle/destroy! "feat" {:project "brian" :force? true})
        (is (= #{"other"} (up)))
        (lifecycle/destroy! "other" {:project "brian" :force? true})
        (is (= #{} (up)))))))

(deftest a-stop-names-a-time-no-later-than-it-looked-who-else-is-up
  (let [looked (atom nil) said (atom nil)]
    (with-redefs-fn {#'lifecycle/others-up       (fn [_] (swap! looked #(or % (java.time.Instant/now))) (Thread/sleep 1100) [])
                     #'service-job/commit-down!  (fn [_ _ _ stopped] (reset! said stopped) {:answer :committed})}
      #(#'lifecycle/commit-down! {:project-name "brian" :instance-id "i" :wt-path "/wt" :name "feat"} :down))
    (is (not (.isAfter (java.time.Instant/parse (:looked-at @said)) @looked)))))

(deftest what-is-said-of-a-core-not-told-names-the-wait-that-ran-out
  (let [said (fn [left] (with-out-str
                          (with-redefs [lifecycle/presence-ms 1000]
                            (#'lifecycle/say-presence! {:name "feat"} "is up" (+ (System/currentTimeMillis) left)
                                                       (fn [] @(promise))))))]
    (is (re-find #"the core did not say within 1\.0s" (said 1000)))
    (is (re-find #"another verb on its runtime took 0\.[89]s of the 1\.0s" (said 150)))))

(deftest a-registration-names-the-boot-it-was-made-in
  (with-redefs [nido.platform.process/host-boot (constantly {:id "B1" :began-at "2020-01-01T00:00:00Z"})]
    (with-session {}
      (fn [wt _]
        (lifecycle/up! "feat" {:project "brian" :wait true})
        (is (= "B1" (:host-boot (get (state/read-registry) wt))))))))

(deftest a-lock-s-two-layers-are-waited-for-within-one-bound
  (let [given (atom nil) held (promise) ctx {:instance-id "i"}
        stop  (var-get #'lifecycle/with-runtime-stop)]
    (with-redefs [lock/with-lock* (fn [_ _ opts f] (reset! given (:wait-ms opts)) (f))]
      (let [hold (doto (Thread. #(stop ctx :down (fn [] (deliver held true) (Thread/sleep 600)))) (.start))]
        @held
        (stop ctx :up (constantly nil) {:wait-ms 1500})
        (.join hold)
        (is (< 0 @given 1100) "the file's lock is given what the process's own left")))))

(deftest every-change-is-told-under-a-key-of-its-own
  ;; the core answers a key it has committed with what it committed then, and takes nothing
  (let [told (atom [])
        says {:session "session:brian/i" :project :brian :instance-id "i" :name "feat"
              :registered-at "2026-12-26T10:00:00Z" :member {:worktree "/wt" :registered-at "2026-12-26T10:00:00Z"}}]
    (with-redefs [client/command! (fn [_ k c] (swap! told conj [(:command c) k]) {:events []})]
      (dotimes [_ 2]
        ((:up (jobs/port)) says)
        ((:stopped (jobs/port)) says)))
    (doseq [c [:record-session-member :record-session-stopped]
            :let [ks (keep (fn [[c' k]] (when (= c c') k)) @told)]]
      (is (= 2 (count ks) (count (set ks))) (pr-str c ks)))))

(deftest no-bring-up-fails-or-hangs-because-the-core-was-not-told
  (doseq [[why redefs] {"the core refuses the connection" {#'service-job/session-up! (fn [& _] {:answer :unreachable :cause "no core"})}
                        "the asking throws"               {#'service-job/session-up! (fn [& _] (throw (ex-info "broken" {})))}
                        "the core does not answer"        {#'service-job/session-up! (fn [& _] @(promise))}}]
    (testing why
      (with-session {}
        (fn [wt _]
          (with-redefs-fn (assoc redefs #'lifecycle/presence-ms 200)
            #(let [r (deref (future (lifecycle/up! "feat" {:project "brian" :wait true})) 10000 :hangs)]
               (is (not= :hangs r))
               (is (contains? (state/read-registry) wt) "it is up")))))))
  (testing "the runtime's lock and the core are waited for within one bound"
    (with-redefs [lifecycle/presence-ms 1500
                  service-job/session-up! (fn [& _] @(promise))]
      (let [go (promise) held (promise) ctx {:instance-id "i" :project-name "brian" :name "feat" :wt-path "/wt"}
            hold (doto (Thread. #(#'lifecycle/with-runtime-stop ctx :down (fn [] (deliver held true) (deref go 1000 nil)))) (.start))
            _ @held t0 (System/currentTimeMillis)]
        (with-redefs [state/member (constantly {:worktree "/wt"})] (#'lifecycle/commit-up! ctx))
        (is (< (- (System/currentTimeMillis) t0) 2200))
        (.join hold))))
  (testing "another verb holds its runtime's lock"
    (with-session {}
      (fn [wt _]
        (let [told (atom 0) held (promise) go (promise)
              ctx  {:instance-id (state/keyed-id "brian" "ws-1")}
              hold (doto (Thread. #(#'lifecycle/with-runtime-stop ctx :down (fn [] (deliver held true) @go))) (.start))]
          @held
          (with-redefs [lifecycle/presence-ms     200
                        service-job/session-up!   (fn [& _] (swap! told inc) {:answer :recorded})]
            (let [r (deref (future (lifecycle/up! "feat" {:project "brian" :runtime-key "ws-1" :wait true})) 10000 :hangs)]
              (is (not= :hangs r))
              (is (contains? (state/read-registry) wt))
              (is (= 0 @told) "and the core is left to hear its heartbeat")))
          (deliver go true) (.join hold))))))
