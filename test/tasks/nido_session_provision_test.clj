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
