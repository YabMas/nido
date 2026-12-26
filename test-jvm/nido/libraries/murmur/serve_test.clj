(ns nido.libraries.murmur.serve-test
  "Subscriptions (subscription-contract, whole-positions-only) and the client fixture the bb suite
   applies (client-is-portable)."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [malli.core :as m]
            [nido.libraries.murmur.client :as client]
            [nido.libraries.murmur.engine :as engine]
            [nido.libraries.murmur.fns :as fns]
            [nido.libraries.murmur.log :as log]
            [nido.libraries.murmur.serve :as serve]
            [nido.libraries.murmur.store :as store]
            [nido.libraries.murmur.vocab :as vocab]))

(def checked (:ok (vocab/vocabulary fns/decl)))

(defn- world [policies opts]
  (let [lg (log/in-memory checked)
        e (engine/engine {:log lg :vocab checked :policies policies})]
    {:log lg :engine e :server (serve/server e opts)}))

(defn- tx! [{:keys [log server]} & changes]
  (log/append! log (vec changes))
  (serve/publish! server))

(defn- drain [sub] (loop [acc []] (if-let [m (serve/take! sub 0)] (recur (conj acc m)) acc)))

(defn- apply-all [view msgs]
  (reduce (fn [v m] (let [r (client/apply-message v m)] (if (:ok r) (:ok r) (reduced r)))) view msgs))

(defn- rows-seen
  "A view without its digest, which must be its rows'."
  [{:keys [rows digest] :as view}]
  (is (= (client/digest rows) digest))
  (dissoc view :digest))

(defn- unit [s closed] {:op :assert :rel :unit :key [s] :row {:project "p" :closed closed}})
(defn- ask [s id open] {:op :assert :rel :ask :key [s id] :row {:open open :v 1}})

(def script
  [[(unit "a" false) (unit "b" false) {:op :assert :rel :main :key ["p"] :row {:rev 1}}]
   [(ask "a" 1 true)]
   [(ask "a" 2 true) (ask "b" 1 true)]
   [{:op :assert :rel :main :key ["p"] :row {:rev 2}}]
   [(unit "b" true)]
   [{:op :retract :rel :ask :key ["a" 1]}]
   [{:op :assert :rel :main :key ["p"] :row {:rev 3}}]])

(deftest a-subscriber-view-equals-the-relation-at-every-position
  (let [w (world {} {:digest-every 2})
        _ (apply tx! w (first script))
        all (serve/subscribe! (:server w) :standing {})
        only-a (serve/subscribe! (:server w) :standing {:where {:s "a"}})]
    (loop [txs (rest script) va {:pos 0 :rows {}} vb {:pos 0 :rows {}}]
      (let [va (apply-all va (drain all))
            vb (apply-all vb (drain only-a))
            pos (get-in @(:db (:engine w)) [:state :pos])]
        (is (= {:pos pos :rows (:ok (engine/read-rel (:engine w) :standing))} (rows-seen va)))
        (is (= {:pos pos :rows (:ok (engine/read-rel (:engine w) :standing {:s "a"}))} (rows-seen vb)))
        (when-let [t (first txs)]
          (apply tx! w t)
          (recur (rest txs) va vb))))))

(deftest messages-snapshot-deltas-progress-and-digest
  (let [w (world {} {:digest-every 2})]
    (apply tx! w (first script))
    (let [sub (serve/subscribe! (:server w) :standing {:where {:s "a"}})]
      (apply tx! w (nth script 1))
      (tx! w (ask "b" 9 true))
      (is (= [:snapshot :delta :progress :digest] (map :type (drain sub))))
      (testing "a view the digest disagrees with resyncs"
        (apply tx! w (nth script 2))
        (apply tx! w (nth script 3))
        (let [msgs (drain sub)]
          (is (= :digest (:type (last msgs))))
          (is (= {:resync :digest-mismatch :from :now}
                 (client/apply-message {:pos 4 :rows {["a"] {:s "a"}}} (last msgs)))))))))

