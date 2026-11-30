(ns nido.coordinator.source.queue-test
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is]]
   [malli.core :as m]
   [nido.platform.core :as core]
   [nido.coordinator.source.drain :as drain-source]
   [nido.coordinator.source.improvement :as improvement-source]
   [nido.coordinator.source.notion :as notion-source]
   [nido.coordinator.source.queue :as queue]
   [nido.coordinator.source.registry :as sources]
   [nido.coordinator.source.slack :as slack-source]
   [nido.coordinator.source.slack-events :as slack-events-source]
   [nido.coordinator.source.start-failures :as start-failures-source]
   [nido.coordinator.source.sweep :as sweep-source]
   [nido.coordinator.record.state :as cstate]
   [nido.notion.client :as notion]
   [nido.platform.io :as io]
   [nido.slack.client :as slack]))

(deftest drain-claims-and-retire-removes
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (cstate/ensure-dirs!)
        (let [f1 (str (fs/path (cstate/queue-dir) "a.edn"))
              f2 (str (fs/path (cstate/queue-dir) "b.edn"))]
          (io/write-edn! f1 {:target {:project :brian :trigger :x} :payload {:url "1"}})
          (io/write-edn! f2 {:target {:project :brian :trigger :x} :payload {:url "2"}})
          (let [envelopes (queue/drain!)]
            (is (= 2 (count envelopes)))
            (is (every? #(= :brian (-> % :target :project)) envelopes))
            (is (not (fs/exists? f1)) "claimed, so no longer pending")
            (is (empty? (queue/drain!)) "a claimed envelope is not claimed twice")
            (is (= 2 (count (queue/claimed))) "until retired it is still claimed")
            (run! queue/retire! envelopes)
            (is (empty? (queue/claimed))))))
      (finally (fs/delete-tree tmp)))))

(deftest an-envelope-left-claimed-is-dispatched-again-after-a-restart
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (cstate/ensure-dirs!)
        (queue/enqueue-keyed! "k-1" {:target {:project :brian :trigger :x} :payload {:id "1"}})
        (is (= 1 (count (queue/drain!))))
        ;; the host stops here, before dispatch returned
        (let [[env & more] (queue/claimed)]
          (is (nil? more))
          (is (= "k-1" (:id env)) "a keyed direct-target envelope's identity is its key")
          (is (= {:already-queued "k-1"} (queue/enqueue-keyed! "k-1" env)) "its key still taken")
          (queue/retire! env)
          (is (empty? (queue/claimed)))
          (is (= {:already-queued "k-1"} (queue/enqueue-keyed! "k-1" env)) "and taken once retired")))
      (finally (fs/delete-tree tmp)))))

(deftest drain-empty-queue
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (cstate/ensure-dirs!)
        (is (= [] (queue/drain!))))
      (finally (fs/delete-tree tmp)))))

(deftest drain-skips-and-quarantines-malformed-files
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (cstate/ensure-dirs!)
        (let [good (str (fs/path (cstate/queue-dir) "good.edn"))
              bad  (str (fs/path (cstate/queue-dir) "bad.edn"))]
          (io/write-edn! good {:target {:project :p :trigger :t} :payload {}})
          (io/write-text! bad "not-edn-at-all{{{")
          (let [envelopes (queue/drain!)]
            (is (= 1 (count envelopes)))
            (is (not (fs/exists? good)))
            (is (fs/exists? (str (fs/path (queue/quarantine-dir) "bad.edn.malformed")))
                "bad file kept in the quarantine for inspection"))))
      (finally (fs/delete-tree tmp)))))

(deftest enqueue!-writes-an-envelope-file
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (cstate/ensure-dirs!)
        (queue/enqueue! {:target {:project :brian :trigger :x} :payload {:url "1"}})
        (is (= 1 (count (fs/list-dir (cstate/queue-dir))))))
      (finally (fs/delete-tree tmp)))))

(defn- with-tmp-nido [f]
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (cstate/ensure-dirs!)
        (f))
      (finally (fs/delete-tree tmp)))))

(deftest enqueue-sets-received-at
  (with-tmp-nido
    (fn []
      (let [path (queue/enqueue! {:target {:project :p :trigger :t} :payload {}})
            env  (io/read-edn path)]
        (is (string? (:received-at env))
            ":received-at should be set as an ISO timestamp")))))

