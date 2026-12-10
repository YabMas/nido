(ns nido.coordinator.daemon.collector-test
  "The collector keeps each pass it reads and nothing of one that failed; it runs every kind on a
   thread of its own, whatever the halt flag says, and a slow pass costs only its own kind's next
   sample. The intake host starts it."
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [nido.boot.intake :as intake]
   [nido.coordinator.daemon.collector :as sut]
   [nido.coordinator.daemon.halt :as halt]
   [nido.coordinator.record.operator-day :as operator-day]
   [nido.coordinator.record.state :as cstate]
   [nido.metrology.sample :as sample]
   [nido.metrology.store :as store]
   [nido.platform.core :as core]))

(defmacro ^:private with-tmp [[sym] & body]
  `(let [~sym (str (fs/create-temp-dir))]
     (try ~@body (finally (fs/delete-tree ~sym)))))

(defn- await-until [pred ms]
  (let [end (+ (System/currentTimeMillis) ms)]
    (loop [] (cond (pred) true (> (System/currentTimeMillis) end) false :else (do (Thread/sleep 20) (recur))))))

(deftest a-pass-is-kept-and-a-failed-one-is-not
  (with-tmp [root]
    (let [t (System/currentTimeMillis)
          appended (atom []) downsampled (atom [])]
      (with-redefs [store/append! (fn [r p] (swap! appended conj [r p]))
                    store/downsample! (fn [r now] (swap! downsampled conj [r now]))
                    sample/sample! (fn [kind opts]
                                     (is (= {"state" "user"} (:db-user-by-home opts)) "sample! is handed the logins")
                                     (case kind
                                       :fast {:kind :fast :at t :covered #{"u"} :points []}
                                       :jvm {:kind :jvm :at t :covered #{} :points []}
                                       :pg {:failed :pg :at t :why "psql refused"}))]
        (let [opts {:root root :db-user-by-home {"state" "user"}}]
          (sut/collect! :fast t opts)
          (sut/collect! :jvm t opts)
          (is (= :pg (:failed (sut/collect! :pg t opts)))))
        (is (= [[root {:kind :fast :at t :covered #{"u"} :points []}]
                [root {:kind :jvm :at t :covered #{} :points []}]]
               @appended)
            "one append! per pass read; nothing of the failed one")
        (is (= [[root t]] @downsampled) "a downsample after the :fast pass alone")))))

(deftest every-kind-runs-on-its-own-thread-outside-the-halt
  (with-tmp [home]
    (let [calls (atom [])
          release (promise)]
      (with-redefs [core/nido-root (constantly home)
                    sut/collect! (fn [kind _ _]
                                   (swap! calls conj kind)
                                   (when (= :jvm kind) @release)   ; a :jvm pass that hangs
                                   {:kind kind})]
        (cstate/ensure-dirs!)
        (halt/halt! {:source :user :note "test"})
        (is (halt/halted?))
        (let [stop! (sut/start! {:cadence {:fast 50 :jvm 50 :pg 100000 :dirs 100000}})]
          (try
            (is (await-until #(<= 10 (count (filter #{:fast} @calls))) 5000)
                "with the halt flag set, :fast passes keep coming — and while a :jvm pass hangs")
            (is (= 1 (count (filter #{:jvm} @calls)))
                "a pass due while its kind's previous one still runs is skipped, never queued")
            (is (= 1 (count (filter #{:pg} @calls))) "every kind runs at start")
            (is (= 1 (count (filter #{:dirs} @calls))))
            (deliver release true)
            (is (await-until #(<= 2 (count (filter #{:jvm} @calls))) 5000)
                "the :jvm kind goes on once its pass returns")
            (finally (stop!) (halt/resume!))))))))

(deftest a-pass-that-throws-costs-only-itself
  (let [calls (atom 0)]
    (with-redefs [sut/collect! (fn [kind _ _] (swap! calls inc) (when (= :fast kind) (throw (ex-info "boom" {}))))]
      (let [stop! (binding [*err* (java.io.StringWriter.)]
                    (sut/start! {:cadence {:fast 30 :jvm 100000 :pg 100000 :dirs 100000}}))]
        (try
          (is (await-until #(<= 8 @calls) 5000) "the thread survives the throw and goes on")
          (finally (stop!)))))))

(deftest the-intake-host-starts-the-collector
  (with-tmp [home]
    (let [started (promise)]
      (with-redefs [core/nido-root (constantly home)
                    sut/start! (fn [opts] (deliver started opts) (fn [] nil))
                    intake/tick! (fn [] nil)]
        (let [f (future (binding [*out* (java.io.StringWriter.)] (intake/run! :poll-ms 10)))]
          (try
            (let [opts (deref started 10000 nil)]
              (is (some? opts) "run! starts it")
              (is (= #{"state" "shared" "templates" "test-pg"} (set (keys (:db-user-by-home opts))))
                  "handing it the :db-user of every cluster home"))
            (finally (future-cancel f) (reset! @#'intake/!in-background? false))))))))

(deftest a-file-whose-read-failed-is-read-after-a-restart-though-it-has-not-changed-since
  ;; conv-2 does not read at the first process's passes; the process stops — taking what it
  ;; held in memory with it — and access comes back with no write, so conv-2's mtime is older
  ;; than the newest pass the store holds, the watermark the next process starts from.
  (with-tmp [root]
    (with-tmp [logs]
      (let [quiet {:fast 100000 :jvm 100000 :pg 100000 :dirs 100000}
            old 1000000
            f (fs/path logs "claude/-proj-b/conv-2.jsonl")
            opts {:root root :agents? true :cadence (assoc quiet :agents 40)
                  :agent-roots {:claude (str logs "/claude")}}
            held #(get (store/latest root (System/currentTimeMillis)) "agent/claude/conv-2")]
        (fs/copy-tree "test/fixtures/metrology/agents/claude" (str logs "/claude"))
        (doseq [x (fs/glob logs "**") :when (fs/regular-file? x)]
          (fs/set-last-modified-time x (java.nio.file.attribute.FileTime/fromMillis old)))
        (fs/set-posix-file-permissions f "---------")
        (let [stop! (binding [*err* (java.io.StringWriter.)] (sut/start! opts))]
          (try
            (is (await-until #(some? (#'sut/last-agents-pass root)) 5000))
            (Thread/sleep 200)
            (finally (stop!))))
        (Thread/sleep 100)
        (is (nil? (held)) "the first process never read it")
        (fs/set-posix-file-permissions f "rw-r--r--")
        (reset! @#'sample/unread #{})
        (reset! @#'sample/file-cache {})
        (let [stop! (binding [*err* (java.io.StringWriter.)] (sut/start! opts))]
          (try
            (is (await-until #(some? (held)) 5000)
                "the next process reads it, though it has not changed since the store's newest pass")
            (finally (stop!))))))))

(deftest an-agents-pass-that-fails-is-kept-until-one-is-kept
  (with-tmp [root]
    (let [outcome (atom :fail)]
      (with-redefs [sample/sample! (fn [kind _]
                                     (case @outcome
                                       :fail {:failed kind :at 100 :why "AccessDeniedException: projects"}
                                       :throw (throw (ex-info "append exploded" {}))
                                       :ok {:kind :agents :at 300 :covered #{} :unread #{"/x.jsonl"}
                                            :points [{:unit "agent-pass" :metric :agent/pass :t 300 :v 300}]}))]
        (sut/collect! :agents 100 {:root root})
        (is (= {:paths #{} :failed {:at 100 :why "AccessDeniedException: projects"}} (store/agents-unread root))
            "a pass that failed outright is kept, so a reader tells its spend is not in the store")
        (reset! outcome :throw)
        (is (:failed (sut/collect! :agents 200 {:root root})))
        (is (= 100 (get-in (store/agents-unread root) [:failed :at])) "since the first of the failures")
        (is (re-find #"append exploded" (get-in (store/agents-unread root) [:failed :why])) "why the newest failed")
        (reset! outcome :ok)
        (sut/collect! :agents 300 {:root root})
        (is (= {:paths #{"/x.jsonl"}} (store/agents-unread root)) "a pass kept clears the failure")))))

(deftest an-agents-pass-reads-what-changed-since-the-last-one-kept
  (with-tmp [root]
    (let [t0 (- (System/currentTimeMillis) (* 5 60000))
          sinces (atom [])
          quiet {:fast 100000 :jvm 100000 :pg 100000 :dirs 100000}]
      (store/append! root {:kind :agents :at t0 :covered #{"agent-pass"}
                           :points [{:unit "agent-pass" :metric :agent/pass :t t0 :v 1}]})
      (#'sut/keep-unread! root #{} nil)
      (with-redefs [sample/sample! (fn [kind opts]
                                     (if (= :agents kind)
                                       (do (swap! sinces conj (:since-ms opts))
                                           {:kind :agents :at (System/currentTimeMillis) :covered #{} :points []})
                                       {:failed kind :at 0 :why "not under test"}))]
        (let [stop! (binding [*err* (java.io.StringWriter.)]
                      (sut/start! {:root root :agents? true :cadence (assoc quiet :agents 40)}))]
          (try
            (is (await-until #(<= 3 (count @sinces)) 5000))
            (is (= t0 (first @sinces)) "after a restart, since the newest agent-pass the store holds")
            (is (apply < (take 3 @sinces)) "each pass since the one before it")
            (finally (stop!)))))
      (testing "a store with no record of the files whose read had failed is read whole once"
        (fs/delete (str (fs/path root "agents-unread.edn")))
        (let [sinces (atom [])]
          (with-redefs [sample/sample! (fn [kind opts]
                                         (if (= :agents kind)
                                           (do (swap! sinces conj (:since-ms opts))
                                               {:kind :agents :at (System/currentTimeMillis) :covered #{} :points []})
                                           {:failed kind :at 0 :why "not under test"}))]
            (let [stop! (binding [*err* (java.io.StringWriter.)]
                          (sut/start! {:root root :agents? true :cadence (assoc quiet :agents 40)}))]
              (try
                (is (await-until #(<= 2 (count @sinces)) 5000))
                (is (nil? (first @sinces)))
                (is (some? (second @sinces)) "and from then on since the last pass")
                (finally (stop!)))))))
      (testing "a clutch that does not read the agent conversations runs no :agents pass"
        (let [kinds (atom #{})]
          (with-redefs [sut/collect! (fn [kind _ _] (swap! kinds conj kind) {:kind kind})]
            (let [stop! (sut/start! {:root root :agents? false :cadence (assoc quiet :agents 40)})]
              (try
                (is (await-until #(contains? @kinds :fast) 5000))
                (Thread/sleep 200)
                (is (not (contains? @kinds :agents)))
                (finally (stop!))))))))))

(deftest an-operator-day-carries-only-its-chats-recorded-conversations
  ;; A Job run in the operator directory — one still running past midnight among them — is counted
  ;; on its own row alone; the day's row carries the conversations the operator's chats recorded
  ;; [operator-day-row] [tokens-only-from-the-store].
  (let [rows (atom {})
        now  (.toEpochMilli (java.time.Instant/parse "2026-12-10T12:00:00Z"))]
    (with-redefs [operator-day/accounted (constantly {:days #{} :conversations #{"op-chat"}})
                  operator-day/account!  (fn [_ day convs] (swap! rows assoc day convs) {:events [{}]})
                  sample/dir-conversations (fn [& _] {"op-chat"  {"m" {:input 3}}
                                                      "job-conv" {"m" {:input 40}}})]
      (is (= 7 (count (:accounted (sut/account-operator-days! now)))))
      (is (= #{{"op-chat" {"m" {:input 3}}}} (set (vals @rows)))))))