(deftest every-message-is-of-the-declared-kind
  (let [w (world {} {:digest-every 2 :queue 8})]
    (apply tx! w (first script))
    (let [sub (serve/subscribe! (:server w) :standing {:where {:s "a"}})]
      (doseq [t (rest script)] (apply tx! w t))
      (let [msgs (drain sub)]
        (is (= (into #{} (map first) (drop 2 client/Message)) (into #{} (map :type) msgs)) "each type is sent")
        (doseq [m msgs]
          (is (m/validate client/Message m) (pr-str m))
          (is (not (:malformed (client/apply-message {:pos 0 :rows {}} m))) (pr-str m)))))))

(deftest resuming-and-being-cut-off
  (let [w (world {} {:retain 2 :queue 3 :digest-every 1000})]
    (apply tx! w (first script))
    (apply tx! w (nth script 1))
    (apply tx! w (nth script 2))
    (testing "from a position whose deltas are retained, only the deltas after it"
      (let [sub (serve/subscribe! (:server w) :standing {:from 2})]
        (is (= [{:type :delta :pos 3}] (map #(select-keys % [:type :pos]) (drain sub))))))
    (testing "from one before retained history, a fresh snapshot"
      (let [sub (serve/subscribe! (:server w) :standing {:from 0})]
        (is (= [:snapshot] (map :type (drain sub))))))
    (testing "a subscriber whose queue fills is cut off with the position to resume from, and no step waits"
      (let [sub (serve/subscribe! (:server w) :standing {})]
        (doseq [t (drop 3 script)] (apply tx! w t))
        (let [msgs (drain sub)]
          (is (= {:type :cut-off :resume-from 5} (last msgs)))
          (is (= 7 (get-in @(:db (:engine w)) [:state :pos]))))
        (is (not (contains? @(:subs (:server w)) (:id sub))))))))

(deftest identical-snapshot-builds-are-coalesced-and-bounded
  (let [w (world {} {:max-builds 1})
        builds (atom 0)
        read engine/read-value]
    (apply tx! w (first script))
    (with-redefs [engine/read-value (fn [& args] (swap! builds inc) (Thread/sleep 200) (apply read args))]
      (let [subs (doall (for [_ (range 3)] (future (serve/subscribe! (:server w) :standing {}))))]
        (doseq [s subs] @s)
        (is (= 1 @builds))))))

(deftest subscribing-to-a-lazy-relation-keeps-it-maintained
  (let [w (world {:summary {:policy :lazy}} {})]
    (apply tx! w (first script))
    (let [sub (serve/subscribe! (:server w) :summary {})]
      (apply tx! w (nth script 1))
      (is (= [:snapshot :delta] (map :type (drain sub))))
      (is (contains? (get-in @(:db (:engine w)) [:state :maintained]) :summary)))))

(deftest concurrent-promotions-both-hold
  (let [w (world {:summary {:policy :lazy} :by-project {:policy :lazy}} {})
        rebuilt engine/rebuilt]
    (apply tx! w (first script))
    (with-redefs [engine/rebuilt (fn [& args] (Thread/sleep 200) (apply rebuilt args))]
      (let [subs (mapv #(future (serve/subscribe! (:server w) % {})) [:summary :by-project])]
        (run! deref subs)))
    (is (every? (get-in @(:db (:engine w)) [:state :maintained]) [:summary :by-project]))
    (let [[_ s2] (map #(serve/subscribe! (:server w) % {}) [:summary :by-project])]
      (drain s2)
      (tx! w (unit "c" false))
      (is (= [:delta] (map :type (drain s2))) "the first promotion was not undone by the second"))))

(deftest a-snapshot-holds-the-rows-of-the-position-it-names
  (let [w (world {} {:max-builds 1})
        builds ^java.util.concurrent.Semaphore (:builds (:server w))]
    (apply tx! w (first script))
    (let [at-1 (:ok (engine/read-rel (:engine w) :standing))
          _ (.acquire builds)
          sub (future (serve/subscribe! (:server w) :standing {}))]
      (Thread/sleep 200)
      (apply tx! w (nth script 1))
      (.release builds)
      (let [[snap & more] (drain @sub)]
        (is (= {:type :snapshot :pos 1 :rows at-1 :digest (client/digest at-1)} snap))
        (is (= {:pos 2 :rows (:ok (engine/read-rel (:engine w) :standing))}
               (rows-seen (apply-all {:pos 0 :rows {}} (cons snap more)))))))))

(deftest a-resume-needs-the-relation-s-own-history
  (let [w (world {:summary {:policy :lazy}} {})]
    (apply tx! w (first script))
    (let [sub (serve/subscribe! (:server w) :summary {:from 0})
          msgs (drain sub)]
      (is (= [:snapshot] (map :type msgs)))
      (is (= {:pos 1 :rows (:ok (engine/read-rel (:engine w) :summary))} (rows-seen (apply-all {:pos 0 :rows {}} msgs))))
      (is (seq (:rows (apply-all {:pos 0 :rows {}} msgs)))))))

(deftest a-publish-of-several-steps-digests-at-each-boundary
  (let [w (world {} {:digest-every 2})
        _ (apply tx! w (first script))
        sub (serve/subscribe! (:server w) :standing {})]
    (doseq [t (take 4 (rest script))] (log/append! (:log w) (vec t)))
    (serve/publish! (:server w))
    (let [msgs (drain sub)]
      (is (= [:snapshot :delta :delta :digest :delta :delta :digest] (map :type msgs)))
      (is (= [3 5] (map :pos (filter #(= :digest (:type %)) msgs))))
      (is (map? (reduce (fn [v m] (let [r (client/apply-message v m)] (or (:ok r) (reduced r))))
                        {:pos 0 :rows {}} msgs))
          "every digest agrees with the view at its own position"))))

(deftest a-resume-or-a-snapshot-at-a-redefinition-is-a-fresh-snapshot
  (let [v2 (:ok (vocab/vocabulary (assoc-in fns/decl [:derived :summary :fn] `fns/summary-v2)))]
    (testing "a client's view at the position the relation was redefined at is answered with a snapshot"
      (let [w (world {} {})]
        (apply tx! w (first script))
        (apply tx! w (nth script 1))
        (is (= :ok (ffirst (store/rebuild! (:engine w) v2))))
        (let [msgs (drain (serve/subscribe! (:server w) :summary {:from 2}))]
          (is (= [:snapshot] (map :type msgs)))
          (is (= {:pos 2 :rows (:ok (engine/read-rel (:engine w) :summary))} (rows-seen (apply-all {:pos 0 :rows {}} msgs))))
          (is (every? #(= 2 (:v %)) (vals (:rows (first msgs))))))))
    (testing "a live subscriber of the redefined relation is cut off, and its resume is a fresh snapshot"
      (let [w (world {} {})]
        (apply tx! w (first script))
        (let [sub (serve/subscribe! (:server w) :summary {})
              other (serve/subscribe! (:server w) :standing {})
              view (apply-all {:pos 0 :rows {}} (drain sub))]
          (drain other)
          (store/rebuild! (:engine w) v2)
          (apply tx! w (nth script 1))
          (is (= [{:type :cut-off :resume-from 1}] (drain sub)))
          (is (= [:delta] (map :type (drain other))) "a relation whose definition held is served on")
          (let [msgs (drain (serve/subscribe! (:server w) :summary {:from (:pos view)}))]
            (is (= [:snapshot] (map :type msgs)))
            (is (= {:pos 2 :rows (:ok (engine/read-rel (:engine w) :summary))} (rows-seen (apply-all view msgs))))))))
    (testing "a live subscriber is cut off by a redefinition at the very position its relation was made maintained"
      (let [w (world {:summary {:policy :lazy}} {})]
        (apply tx! w (first script))
        (let [sub (serve/subscribe! (:server w) :summary {})
              view (apply-all {:pos 0 :rows {}} (drain sub))]
          (store/rebuild! (:engine w) v2)
          (apply tx! w (nth script 1))
          (is (= [{:type :cut-off :resume-from 1}] (drain sub)))
          (let [msgs (drain (serve/subscribe! (:server w) :summary {:from (:pos view)}))]
            (is (= [:snapshot] (map :type msgs)))
            (is (every? #(= 2 (:v %)) (vals (:rows (first msgs)))))))))
    (testing "a snapshot built under the old definition is not carried forward from the position it changed at"
      (let [w (world {} {:max-builds 1})
            builds ^java.util.concurrent.Semaphore (:builds (:server w))]
        (apply tx! w (first script))
        (.acquire builds)
        (let [before (future (serve/subscribe! (:server w) :summary {}))]
          (Thread/sleep 200)
          (store/rebuild! (:engine w) v2)
          (let [after (future (serve/subscribe! (:server w) :summary {}))]
            (Thread/sleep 200)
            (.release builds)
            (doseq [sub [@before @after]]
              (let [msgs (drain sub)]
                (is (= {:pos 1 :rows (:ok (engine/read-rel (:engine w) :summary))} (rows-seen (apply-all {:pos 0 :rows {}} msgs))))
                (is (every? #(= 2 (:v %)) (vals (:rows (first msgs)))))))))))))

(deftest a-snapshot-that-cannot-be-carried-forward-is-built-again-through-admission
  (let [v2 (:ok (vocab/vocabulary (assoc-in fns/decl [:derived :summary :fn] `fns/summary-v2)))
        w (world {} {})
        real @#'serve/snapshot-at
        calls (atom 0)]
    (apply tx! w (first script))
    (with-redefs-fn {#'serve/snapshot-at
                     (fn [server rel where]
                       (let [r (real server rel where)]
                         (when (= 1 (swap! calls inc)) (store/rebuild! (:engine w) v2))
                         r))}
      (fn []
        (let [msgs (drain (serve/subscribe! (:server w) :summary {}))]
          (is (= 2 @calls) "the replacement snapshot is admitted and coalesced like the first, not read under the locks")
          (is (= [:snapshot] (map :type msgs)))
          (is (= {:pos 1 :rows (:ok (engine/read-rel (:engine w) :summary))} (rows-seen (apply-all {:pos 0 :rows {}} msgs))))
          (is (every? #(= 2 (:v %)) (vals (:rows (first msgs))))))))))

(deftest a-resume-catching-up-digests-every-n-steps
  (let [w (world {} {:digest-every 2})]
    (apply tx! w (first script))
    (let [at-1 (let [rows (:ok (engine/read-rel (:engine w) :standing))] {:pos 1 :rows rows :digest (client/digest rows)})
          _ (doseq [t (take 4 (rest script))] (apply tx! w t))
          msgs (drain (serve/subscribe! (:server w) :standing {:from 1}))]
      (is (= [2 3 3 4 5 5] (map :pos msgs)))
      (is (= [3 5] (map :pos (filter #(= :digest (:type %)) msgs))))
      (is (= {:pos 5 :rows (:ok (engine/read-rel (:engine w) :standing))} (rows-seen (apply-all at-1 msgs)))
          "every digest agrees with the view at its own position")
      (testing "and its count carries on into the steps published after it"
        (let [sub (serve/subscribe! (:server w) :standing {:from 3})]
          (drain sub)
          (apply tx! w (nth script 5))
          (is (not-any? #(= :digest (:type %)) (drain sub)))
          (apply tx! w (nth script 6))
          (is (= [7] (map :pos (filter #(= :digest (:type %)) (drain sub))))))))))

(defn- fixture-now
  "The messages a JVM engine serves for the script, and the view and digest they must produce."
  []
  (let [w (world {} {:digest-every 3})
        _ (apply tx! w (first script))
        sub (serve/subscribe! (:server w) :standing {})
        _ (doseq [t (rest script)] (apply tx! w t))
        rows (:ok (engine/read-rel (:engine w) :standing))]
    {:messages (drain sub)
     :view {:pos (get-in @(:db (:engine w)) [:state :pos]) :rows rows :digest (client/digest rows)}}))

(deftest the-client-fixture-is-what-the-engine-serves
  (testing "test/nido/libraries/murmur/client_fixture.edn, which the bb suite applies, is current"
    (is (= (fixture-now) (edn/read-string (slurp (io/resource "nido/libraries/murmur/client_fixture.edn")))))))

(comment
  ;; Regenerate the fixture after a change to what the engine serves:
  (spit "test/nido/libraries/murmur/client_fixture.edn" (pr-str (fixture-now))))

(deftest a-step-s-digests-cost-what-it-changed-once-for-all-subscribers
  (let [w (world {} {:digest-every 1})
        _ (apply tx! w (first script))
        subs (vec (repeatedly 5 #(serve/subscribe! (:server w) :standing {})))
        other (serve/subscribe! (:server w) :standing {:where {:s "a"}})
        read engine/read-value whole client/digest moved client/digest-moved
        reads (atom 0) wholes (atom 0) moves (atom [])]
    (with-redefs [engine/read-value (fn [& args] (swap! reads inc) (apply read args))
                  client/digest (fn [rows] (swap! wholes inc) (whole rows))
                  client/digest-moved (fn [d gone came] (swap! moves conj (count (into #{} (map first) (concat gone came)))) (moved d gone came))]
      (apply tx! w (nth script 1)))
    (testing "no step reads a slice, or digests one whole"
      (is (= [0 0] [@reads @wholes])))
    (testing "one digest for the five subscribers of the whole relation, one for the slice of a, each of the row that changed"
      (is (= [1 1] @moves)))
    (testing "and every subscriber is sent it, and agrees with it"
      (doseq [s (conj subs other)]
        (let [msgs (drain s)]
          (is (some #(= :digest (:type %)) msgs))
          (is (= 2 (:pos (rows-seen (apply-all {:pos 0 :rows {}} msgs))))))))))

(deftest a-change-a-view-never-took-shows-in-the-next-digest
  (let [w (world {} {:digest-every 2})
        _ (apply tx! w (first script))
        sub (serve/subscribe! (:server w) :standing {})
        _ (doseq [t (take 4 (rest script))] (apply tx! w t))
        msgs (drain sub)
        nothing {:pos 0 :rows {}}
        again {:resync :digest-mismatch :from :now}]
    (is (= [:snapshot :delta :delta :digest :delta :delta :digest] (map :type msgs)))
    (is (= 5 (:pos (apply-all nothing msgs))))
    (doseq [lost [2 4 5]]
      (is (= again (apply-all nothing (concat (take lost msgs) (drop (inc lost) msgs))))
          (str "the change of position " (:pos (nth msgs lost)) " lost")))
    (testing "one whose row the next change replaced leaves the right rows, and nothing is sent again"
      (is (= (:ok (engine/read-rel (:engine w) :standing))
             (:rows (rows-seen (apply-all nothing (concat (take 1 msgs) (drop 2 msgs))))))))
    (testing "and one resumed on a view that lacks one is told so too"
      (tx! w (ask "b" 2 true))
      ;; it lacks position 4's, whose row for a nothing after it replaces
      (let [view (assoc (apply-all nothing (take 3 msgs)) :pos 4)]
        (is (= again (apply-all view (drain (serve/subscribe! (:server w) :standing {:from 4})))))))))
