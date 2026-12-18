(ns nido.libraries.murmur.guard-test
  "The heap guard's decisions, driven by hand: a trip halts derivation at the next step boundary —
   the engine holds nothing, refuses to step, answers every read :unavailable, every halt hook runs
   — and derivation restarts from the store only once the old generation after a collection is
   under the soft budget and the backoff has passed, the backoff then doubling; restarted, it
   answers as an engine that never halted. (Whether a real heap trips it in time is the readings
   bench's guard test, under the core's flags.)"
  (:require [clojure.test :refer [deftest is testing]]
            [nido.libraries.murmur.engine :as engine]
            [nido.libraries.murmur.fns :as fns]
            [nido.libraries.murmur.groups :as groups]
            [nido.libraries.murmur.guard :as guard]
            [nido.libraries.murmur.log :as log]
            [nido.libraries.murmur.residency-test :as rt]
            [nido.libraries.murmur.serve :as serve]
            [nido.libraries.murmur.store :as store]
            [nido.libraries.murmur.vocab :as vocab])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(deftest a-trip-halts-and-a-restart-answers-as-if-nothing-halted
  (let [dir (str (Files/createTempDirectory "murmur" (make-array FileAttribute 0)))
        txs (@#'rt/generate 3 120)
        lg (log/in-memory rt/resident)
        g (groups/open-store (str dir "/store.db"))
        e (:ok (store/cold-start {:log lg :vocab rt/resident :store g}))
        srv (serve/server e)
        sub (serve/subscribe! srv :board {:where {}})
        halted-hook (atom 0)
        ;; a threshold no test heap reaches, and a soft budget every heap is under: driven by hand
        gd (guard/guard {:engine e :hard-mb 1000000 :soft-mb 1000000 :backoff-ms 0
                         :on-halt [#(serve/cut-off-all! srv) #(swap! halted-hook inc)]})]
    (try
      (doseq [cs (take 60 txs)] (log/append! lg cs))
      (serve/publish! srv)
      (engine/sweep! e)
      (engine/flush! e)
      (let [before (into {} (for [rel rt/compared] [rel (:ok (engine/read-rel e rel {}))]))]
        (testing "untripped, the guard lets derivation run"
          (is (= :running (guard/tick! gd))))
        (reset! (:tripped gd) true)
        (testing "a trip halts at the next step boundary"
          (is (= :halted (guard/tick! gd)))
          (is (engine/halted? e))
          (is (= 1 @halted-hook))
          (is (= :unavailable (get-in (engine/read-rel e :board {}) [:failed :rule])))
          (is (= :unavailable (get-in (engine/step! e) [:failed :rule])))
          (is (empty? (get-in (engine/value e) [:state :rels])) "the engine holds no group")
          (is (= :cut-off (:type (last (take-while some? (repeatedly #(serve/take! sub 10))))))
              "a subscriber is cut off, to resume later"))
        (testing "it restarts from the store once under the soft budget, the backoff doubling"
          (is (= :restarted (guard/tick! gd)))
          (is (not (engine/halted? e)))
          (is (= 0 @(:backoff gd)) "0 doubled is 0")
          (is (= before (into {} (for [rel rt/compared] [rel (:ok (engine/read-rel e rel {}))])))))
        (testing "and steps on as an engine that never halted"
          (doseq [cs (drop 60 txs)] (log/append! lg cs))
          (is (:ok (engine/step! e)))
          ;; stepped, as the guarded engine was: which keys a claim names depends on the steps
          (let [plain (engine/engine {:log lg :vocab rt/resident :policies {}})]
            (engine/step! plain)
            (is (= (into {} (for [rel rt/compared] [rel (:ok (engine/read-rel plain rel {}))]))
                   (into {} (for [rel rt/compared] [rel (:ok (engine/read-rel e rel {}))])))))))
      (finally (guard/disarm! gd) (groups/close-store! g)))))

(deftest a-guard-holds-derivation-halted-above-the-soft-budget
  (let [lg (log/in-memory rt/resident)
        g (groups/open-store (str (Files/createTempDirectory "murmur" (make-array FileAttribute 0)) "/store.db"))
        e (:ok (store/cold-start {:log lg :vocab rt/resident :store g}))
        ;; every heap is over a soft budget of 0: derivation stays halted
        gd (guard/guard {:engine e :hard-mb 1000000 :soft-mb 0 :backoff-ms 0})]
    (try
      (reset! (:tripped gd) true)
      (is (= :halted (guard/tick! gd)))
      (is (= :halted (guard/tick! gd)))
      (is (engine/halted? e))
      (finally (guard/disarm! gd) (groups/close-store! g)))))

(deftest a-restart-that-fails-stays-halted-until-the-next-backoff
  (let [lg (log/in-memory rt/resident)
        g (groups/open-store (str (Files/createTempDirectory "murmur" (make-array FileAttribute 0)) "/store.db"))
        e (:ok (store/cold-start {:log lg :vocab rt/resident :store g}))
        gd (guard/guard {:engine e :hard-mb 1000000 :soft-mb 1000000 :backoff-ms 60000})]
    (try
      (reset! (:tripped gd) true)
      (is (= :halted (guard/tick! gd)))
      (reset! (:halted-at gd) 0)
      (with-redefs [engine/restart! (constantly {:failed {:pos 0 :rel :x :rule :threw :why "no"}})]
        (testing "a failed restart leaves derivation halted, and doubles the backoff"
          (is (= :halted (guard/tick! gd)))
          (is (engine/halted? e))
          (is (= 120000 @(:backoff gd)))
          (is (= :restart-failed (:event (last @(:log gd))))))
        (testing "the next attempt waits the backoff out"
          (is (= :halted (guard/tick! gd)))
          (is (= 1 (count (filter #(= :restart-failed (:event %)) @(:log gd)))))))
      (finally (guard/disarm! gd) (groups/close-store! g)))))

(deftest a-trip-during-the-restart-halts-at-the-next-boundary
  (let [lg (log/in-memory rt/resident)
        g (groups/open-store (str (Files/createTempDirectory "murmur" (make-array FileAttribute 0)) "/store.db"))
        e (:ok (store/cold-start {:log lg :vocab rt/resident :store g}))
        gd (guard/guard {:engine e :hard-mb 1000000 :soft-mb 1000000 :backoff-ms 0})
        restart! engine/restart!]
    (try
      (reset! (:tripped gd) true)
      (is (= :halted (guard/tick! gd)))
      (testing "a trip heard while halted is spent by the restart"
        (reset! (:tripped gd) true)
        (is (= :restarted (guard/tick! gd)))
        (is (= :running (guard/tick! gd))))
      (reset! (:tripped gd) true)
      (is (= :halted (guard/tick! gd)))
      (testing "one heard while the engine rebuilds is not"
        (with-redefs [engine/restart! (fn [e] (let [r (restart! e)] (reset! (:tripped gd) true) r))]
          (is (= :restarted (guard/tick! gd))))
        (is (= :halted (guard/tick! gd)))
        (is (engine/halted? e)))
      (is (= :restarted (guard/tick! gd)))
      (finally (guard/disarm! gd) (groups/close-store! g)))))

(deftest a-halt-hook-that-throws-stops-neither-the-other-hooks-nor-the-restart
  (let [lg (log/in-memory rt/resident)
        g (groups/open-store (str (Files/createTempDirectory "murmur" (make-array FileAttribute 0)) "/store.db"))
        e (:ok (store/cold-start {:log lg :vocab rt/resident :store g}))
        ran (atom [])
        gd (guard/guard {:engine e :hard-mb 1000000 :soft-mb 1000000 :backoff-ms 0
                         :on-halt [#(swap! ran conj :first)
                                   #(throw (ex-info "hook broke" {}))
                                   #(throw (AssertionError. "hook broke too"))
                                   #(swap! ran conj :last)]})]
    (try
      (reset! (:tripped gd) true)
      (is (= :halted (guard/tick! gd)))
      (is (= [:first :last] @ran))
      (is (= [:halted :hook-failed :hook-failed] (filterv #{:halted :hook-failed} (map :event @(:log gd)))))
      (is (= :restarted (guard/tick! gd)))
      (is (not (engine/halted? e)))
      (finally (guard/disarm! gd) (groups/close-store! g)))))

(deftest a-key-admitted-after-the-last-flush-survives-the-guard-s-halt-and-restart
  (let [lg (log/in-memory rt/resident)
        g (groups/open-store (str (Files/createTempDirectory "murmur" (make-array FileAttribute 0)) "/store.db"))
        e (:ok (store/cold-start {:log lg :vocab rt/resident :store g}))
        gd (guard/guard {:engine e :hard-mb 1000000 :soft-mb 1000000 :backoff-ms 0})
        ev (fn [ws pos n] [{:op :assert :rel :ev :key [ws pos 0] :row {:ws ws :tx pos :i 0 :f :ev :kind :a :n n}}])
        counts #(:ok (engine/read-rel e :ev-count {}))]
    (try
      (log/append! lg (ev "operator:late" 1 5))
      (log/append! lg (ev "p/ws-1" 2 3))
      (engine/step! e)
      (engine/flush! e)
      (engine/read-rel e :ev-count {:ws "operator:late"})
      (let [before (counts)]
        (is (= #{["operator:late"] ["p/ws-1"]} (set (keys before))))
        (reset! (:tripped gd) true)
        (is (= :halted (guard/tick! gd)))
        (testing "halted, it folds no batch"
          (log/append! lg (ev "p/ws-1" 3 4))
          (is (= :unavailable (get-in (engine/batch! e) [:failed :rule])))
          (is (= {:pos 2 :halted true :maintained #{}} (:state (engine/value e)))))
        (is (= :restarted (guard/tick! gd)))
        (is (= before (counts)))
        (is (:ok (engine/step! e)))
        (is (= (assoc-in before [["p/ws-1"] :total] 7) (counts))))
      (finally (guard/disarm! gd) (groups/close-store! g)))))

(deftest a-lazy-read-begun-before-a-halt-keeps-nothing-in-the-halted-engine
  (let [v (:ok (vocab/vocabulary {:base {:n {:key [:i] :attrs {:i :int :k :int}}}
                                  :derived {:c {:group-by {:from :n :by [:k] :agg {:n :count}}}}}))
        lg (log/in-memory v)
        e (engine/engine {:log lg :vocab v :policies {:c {:policy :lazy}}})]
    (log/append! lg [{:op :assert :rel :n :key [1] :row {:k 1}}])
    (engine/step! e)
    (let [held (engine/value e)]
      (engine/halt! e)
      (is (= :unavailable (get-in (engine/read-value e held :c {}) [:failed :rule])))
      (is (= {:pos 1 :halted true :maintained #{}} (:state (engine/value e)))))))

(deftest a-halted-engine-answers-no-read-from-a-value-captured-before-the-halt
  (let [v (:ok (vocab/vocabulary {:base (select-keys (:base fns/decl) [:entry])
                                  :derived {:c {:group-by {:from :entry :by [:s] :agg {:n :count}}}
                                            :f (get-in fns/decl [:derived :entry-count])}}))
        lg (log/in-memory v)
        e (engine/engine {:log lg :vocab v :policies {}})
        rule #(get-in % [:failed :rule])
        acc #(try (engine/fold-accumulator % :f ["a"])
                  (catch clojure.lang.ExceptionInfo x (:rule (:failure (ex-data x)))))]
    (log/append! lg [{:op :assert :rel :entry :key ["a" 1] :row {:kind :x}}])
    (is (:ok (engine/step! e)))
    (let [held (engine/value e)
          {:keys [locate rerun]} (:explain e)
          rerun-c #(rerun held :c ["a"] (fn [_ rows] rows))
          rows {["a"] {:s "a" :n 1}}]
      (is (= rows (:ok (engine/read-value e held :c {}))))
      (is (= 1 (:count (acc held))))
      (is (= rows (:ok (rerun-c))))
      (engine/halt! e)
      (doseq [rel [:entry :c :f]]
        (is (= :unavailable (rule (engine/read-value e held rel {}))) (str rel)))
      (is (= :unavailable (acc held)) "a resident group's accumulator")
      (is (= :unavailable (acc (engine/value e))) "never nil, as if the group held no row")
      (is (= :unavailable (rule (locate held :c ["a"]))))
      (is (= :unavailable (rule (rerun-c))) "an explain begun before the halt"))))

(deftest claims-posted-while-halted-name-the-keys-they-name-to-an-engine-that-never-halted
  (let [lg (log/in-memory rt/resident)
        dir (str (Files/createTempDirectory "murmur" (make-array FileAttribute 0)))
        g (groups/open-store (str dir "/store.db"))
        g' (groups/open-store (str dir "/twin.db"))
        e (:ok (store/cold-start {:log lg :vocab rt/resident :store g}))
        twin (:ok (store/cold-start {:log lg :vocab rt/resident :store g'}))
        gd (guard/guard {:engine e :hard-mb 1000000 :soft-mb 1000000 :backoff-ms 0})
        fact (fn [f ws pos row] [{:op :assert :rel f :key [ws pos 0] :row (merge {:ws ws :tx pos :i 0 :f f} row)}])
        answers (fn [e] (into {} (for [rel rt/compared] [rel (:ok (engine/read-rel e rel {}))])))
        post! (fn [tx] (log/append! lg tx) (engine/step! e) (engine/step! twin))]
    (try
      (post! (fact :ev "loop:p/l1" 1 {:kind :a :n 5}))
      (post! (fact :ev "loop:p/l2" 2 {:kind :a :n 6}))
      (reset! (:tripped gd) true)
      (is (= :halted (guard/tick! gd)))
      ;; the second claim replaces the first: folded as one batch, the first loop is never named
      (post! (fact :claim "p/ws-1" 3 {:loop "loop:p/l1"}))
      (post! (fact :claim "p/ws-1" 4 {:loop "loop:p/l2"}))
      (is (= :restarted (guard/tick! gd)))
      (is (:ok (engine/step! e)))
      (is (contains? (:st (answers twin)) ["loop:p/l1"]))
      (is (= (answers twin) (answers e)))
      (finally (guard/disarm! gd) (groups/close-store! g) (groups/close-store! g')))))

(deftest a-guarded-engine-answers-as-a-twin-that-never-halted
  (doseq [seed (range 12)]
    (let [txs (@#'rt/generate seed 60)
          lg (log/in-memory rt/resident)
          dir (str (Files/createTempDirectory "murmur" (make-array FileAttribute 0)))
          g (groups/open-store (str dir "/store.db"))
          g' (groups/open-store (str dir "/twin.db"))
          e (:ok (store/cold-start {:log lg :vocab rt/resident :store g}))
          twin (:ok (store/cold-start {:log lg :vocab rt/resident :store g'}))
          gd (guard/guard {:engine e :hard-mb 1000000 :soft-mb 1000000 :backoff-ms 0})
          r (java.util.Random. seed)
          named ["operator:late" "operator:clutch" "loop:p/l0" "loop:q/l1" "p/ws-1" "q/ws-2"]
          answers (fn [e] (into {} (for [rel rt/compared] [rel (:ok (engine/read-rel e rel {}))])))]
      (try
        (doseq [[i tx] (map-indexed vector txs)]
          (log/append! lg tx)
          (engine/step! e)
          (engine/step! twin)
          (let [x (.nextInt r 100)]
            (cond
              (engine/halted? e) (when (< x 40)
                                   (is (= :restarted (guard/tick! gd)))
                                   (is (:ok (engine/step! e)))
                                   (is (= (answers twin) (answers e)) (str "seed " seed " position " (inc i))))
              (< x 15) (do (reset! (:tripped gd) true) (is (= :halted (guard/tick! gd))))
              (< x 35) (let [k (nth named (.nextInt r (count named)))]
                         (is (= (engine/read-rel twin :st {:ws k}) (engine/read-rel e :st {:ws k}))))
              (< x 45) (engine/flush! e)
              (< x 55) (engine/sweep! e))))
        (when (engine/halted? e) (guard/tick! gd) (engine/step! e))
        (is (= (answers twin) (answers e)) (str "seed " seed))
        (finally (guard/disarm! gd) (groups/close-store! g) (groups/close-store! g'))))))

(deftest each-guard-trips-at-its-own-hard-threshold
  (let [gc! (fn [] (System/gc) (guard/after-collection-mb))
        base (gc!)
        arm (fn [over] (guard/guard {:engine nil :hard-mb (+ base over) :soft-mb 0}))
        tripped? (fn [gd] (loop [n 100]
                            (cond @(:tripped gd) true (zero? n) false :else (do (Thread/sleep 50) (recur (dec n))))))
        low (arm 40)
        high (arm 130)
        hold (fn [mb] (vec (repeatedly (quot mb 10) #(byte-array (* 10 1048576)))))
        held (atom (hold 80))]
    (try
      (testing "a guard armed later with a higher threshold leaves the lower one's in force"
        (gc!)
        (is (tripped? low))
        (is (not @(:tripped high)) "and trips at its own only"))
      (testing "though the lower was crossed already, the higher trips once crossed"
        (swap! held into (hold 80))
        (gc!)
        (is (tripped? high)))
      (testing "disarming the lower leaves the higher one's in force"
        (guard/disarm! low)
        (reset! (:tripped low) false)
        (reset! (:tripped high) false)
        (gc!)
        (is (tripped? high))
        (is (not @(:tripped low))))
      (is (= 16 (count @held)) "held until here")
      (finally (when (contains? @@#'guard/armed (:listener low)) (guard/disarm! low))
               (guard/disarm! high)))))