(deftest enqueue-defaults-priority-to-zero
  (with-tmp-nido
    (fn []
      (let [path (queue/enqueue! {:target {:project :p :trigger :t} :payload {}})
            env  (io/read-edn path)]
        (is (= 0 (:priority env))
            ":priority should default to 0 when not provided")))))

(deftest enqueue-preserves-explicit-priority
  (with-tmp-nido
    (fn []
      (let [path (queue/enqueue! {:target {:project :p :trigger :t}
                                   :payload {} :priority 42})
            env  (io/read-edn path)]
        (is (= 42 (:priority env)))))))

(deftest a-keyed-envelope-is-queued-once-and-its-key-outlives-the-drain
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (cstate/ensure-dirs!)
        (let [env {:target {:project :brian :trigger :x} :payload {:id "1"}}]
          (is (:queued (queue/enqueue-keyed! "k-1" env)))
          (is (= {:already-queued "k-1"} (queue/enqueue-keyed! "k-1" env))
              "taken while it waits")
          (let [drained (queue/drain!)]
            (is (= 1 (count drained)))
            (is (= {:id "1"} (:payload (first drained))))
            (run! queue/retire! drained))
          (is (= {:already-queued "k-1"} (queue/enqueue-keyed! "k-1" env))
              "and still taken once retired")
          (is (empty? (queue/drain!)))
          (is (:queued (queue/enqueue-keyed! "k-2" env)) "another key is its own")))
      (finally (fs/delete-tree tmp)))))

(deftest a-key-must-be-a-plain-file-name
  (is (thrown? clojure.lang.ExceptionInfo
               (queue/enqueue-keyed! "../escape" {:target {:project :brian :trigger :x} :payload {}}))))

(deftest envelopes-are-claimed-in-the-order-they-were-admitted
  ;; A key is an identity, not a time: "b" admitted before "a" is claimed before it, so a source's
  ;; earlier change is dispatched before its later one whatever their keys hash to.
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (cstate/ensure-dirs!)
        (is (= :delivered (queue/admit! "b" {:broadcast {:n 1}})))
        (is (= :delivered (queue/admit! "a" {:broadcast {:n 2}})))
        (queue/enqueue! {:broadcast {:n 3}})
        (is (= [1 2 3] (mapv #(-> % :broadcast :n) (queue/drain!))))
        (is (= [1 2 3] (mapv #(-> % :broadcast :n) (queue/claimed))) "and left claimed, the same"))
      (finally (fs/delete-tree tmp)))))

(deftest a-thrown-dispatch-is-counted-beside-its-claim-until-it-retires
  ;; [refused-dispatch-shown]: intake status lists how often a claimed envelope's dispatch threw,
  ;; the last refusal and when — read from the queue alone — and a retired one is listed no more.
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (cstate/ensure-dirs!)
        (queue/enqueue-keyed! "k-1" {:target {:project :brian :trigger :x} :payload {:id "1"}})
        (queue/drain!)
        (let [[env] (queue/claimed)]
          (is (empty? (queue/refused)) "nothing threw yet")
          (queue/dispatch-threw! env "unit already retracted")
          (queue/dispatch-threw! env "unit still retracted")
          (let [[r & more] (queue/refused)]
            (is (nil? more))
            (is (= "k-1" (-> r :envelope :id)))
            (is (= 2 (:count r)) "counted once per thrown dispatch")
            (is (= "unit still retracted" (:refusal r)) "the last refusal")
            (is (string? (:at r))))
          (queue/retire! env)
          (is (empty? (queue/refused)) "dropped with the claim")))
      (finally (fs/delete-tree tmp)))))

(deftest an-envelope-queued-before-identities-is-read-back-with-a-stable-one
  ;; [fire-key-from-event]: envelopes the previous revision wrote carry no :id. Read back — when
  ;; drained, when taken back claimed, when listed refused — each has one from what the queue
  ;; holds of it, the same every time, so a replay of it is keyed as its first dispatch was.
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (cstate/ensure-dirs!)
        (fs/create-dirs (cstate/queue-dir))
        (io/write-edn! (str (fs/path (cstate/queue-dir) "0123456789abcdef.edn"))
                       {:broadcast {:type :notion-view :source-config {:type :notion-view :project :brian}
                                    :payload {:id "BR-1"}}})
        (io/write-edn! (str (fs/path (cstate/queue-dir) "keyed-apply-7.edn"))
                       {:target {:project :brian :trigger :apply} :payload {}})
        (io/write-edn! (str (fs/path (cstate/queue-dir) "5f0c-uuid.edn"))
                       {:target {:project :brian :trigger :t} :payload {}})
        (let [drained (queue/drain!)
              ids     (set (map :id drained))]
          (is (= #{"0123456789abcdef" "apply-7" "5f0c-uuid"} ids))
          (is (= ids (set (map :id (queue/claimed)))) "the same identity when taken back")
          (queue/dispatch-threw! (first (queue/claimed)) "refused")
          (is (= (:id (first (queue/claimed))) (-> (queue/refused) first :envelope :id))
              "and when listed refused")))
      (finally (fs/delete-tree tmp)))))

