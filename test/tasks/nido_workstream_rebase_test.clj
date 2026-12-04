(ns tasks.nido-workstream-rebase-test
  "The unit's seat verb for its owed rebase [rebase-recorded-by-the-unit]: what it records, for whom,
   and what it refuses to record. The core and the working copy are stood in for; how a rebase is
   made and undone is session-change's, tested there."
  (:require [clojure.test :refer [deftest is testing]]
            [nido.core.client :as core-client]
            [nido.core.domain :as d]
            [nido.session.change :as change]
            [tasks.nido-workstream :as nw]))

(def ^:private env {"NIDO_CORE_WS" "nido/ws-1" "NIDO_CORE_UNIT" "u1"})

(defn- rebase [opts e]
  (binding [nw/*rebase-env* e] (nw/rebase* opts)))

(defn- state
  "A workstream with unit u1 in project p, p's main noted at c2, and u1's base `base`, its failed
   attempt `failed`."
  [& {:keys [base failed]}]
  (cond-> {:units {"u1" {:id "u1" :project "p" :status :open :session {:status :ready :cwd "/wt/u1"}}}
           :mains {"p" {:commit "c2" :observed-at 1}}}
    base   (assoc-in [:units "u1" :base] base)
    failed (assoc-in [:units "u1" :rebase-failed] failed)))

(defmacro with-turn
  "Run `body` with the core answering `st` for the turn's workstream, `wc` an atom of the working
   copy {:holds #{commit} :conflicts [path] :rebased-onto c :abandoned? b}, and `sent` an atom of
   every command committed."
  [[st wc sent] & body]
  `(let [~wc (atom {:holds #{"c1"} :conflicts []})
         ~sent (atom [])]
     (with-redefs [core-client/state   (fn [k#] (is (= "nido/ws-1" k#)) {:state ~st})
                   core-client/command! (fn [k# key# c#] (is (= "nido/ws-1" k#)) (swap! ~sent conj c#)
                                          (let [[_# _# r#] (d/step (assoc ~st :identity {:project :nido}) c#)]
                                            (if r# {:refused r#} {:events [{}]})))
                   change/holds?       (fn [p# s# c#] (is (= ["p" "u1"] [p# s#])) {:holds? (contains? (:holds @~wc) c#)})
                   
                   change/rebase-onto! (fn [_# _# c#] (swap! ~wc assoc :rebased-onto c# :holds #{"c1" c#})
                                         {:conflicts (:conflicts @~wc)})
                   change/abandon-rebase! (fn [_# _#] (swap! ~wc assoc :abandoned? true :holds #{"c1"})
                                            {:restored (:rebased-onto @~wc)})]
       ~@body)))

(deftest it-runs-only-in-a-unit-s-turn
  (is (= 2 (rebase {} {})))
  (is (= 2 (rebase {} {"NIDO_CORE_WS" "nido/ws-1"}))))

(deftest it-rebases-onto-the-commit-owed
  (with-turn [(state :base "c1") wc sent]
    (is (= 0 (rebase {} env)))
    (is (= "c2" (:rebased-onto @wc)))
    (is (empty? @sent) "a rebase records nothing by itself")))

(deftest a-rebase-that-was-refused-is-not-reported-as-one
  (with-turn [(state :base "c1") wc sent]
    (with-redefs [change/rebase-onto! (fn [_ _ _] {:failed "git rebase onto c2 was refused"})]
      (is (= 1 (rebase {} env)))
      (is (empty? @sent)))))

(deftest a-record-needs-the-owed-commit-held-with-no-conflict
  (testing "not held"
    (with-turn [(state :base "c1") wc sent]
      (is (= 1 (rebase {:record true} env)))
      (is (empty? @sent))))
  (testing "held, conflicts remain"
    (with-turn [(state :base "c1") wc sent]
      (swap! wc assoc :holds #{"c2"} :conflicts ["a.txt"])
      (is (= 1 (rebase {:record true} env)))
      (is (empty? @sent))))
  (testing "held and clean: :record-rebase for the turn's unit onto the noted main"
    (with-turn [(state :base "c1") wc sent]
      (swap! wc assoc :holds #{"c2"})
      (is (= 0 (rebase {:record true} env)))
      (is (= [{:command :record-rebase :unit "u1" :onto "c2"}]
             (map #(select-keys % [:command :unit :onto]) @sent))))))

(deftest a-failure-is-recorded-only-once-the-rebase-is-abandoned
  (testing "abandoned with a reason: the arc is restored, then the failure recorded onto the commit tried"
    (with-turn [(state :base "c1") wc sent]
      (swap! wc assoc :holds #{"c2"} :rebased-onto "c2")
      (is (= 0 (rebase {:abandon true :reason "main's checks fail"} env)))
      (is (:abandoned? @wc))
      (is (= [{:command :record-rebase-failed :unit "u1" :onto "c2" :reason "main's checks fail"}]
             (map #(select-keys % [:command :unit :onto :reason]) @sent)))))
  (testing "abandoned without a reason records nothing (the unit asks the person instead)"
    (with-turn [(state :base "c1") wc sent]
      (is (= 0 (rebase {:abandon true} env)))
      (is (empty? @sent))))
  (testing "no rebase abandoned: no attempt names a commit, so no failure is recorded"
    (with-turn [(state :base "c1") wc sent]
      (with-redefs [change/abandon-rebase! (fn [_ _] {:failed "no rebase of u1 is recorded"})]
        (is (= 1 (rebase {:abandon true :reason "x"} env)))
        (is (empty? @sent)))))
  (testing "abandoned by an earlier call: the failure is recorded onto the commit that call tried"
    (with-turn [(state :base "c1") wc sent]
      (with-redefs [change/abandon-rebase! (fn [_ _] {:failed "no rebase of u1 is recorded" :abandoned "c2"})]
        (is (= 0 (rebase {:abandon true :reason "x"} env)))
        (is (= [{:command :record-rebase-failed :onto "c2"}] (map #(select-keys % [:command :onto]) @sent))))))
  (testing "a working copy still holding the commit tried records no failure"
    (with-turn [(state :base "c1") wc sent]
      (with-redefs [change/abandon-rebase! (fn [_ _] {:restored "c2"})]
        (swap! wc assoc :holds #{"c2"})
        (is (= 1 (rebase {:abandon true :reason "x"} env)))
        (is (empty? @sent)))))
  (testing "main moved past the attempt: no failure is recorded, never onto c3, which no rebase tried"
    (with-turn [(assoc (state :base "c1") :mains {"p" {:commit "c3" :observed-at 2}}) wc sent]
      (swap! wc assoc :rebased-onto "c2" :holds #{"c1" "c2"})
      (is (= 1 (rebase {:abandon true :reason "x"} env)))
      (is (empty? @sent))))
  (testing "a unit owing nothing records no failure"
    (with-turn [(state :base "c1" :failed "c2") wc sent]
      (swap! wc assoc :rebased-onto "c2")
      (is (= 1 (rebase {:abandon true :reason "x"} env)))
      (is (empty? @sent)))))

(deftest a-main-that-returns-to-a-commit-is-recorded-anew
  ;; c2, then c3, then c2 again: the second c2 is a new observation, and its record is not the first's
  (let [keys (atom [])]
    (doseq [observed [1 3]]
      (with-turn [(assoc-in (state :base "c1") [:mains "p" :observed-at] observed) wc sent]
        (swap! wc assoc :holds #{"c2"})
        (with-redefs [core-client/command! (fn [_ k _] (swap! keys conj k) {:events [{}]})]
          (is (= 0 (rebase {:record true} env))))))
    (is (= 2 (count (distinct @keys))) "each observation of c2 is its own record")))
