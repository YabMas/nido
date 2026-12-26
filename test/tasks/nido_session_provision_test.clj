(ns tasks.nido-session-provision-test
  (:require [clojure.test :refer [deftest is]]
            [nido.coordinator.record.workstream]
            [nido.session.lifecycle :as lifecycle]
            [tasks.nido-session-provision :as provision]))

(defn- up-keys
  "The runtime key each `args` brought its session up under, with the core answering which
   workstream holds a session by `held`."
  [held & args]
  (let [seen (atom [])]
    (with-redefs [lifecycle/up!          (fn [s o] (swap! seen conj [s (:runtime-key o)]))
                  lifecycle/session-coords (fn [_ _] {:wt-path "/wt"})
                  provision/writable-dirs (fn [_ _] nil)
                  provision/result!       (fn [_ _] nil)
                  nido.coordinator.record.workstream/of-session held]
      (doseq [a args] (apply provision/provision a)))
    @seen))

;; 2026-12-01: a turn's agent re-provisioned its own down session by hand. It came up under its own
;; name on brian's shared cluster, though its workstream's runtime was isolated for the branch's
;; migrations, and the migration guard refused it (failure 20261201T102307434-446d3dcc).
(deftest a-held-session-provisioned-by-hand-comes-up-on-its-workstreams-runtime
  (is (= [["held" "ws-7"] ["loose" nil]]
         (up-keys (fn [p s] (when (= [:brian "held"] [p s]) "ws-7"))
                  [":project" "brian" ":want" "up" "held"]
                  [":project" "brian" ":want" "up" "loose"]))))

(deftest the-key-the-core-names-wins-and-an-unreachable-core-changes-nothing
  (is (= [["s" "ws-9"]]
         (up-keys (fn [_ _] (throw (ex-info "not asked" {})))
                  [":project" "brian" ":want" "up" "s" ":runtime-key" "ws-9"])))
  (is (= [["s" nil]]
         (up-keys (fn [_ _] (throw (ex-info "the core daemon is not running" {:core :unreachable})))
                  [":project" "brian" ":want" "up" "s"]))))

(deftest a-start-the-core-makes-for-a-unit-is-kept-as-the-units-not-a-persons
  ;; A failed start keeps the caller's :origin (`lifecycle/keeping-failure`); the core's start of a
  ;; unit's session names the unit, so its failure is never filed as a person's.
  (let [origins (atom [])]
    (with-redefs [lifecycle/up!            (fn [_ o] (swap! origins conj (:origin o)))
                  lifecycle/session-coords (fn [_ _] {:wt-path "/wt"})
                  provision/writable-dirs  (fn [_ _] nil)
                  provision/result!        (fn [_ _] nil)
                  nido.coordinator.record.workstream/of-session (fn [_ _] nil)]
      (provision/provision ":project" "brian" ":want" "up" "s" ":for-ws" "brian/ws-1" ":for-unit" "u1")
      (provision/provision ":project" "brian" ":want" "up" "s"))
    (is (= [{:kind :unit :ws "brian/ws-1" :unit "u1"} nil] @origins)
        "the core's start carries its unit; one made by hand carries none, and is kept as a person's")))

(deftest a-provision-enters-admission-where-its-start-asks-for-it
  ;; The session's start asks for admission once it holds the session's lock and has what another
  ;; start's admission may hold back [no-hold-and-wait]; one that finds the session up asks for none.
  (let [entered (atom [])
        run     (fn [asks? & args]
                  (reset! entered [])
                  (with-redefs [lifecycle/up!            (fn [_ _]
                                                           (is (empty? @entered) "nothing entered before the start asks")
                                                           (when asks? (force lifecycle/*admit*)))
                                nido.platform.admission/enter! (fn [kind opts] (swap! entered conj [kind (:class opts)]) :admitted)
                                lifecycle/session-coords (fn [_ _] {:wt-path "/wt"})
                                provision/writable-dirs  (fn [_ _] nil)
                                provision/result!        (fn [_ _] nil)
                                nido.coordinator.record.workstream/of-session (fn [_ _] nil)]
                    (apply provision/provision args))
                  @entered)]
    (is (= [[:session-start :unit]]
           (run true ":project" "brian" ":want" "up" "s" ":for-ws" "brian/ws-1" ":for-unit" "u1")))
    (is (= [] (run false ":project" "brian" ":want" "up" "s")))))

(deftest a-stop-goes-to-the-workstreams-runtime-only-where-the-registry-holds-no-entry
  ;; With its entry gone — a down made while the core was away removed it — a session read by its own
  ;; name alone is on a runtime the core holds no Session of, so its workstream's never went down.
  (let [stopped (fn [entry-key & args]
                  (let [seen (atom nil) answered (atom nil)]
                    (with-redefs [lifecycle/session-coords (fn [_ o] (let [k (or (:runtime-key o) entry-key "s")]
                                                                       {:on (when entry-key (str "brian--" entry-key))
                                                                        :instance-id (str "brian--" k)}))
                                  lifecycle/down!    (fn [_ o] (reset! seen (:runtime-key o)))
                                  provision/result!  (fn [m _] (reset! answered m))]
                      (apply provision/provision ":project" "brian" ":want" "stopped" "s" args))
                    [@seen (:session @answered)]))]
    (is (= ["ws-9" "session:brian/brian--ws-9"] (stopped nil ":runtime-key" "ws-9")))
    (is (= [nil "session:brian/brian--ws-2"] (stopped "ws-2" ":runtime-key" "ws-9"))
        "the runtime its entry names is the one it runs on, whatever the caller says")
    (is (= [nil "session:brian/brian--s"] (stopped nil)))))
