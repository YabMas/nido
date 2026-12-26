(ns nido.session.lifecycle-verb-test
  "Decision 7: in nido's runtime every session verb outside a verb container runs in one — started
   through the core where this process reaches no runtime, and its answer, or its failure, read
   back from what it printed."
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is testing]]
            [nido.platform.enclosure.container :as container]
            [nido.session.lifecycle :as lifecycle]
            [nido.session.service-job :as service-job]))

(defn- with-verb
  "Run `f` with every session verb routed to a stub verb container that printed `out` and exited
   `exit`; answers [what f answered or threw, the requests started]."
  [out exit f]
  (let [dir (str (fs/create-temp-dir))
        started (atom [])]
    (spit (str dir "/out") out)
    (try
      (with-redefs [container/runtime?                  (constantly true)
                    container/delegated?                (constantly true)
                    nido.session.lifecycle/verb-id      (constantly nil)
                    service-job/session-verb!           (fn [req] (swap! started conj req) {:started "0123456789ab" :dir dir})
                    service-job/session-verb-state      (fn [_] {:exit exit})]
        [(try (f) (catch clojure.lang.ExceptionInfo e e)) @started])
      (finally (fs/delete-tree dir)))))

(deftest a-verb-outside-a-verb-container-runs-in-one-and-answers-what-it-printed
  (let [[r started] (with-verb (str "stopping\n" lifecycle/result-mark "{:did :stopped}\n") 0
                      #(lifecycle/down! "feat/x" {:project "p"}))]
    (is (= {:did :stopped} r))
    (is (= [{:verb "down" :session "feat/x" :opts {:project "p"}}] started))))

(deftest a-failure-in-the-verb-container-is-thrown-here-with-its-reason
  (let [[r] (with-verb (str lifecycle/error-mark (pr-str {:message "no" :data {:reason :session-busy}}) "\n") 1
              #(lifecycle/reset! "s" {:project "p"}))]
    (is (instance? clojure.lang.ExceptionInfo r))
    (is (= "no" (ex-message r)))
    (is (= :session-busy (:reason (ex-data r))))))

(deftest a-verb-container-that-printed-nothing-is-said-with-its-exit
  (let [[r] (with-verb "OOM\n" 137 #(lifecycle/destroy! "s" {:project "p"}))]
    (is (re-find #"exited 137.*OOM" (ex-message r)))))

(deftest a-background-up-answers-as-soon-as-its-verb-starts
  (let [[r started] (with-redefs [nido.session.lifecycle/with-context (constantly {:wt-path "/w/s"})]
                      (with-verb "" 0 #(lifecycle/up! "s" {:project "p" :wait false})))]
    (is (= "0123456789ab" (:verb r)))
    (is (= "up" (:verb (first started))))))

(deftest a-background-up-answers-once-its-verb-has-taken-the-session
  ;; a destroy asked right after a background up overtook it: its verb container took the
  ;; session's lock before the up's had started, so the up then brought the session back
  (let [reads (atom 0)
        [r] (with-redefs [nido.session.lifecycle/with-context (constantly {:wt-path "/w/s"})
                          nido.session.state/read-registry
                          (fn [] (if (< (swap! reads inc) 3) {} {"/w/s" {:boot-verb "0123456789ab" :instance-id "i"}}))
                          service-job/session-verb-state (fn [_] {:running true})]
              (let [dir (str (fs/create-temp-dir))]
                (try
                  (with-redefs [container/runtime?             (constantly true)
                                container/delegated?           (constantly true)
                                nido.session.lifecycle/verb-id (constantly nil)
                                service-job/session-verb!      (fn [_] {:started "0123456789ab" :dir dir})]
                    [(lifecycle/up! "s" {:project "p" :wait false})])
                  (finally (fs/delete-tree dir)))))]
    (is (= "0123456789ab" (:verb r)))
    (is (= 3 @reads) "it answered once the registry named its verb, not before")))

(deftest only-plain-data-reaches-a-verb-container
  (testing "a fn in the opts — a caller's hook — is not carried"
    (let [[_ started] (with-verb (str lifecycle/result-mark "nil\n") 0
                        #(lifecycle/down! "s" {:project "p" :on-line println}))]
      (is (= {:project "p"} (:opts (first started)))))))
