(ns nido.coordinator.lane.phase-test
  (:require
   [nido.test.old-records :as old-records]
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is use-fixtures]]
   [nido.platform.core :as core]
   [nido.coordinator.lane.phase :as lphase]
   [nido.coordinator.reading.board :as board]
   [nido.coordinator.record.entry :as entry]
   [nido.coordinator.record.phase :as phase]
   [nido.coordinator.record.standing :as standing]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.workstream :as ws]))

(use-fixtures :each old-records/writes-old-records)

(defn- with-tmp [f]
  (let [tmp (fs/create-temp-dir)]
    (try (with-redefs [core/nido-root (constantly (str tmp))]
           (cstate/ensure-dirs!) (f))
         (finally (fs/delete-tree tmp)))))

(def ^:private a-baseline
  {:format :baseline :strata [] :intent {:seq 1}
   :area "a" :bounded-by "b" :shape "s"
   :model {:elements [{:id "m" :sort :module :hides "h" :interface "i"}]
           :claims [{:id "c1" :about ["m"] :statement "st" :falsified-by "f" :evidence {:by :round}}]}
   :read ["src/a.clj"]})

(def ^:private a-phased-design
  {:format :design :strata [] :summary "s" :shape "sh"
   :model {:elements [{:id "m" :sort :module}]
           :claims [{:id "c" :about ["m"] :statement "st" :falsified-by "f" :evidence {:by :round}}]}
   :holds {"c" :on-completion}
   :standing {:relation :conforms} :intent {:seq 1}
   :baseline {:seq 2 :relation :within} :effort :S
   :phases [{:claim "both paths run" :habitable "h" :exit {:kind :soak :criterion "a week"}
             :undo {:how :revert :by "r"}}
            {:claim "the old path is removed" :habitable "h" :exit {:kind :completion :criterion "done"}
             :undo {:how :none :why "gone"}}]})

(defn- between-phases
  "A workstream closed between the phases of its two-phase design, entry 4, which stands cleared;
   its first phase's :merged is on the ledger unless `merged?` is false."
  [& {:keys [merged?] :or {merged? true}}]
  (let [id   (:id (ws/create! :brian {:external-refs []}))
        add! #(ws/append-entry! :brian id {:kind %1} (pr-str %2))]
    (add! :intent {:format :intent :goal "g" :done-when ["d"]})
    (add! :baseline a-baseline)
    (add! :baseline-review {:format :baseline-review :verdict :sufficient :baseline-seq 2 :reason "ok"})
    (add! :design a-phased-design)
    (add! :design-decision {:format :design-decision :recommend :proceed :design-seq 4 :reason "r"
                            :checks [{:check :relation-honest :status :held :note "n"}]})
    (ws/append-entry-at! :brian id 5 {:kind :design-cleared}
                         (pr-str {:format :design-cleared :design {:seq 4}
                                  :premises {:baseline {:seq 2} :confirmed ["c1"]}}))
    (when merged?
      (add! :merged {:format :merged :pr "o/r#1" :url "u" :title "t" :design {:seq 4}}))
    (ws/close! :brian id :between-phases 4)
    id))

(deftest advance-opens-the-next-phase-of-the-plan
  (with-tmp
    (fn []
      (let [id (between-phases)]
        (is (= {:opened "the old path is removed" :phase 2 :of 2}
               (lphase/advance! :brian id {:evidence "error rate flat for a week"})))
        (let [w (ws/read-ws :brian id)]
          (is (nil? (ws/closure w)))
          (is (= {:format :phase-gate :design {:seq 4} :phase 2 :opens "the old path is removed"
                  :evidence "error rate flat for a week"}
                 (dissoc (ws/latest-entry :brian id :phase-gate) :seq :at)))
          (is (= 2 (:phase (last (filter #(= :phase-gate (:kind %)) (:entries w)))))
              "the index row carries the gate's identity, since progress parses nothing"))))))

(defn- shown-phase
  "The phase a board row reports of workstream `id`."
  [id]
  (board/phase-progress (entry/ledger-of :brian id (ws/read-ws :brian id))
                        #(standing/of-design :brian id %)))

(deftest no-phase-opens-under-a-design-that-no-longer-stands
  (with-tmp
    (fn []
      (let [id (between-phases)]
        (is (= 1 (:current (shown-phase id))) "while it stands, a reader reports its phase")
        (ws/append-entry! :brian id {:kind :retraction}
                          (pr-str {:format :retraction :retracts {:seq 4}
                                   :because "the design is not true of the code" :evidence ["src/a.clj:9"]}))
        (is (nil? (shown-phase id)) "retracted, no reader reports a phase of it")
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"entry 4 no longer stands"
                              (lphase/advance! :brian id {:evidence "error rate flat for a week"})))
        (is (nil? (ws/latest-entry :brian id :phase-gate)) "and nothing was written")))))

(deftest a-gate-naming-another-phase-number-is-refused
  (with-tmp
    (fn []
      (let [id (between-phases)]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"opens phase 3"
                              (ws/open-phase! :brian id {:format :phase-gate :design {:seq 4} :phase 3
                                                         :opens "the old path is removed"
                                                         :evidence "e"}))
            "a gate's number is its identity, so it must name the phase it opens")))))

(deftest advance-refuses-blank-evidence-and-a-workstream-not-between-phases
  (with-tmp
    (fn []
      (let [id (between-phases)]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"with its evidence"
                              (lphase/advance! :brian id {:evidence " "})))
        (ws/reopen! :brian id :in-progress)
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not waiting on a gate — it is open"
                              (lphase/advance! :brian id {:evidence "x"})))
        (is (nil? (ws/latest-entry :brian id :phase-gate)))))))