(def ^:private pre-upgrade-payloads
  "One payload of each shape the previous revision broadcast into the queue, as its sources built
   them: untagged by :kind, the drain's discriminator its :what, a proposal's own kind its :kind."
  {:drain             [{:adapter :drain :id "w/start/3" :project "brian" :drain "w" :what :start-slice :plan 3}
                       {:adapter :drain :id "w/census-failed/0" :project "brian" :drain "w"
                        :what :census-failed :cause :unreadable :detail "no counter"}]
   :improvement       [{:adapter :improvement :id "ws-1/2.0" :title "improve: x" :ws-id "ws-1"
                        :analysis-seq 2 :observation 0 :address "ws-1/2.0" :summary "x" :fix "y"
                        :kind "loop" :reviewed "abc"}]
   :improvement-sweep [{:leg "plan" :adapter :improvement :id "plan/2026-11-30" :title "plan"
                        :date "2026-11-30" :owed "2"}
                       {:leg "claim" :adapter :improvement :id "p/1/0" :title "improve: s"
                        :statement "s" :addresses "a,b" :plan-ws "p" :plan-seq 1 :claim 0 :covers "2"}]
   :session-failure   [{:adapter start-failures-source/adapter :id "c@f1" :title "recover" :cause "c"
                        :project "brian" :session "s" :message "m" :failures "f1" :count "1"}]
   :slack-channel     [(slack/normalise-message "C1" {:ts "1.2" :text "hi" :user "U1"} "https://x")]
   :slack-events      [(assoc (slack/normalise-thread "C1" [{:ts "1.2" :text "hi" :user "U1"}] "1.2" "https://x")
                              :once-per-ref? true)]
   :notion-view       [(notion/normalise-page {:id "p1" :url "https://n/p1" :created_time "2026-11-01T00:00:00Z"
                                               :last_edited_time "2026-11-02T00:00:00Z"
                                               :properties {"Name" {:type "title" :title [{:plain_text "T"}]}}})]})

(deftest a-broadcast-queued-before-the-upgrade-is-read-back-as-its-event
  ;; [event-parsed-once], [dispatch-at-least-once]: a broadcast the previous revision queued never
  ;; passed deliver!. Read back, its payload is the variant its source's Event union now gives the
  ;; same change, so the consumers — which read :kind and never coerce — can dispatch it.
  (run! #(%) [drain-source/register! improvement-source/register! notion-source/register!
              slack-source/register! slack-events-source/register! start-failures-source/register!
              sweep-source/register!])
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (cstate/ensure-dirs!)
        (fs/create-dirs (cstate/queue-dir))
        (doseq [[type ps] pre-upgrade-payloads
                [i p]     (map-indexed vector ps)]
          (io/write-edn! (str (fs/path (cstate/queue-dir) (str (name type) "-" i ".edn")))
                         {:broadcast {:type type :source-config {:type type :project :brian} :payload p}}))
        (let [drained (queue/drain!)]
          (is (= (count (mapcat val pre-upgrade-payloads)) (count drained)))
          (doseq [{{:keys [type payload]} :broadcast :as env} drained]
            (is (m/validate (:events (sources/lookup type)) payload)
                (str (:id env) " reads back as its event: " (pr-str payload))))
          (is (= #{"start-slice" "census-failed"}
                 (set (keep #(when (= :drain (-> % :broadcast :type)) (-> % :broadcast :payload :kind)) drained))))
          (is (= "loop" (some #(when (= :improvement (-> % :broadcast :type)) (-> % :broadcast :payload :proposal-kind)) drained))
              "a proposal's own kind is kept as :proposal-kind")))
      (finally (fs/delete-tree tmp)))))