(deftest advance-opens-the-next-phase-of-the-plan-its-close-names
  ;; The plan waiting on the gate is the one the close named; no design can be
  ;; written over it while it waits, so the gate shown is the gate that opens.
  (with-tmp
    (fn []
      (let [id (between-phases)]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"waiting between phases"
                              (ws/append-entry! :brian id {:kind :design}
                                                (pr-str (dissoc a-phased-design :phases :holds)))))
        (is (= {:opened "the old path is removed" :phase 2 :of 2}
               (lphase/advance! :brian id {:evidence "error rate flat for a week"})))
        (is (= {:seq 4} (:design (ws/latest-entry :brian id :phase-gate))))))))

(deftest advance-opens-a-phase-whose-merged-was-never-written
  (with-tmp
    (fn []
      (let [id (between-phases :merged? false)]
        (is (= 2 (:phase (lphase/advance! :brian id {:evidence "a quiet week"}))))))))

(def ^:private an-envisioned-phased-design
  {:format :design :envisioned true :intent {:seq 1} :summary "move the read path"
   :scope ["shop.read"] :serves {"read-path" [1]}
   :argue [{:element "read-path" :part 1 :premises ["one-reader"] :because "one reader agrees"}]
   :holds {"one-reader" :on-completion}
   :phases (:phases a-phased-design)})

(deftest an-envisioned-design-carries-the-plan-it-is-advanced-through
  ;; /phase writes its plan on the design the Design stage writes; every reader of the plan reads
  ;; it there as it read the shape before.
  (with-tmp
    (fn []
      (let [id   (:id (ws/create! :brian {:external-refs []}))
            add! #(ws/append-entry! :brian id {:kind %1} (pr-str %2))]
        (add! :intent {:format :intent :goal "g" :done-when ["d"]})
        (add! :design an-envisioned-phased-design)
        (ws/append-entry-at! :brian id 2 {:kind :design-cleared}
                             (pr-str {:format :design-cleared :design {:seq 2}
                                      :fabric {:fukan "pin" :records 0} :claims []}))
        (let [d (standing/governing-design :brian id)]
          (is (= {:current 1 :of 2} (select-keys (phase/progress d (:entries (ws/read-ws :brian id)))
                                                 [:current :of]))
              "the governing design's plan is the one progress reads"))
        (add! :merged {:format :merged :pr "o/r#1" :url "u" :title "t" :design {:seq 2}})
        (ws/close! :brian id :between-phases 2)
        (is (= {:opened "the old path is removed" :phase 2 :of 2}
               (lphase/advance! :brian id {:evidence "error rate flat for a week"})))))))
