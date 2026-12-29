(ns nido.core.following-test
  "Following a derived relation over the core's read socket, beside a real writer and the readings'
   engine: a follower holds what the engine does, whatever ends in between, and is in nobody's way."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.shell :as sh]
            [clojure.test :refer [deftest is testing]]
            [nido.core.api :as api]
            [nido.core.code-key :as code-key]
            [nido.core.derivation :as derivation]
            [nido.core.follower :as follower]
            [nido.core.policy :as policy]
            [nido.core.read :as read]
            [nido.core.store :as store]
            [nido.core.streams :as streams]
            [nido.core.writer :as writer]
            [nido.libraries.murmur.client :as murmur]
            [nido.libraries.murmur.engine :as engine]
            [nido.libraries.murmur.guard :as guard]
            [nido.libraries.murmur.serve :as serve])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(def ^:private code (delay (code-key/of-tree (System/getProperty "user.dir"))))

(defn- eventually [f]
  (let [until (+ (System/currentTimeMillis) 20000)]
    (loop [] (or (f) (when (< (System/currentTimeMillis) until) (Thread/sleep 10) (recur))))))

(defn- with-core
  "Call `(f {:sock :store :submit! :start! :stop! :derivation})` over a new home, its reads served on
   `sock`: `start!` and `stop!` the derivation."
  [f]
  (with-redefs [policy/table (-> policy/table
                                 (update :derivation merge {:status-ms 20 :retry {:base-ms 50 :max-ms 200 :max-doublings 2}})
                                 (assoc-in [:read :wait-ms] 500))
                follower/retry-ms 20
                serve/defaults {:retain 1024 :digest-every 4 :queue 8 :max-builds 4}]
    (let [home (str (Files/createTempDirectory "nido-following-" (make-array FileAttribute 0)))
          sock (str "/tmp/nido-following-" (System/nanoTime) ".sock")
          s (store/open (str (io/file home "core" "core.db")))
          current (atom nil) n (atom 0)
          rd (read/serve! {:store s :socket sock
                           :follow (fn [rel where from]
                                     (if-let [d @current]
                                       (derivation/subscribe! d rel where from)
                                       {:failed {:rel rel :rule :unavailable :why "no engine runs"}}))})
          w (writer/start s {:publish (fn [cs] (some-> @current (derivation/changed! cs)))})
          stop! #(when-let [x @current] (reset! current nil) (derivation/stop! x))]
      (try
        (f {:sock sock :store s :derivation current :stop! stop!
            :submit! (fn [ws command]
                       (let [o (deref (writer/submit! w {:key (str "k" (swap! n inc)) :ws ws :command command}) 10000 ::no-answer)]
                         (when-not (:events o) (throw (ex-info "a command was not admitted" {:command command :outcome o})))))
            :start! #(reset! current (derivation/start {:home home :code (fn [] @code) :commits (:commit-times w)}))})
        (finally (stop!) ((:close rd)) (writer/stop! w) (store/close s))))))

(defn- open! [submit! & wss]
  (doseq [ws wss]
    (submit! ws {:command :create-workstream :identity {:project (keyword (first (.split ^String ws "/"))) :created-at "2026-12-26"}})
    (submit! ws {:command :open-unit :unit "u" :project "nido" :goal "g"})))

(defn- notices! [submit! ws n]
  (dotimes [i n] (submit! ws {:command :post-notice :notice (str "n" (random-uuid)) :text (apply str i (repeat 4000 "x"))})))

(defn- rows-now [{:keys [derivation]} rel where] (some-> @derivation (derivation/read-rel rel where) :ok))

(defn- holds-the-engine-s?
  "Whether follower `x` holds, as current, the engine's rows at the log's end."
  [{:keys [store] :as c} x rel where]
  (let [{:keys [pos rows standing]} (follower/held x)]
    (and (= :current (:state standing)) (= pos (store/position store)) (= rows (rows-now c rel where)))))

(deftest a-follower-holds-what-the-engine-does-and-after-a-restart
  (with-core
    (fn [{:keys [sock submit! start! stop!] :as c}]
      (open! submit! "nido/ws-a" "brian/ws-z")
      (let [slices [[:ws-state {:ws "nido/ws-a"}] [:ws-state {}] [:board {}]]
            xs (mapv (fn [[rel where]] (follower/follow! {:socket (constantly sock) :rel rel :where where})) slices)
            all-hold? #(every? true? (map (fn [x [rel where]] (holds-the-engine-s? c x rel where)) xs slices))]
        (try
          (is (eventually #(= {:state :refused :why "no engine runs"} (:standing (follower/held (first xs))))) "a follower waits for an engine")
          (start!)
          (is (eventually all-hold?) "the whole")
          (is (seq (:rows (follower/held (peek xs)))))
          (open! submit! "nido/ws-b")
          (notices! submit! "nido/ws-a" 6)
          (submit! "nido/ws-b" {:command :retract-unit-goal :unit "u"})
          (submit! "nido/ws-b" {:command :close-workstream})
          (is (eventually all-hold?) "each change")
          (stop!)
          (is (eventually #(not-any? (comp #{:current} :state :standing follower/held) xs)) "none is said to be current with no engine")
          (is (seq (:rows (follower/held (first xs)))) "what it held stands")
          (submit! "nido/ws-b" {:command :reopen-workstream})
          (start!)
          (is (eventually all-hold?) "what was committed meanwhile, from another engine")
          (finally (run! follower/stop! xs)))))))

(defn- read-until
  "Apply the messages of `conn` to `view` until `done?` holds of the view or it is cut off:
   [view cut-off?]."
  [conn view done?]
  (loop [view view]
    (if (done? view)
      [view false]
      (let [m (deref (future (api/next-message conn)) 20000 ::none)
            {:keys [ok resync] :as r} (murmur/apply-message view m)]
        (cond ok (recur ok)
              (= :cut-off resync) [view true]
              :else (throw (ex-info "not what a subscriber is sent" {:message m :answer r})))))))

(deftest a-subscriber-that-stops-reading-holds-up-nobody
  (with-core
    (fn [{:keys [sock store submit! start! derivation] :as c}]
      (open! submit! "nido/ws-a")
      (start!)
      (let [where {:ws "nido/ws-a"}
            x (follower/follow! {:socket (constantly sock) :rel :ws-state :where where})
            _ (is (eventually #(holds-the-engine-s? c x :ws-state where)))
            slow (api/connect sock)]
        (try
          (api/follow slow :ws-state where nil)
          (let [{life :following :keys [resumed?]} (api/next-message slow)]
            (is (and life (false? resumed?)))
            (notices! submit! "nido/ws-a" 60)
            (is (eventually #(holds-the-engine-s? c x :ws-state where)) "another holds every change, and the engine is at the log's end")
            (let [conn (api/connect sock)]
              (try (is (map? (:state (api/request conn {:op :state :ws "nido/ws-a"}))) "a read is answered")
                   (finally (api/disconnect conn))))
            (let [[{:keys [pos rows] :as view} cut-off?] (read-until slow {:pos 0 :rows {}} (constantly false))]
              (is cut-off? "it is told it was cut off, after all it was sent")
              (is (< 0 pos (store/position store)))
              (is (seq rows))
              (testing "it goes on from there"
                (let [again (api/connect sock)]
                  (try
                    (api/follow again :ws-state where {:life life :pos pos})
                    (is (= {:following life :resumed? true} (api/next-message again)))
                    ;; what it is sent at once may be more than its queue takes
                    (let [[view] (read-until again view #(= (store/position store) (:pos %)))]
                      (is (< pos (:pos view)))
                      (when (= (store/position store) (:pos view))
                        (is (= (rows-now c :ws-state where) (:rows view)))))
                    (finally (api/disconnect again)))))
              (testing "with a view of another engine it is sent the whole"
                (let [again (api/connect sock)]
                  (try
                    (api/follow again :ws-state where {:life "another" :pos pos})
                    (is (= {:following life :resumed? false} (api/next-message again)))
                    (is (= :snapshot (:type (api/next-message again))))
                    (finally (api/disconnect again)))))))
          (is (some? @(:life @derivation)))
          (finally (follower/stop! x) (api/disconnect slow)))))))

(deftest what-is-first-sent-holds-what-was-committed-before-it-was-asked
  (with-core
    (fn [{:keys [sock store submit! start! derivation]}]
      (open! submit! "nido/ws-a")
      (start!)
      (is (eventually #(some? @(:life @derivation))))
      (let [asks (fn [rel where] (let [conn (api/connect sock)]
                                   (try (api/follow conn rel where nil)
                                        (let [a (api/next-message conn)] (if (:following a) (api/next-message conn) a))
                                        (finally (api/disconnect conn)))))
            _ (is (eventually #(= :snapshot (:type (asks :ws-state {:ws "nido/ws-a"})))))
            held (promise) let-go (promise)
            holder (future (locking (:lock (:engine @(:life @derivation))) (deliver held true) @let-go))]
        @held
        (try
          (submit! "nido/ws-a" {:command :post-notice :notice "n" :text "later"})
          (let [asked (future (asks :ws-state {:ws "nido/ws-a"}))
                conn (api/connect sock)]
            (try (is (= {:position (store/position store)} (api/request conn {:op :position})))
                 (is (map? (:state (api/request conn {:op :state :ws "nido/ws-a"}))) "a read waits for none of it")
                 (finally (api/disconnect conn)))
            (is (= :behind (:error (deref asked 20000 nil))) "one the engine does not get to in time is told so"))
          (finally (deliver let-go true) @holder))
        (is (= (store/position store) (:pos (asks :ws-state {:ws "nido/ws-a"}))))
        (testing "and what is not served starts nothing"
          (is (= :not-kept (:error (asks :no-such {}))))
          (is (= :not-read (:error (asks :ws-state {:ws streams/operator-stream}))))
          (is (= :follow-needs-a-relation-and-a-slice (:error (asks "ws-state" {})))))))))

(defrecord Held [a])

(def ^:private odd-rows
  "Rows whose values are equal however they are built, print in more than one way, or are changed by the
   way over a socket — each as the engine keeps it, which is as it reads back."
  (update-vals
  {["sorted"]  {:v (sorted-map :b 1 :a (sorted-set 3 1 2))}
   ["hash"]    {:v (zipmap (map #(keyword (str "k" %)) (range 40)) (range))}
   ["set"]     {:v (into #{} (map str) (range 40))}
   ["list"]    {:v (list 1 (map inc [1 2]) '())}
   ["vector"]  {:v [1 [2 3] []]}
   ["numbers"] {:v [1 1N (int 1) (biginteger 7) 12345678901234567890N 3/4 1.25M 1.10M 0.1 1.5 (float 1.1) 1e21 1e-5 2e23 9007199254740993 ##Inf -0.0]}
   ["scalars"] {:v [nil true false \a \newline 'sym 'ns/sym :k :ns/k #uuid "00000000-0000-0000-0000-000000000001"
                    #inst "2026-12-26T11:00:00.123-00:00"]}
   ["text"]    {:v ["é ü 漢字 😀" "a\nb\r\tc" "\"quoted\" \\ back" "\u2028 \u0000"]}
   ["keyed" 1 :x [2]] {:v {[1 2] {nil "nil"} #{:a} 1 "s" 2}}}
  murmur/read-back))

(deftest a-row-digests-alike-here-and-in-babashka-past-the-socket
  (testing "a value that does not read back as itself never becomes a row"
    (doseq [v [(->Held 1) (java.time.Instant/now) ##NaN]] (is (nil? (murmur/read-back {:v v})) (pr-str v))))
  (let [sock (str "/tmp/nido-following-" (System/nanoTime) ".sock")
        changed (into {} (map (fn [[k row]] [k {:v [(:v row) 1.0]}])) odd-rows)
        msgs (java.util.concurrent.LinkedBlockingQueue.
              ^java.util.Collection
              [{:type :snapshot :pos 1 :rows odd-rows :digest (murmur/digest odd-rows)}
               {:type :delta :pos 2 :delta (into {} (map (fn [[k row]] [k {:op :changed :change [row (changed k)]}])) odd-rows)}
               {:type :digest :pos 2 :digest (murmur/digest changed)}
               {:type :progress :pos 3}])
        srv (api/serve! {:socket sock
                         :open-session (fn [] {:close (fn [])
                                               :follow (fn [_ _ _]
                                                         {:ok {:life "1" :resumed? false :close (fn [])
                                                               :next (fn [ms] (.poll msgs (long ms) java.util.concurrent.TimeUnit/MILLISECONDS))}})})})
        script (pr-str '(let [x (nido.core.follower/follow! {:socket (constantly (first *command-line-args*)) :rel :r :where {}})
                              told #(let [{:keys [pos wrong]} (nido.core.follower/held x)] (or wrong (= 3 pos)))]
                          (loop [n 0] (when (and (< n 2000) (not (told))) (Thread/sleep 10) (recur (inc n))))
                          (let [{:keys [pos rows wrong]} (nido.core.follower/held x)]
                            (prn {:bb (System/getProperty "babashka.version") :pos pos :wrong wrong
                                  :digests (into {} (map (fn [[k row]] [k (nido.libraries.murmur.client/digest {k row})])) rows)}))))]
    (try
      (let [{:keys [out err]} (sh/sh "bb" "-cp" (str (io/file (System/getProperty "user.dir") "src"))
                                     "-e" (str "(require 'nido.core.follower) " script) sock)
            said (edn/read-string out)]
        (is (:bb said) err)
        (is (= {:pos 3 :wrong nil} (select-keys said [:pos :wrong])) "the digest agrees with what it carried itself")
        (doseq [[k row] changed]
          (is (= (murmur/digest {k row}) (get-in said [:digests k])) (str "of the row " (pr-str k)))))
      (finally (api/close! srv)))))

(deftest rows-found-wrong-are-counted-by-the-core
  (with-core
    (fn [{:keys [sock submit! start! derivation] :as c}]
      (open! submit! "nido/ws-a")
      (start!)
      (let [where {:ws "nido/ws-a"}
            x (follower/follow! {:socket (constantly sock) :rel :ws-state :where where})]
        (try
          (is (eventually #(holds-the-engine-s? c x :ws-state where)))
          (swap! (:state x) assoc :digest (murmur/digest {}))
          (notices! submit! "nido/ws-a" 5)
          (is (eventually #(:wrong (follower/held x))))
          (is (eventually #(holds-the-engine-s? c x :ws-state where)) "and are the core's again")
          (is (= {:n 1 :rel :ws-state} (select-keys (:followers-wrong @(:status @derivation)) [:n :rel])))
          (finally (follower/stop! x)))))))

(defn- followed-to
  "What a client that reads as the contract says holds of `rel` once it is at position `end`, over the
   connection `conn` it asked on: {:view :sent}, `sent` the type of each message, :behind of one that
   says the rows are. Told they are behind it reads on; cut off it asks again, from what it holds."
  [sock conn rel where end]
  (let [life (:following (api/next-message conn))]
    (loop [conn conn opened [] view {:pos 0 :rows {}} sent []]
      (if (= end (:pos view))
        (do (run! api/disconnect opened) {:view view :sent sent})
        (let [m (deref (future (api/next-message conn)) 20000 ::none)
              sent (conj sent (if (:behind m) :behind (:type m)))
              {:keys [ok resync]} (when-not (:behind m) (murmur/apply-message view m))]
          (cond
            (:behind m) (recur conn opened view sent)
            ok          (recur conn opened ok sent)
            (= :cut-off resync)
            (let [again (api/connect sock)]
              (api/follow again rel where {:life life :pos (:pos view)})
              (is (= {:following life :resumed? true} (api/next-message again)) "it goes on from what it holds")
              (recur again (conj opened again) view sent))
            :else (throw (ex-info "not what a subscriber is sent" {:message m :sent sent}))))))))

(defn- new-workstreams!
  "Follow every :board row while workstreams are made, one of them read before it is, each commit
   `(commit! f)` runs, and answer what the client then holds and was sent (`followed-to`)."
  [{:keys [sock store submit! start!] :as c} commit!]
  (open! submit! "nido/ws-a")
  (start!)
  (let [conn (api/connect sock)
        x (follower/follow! {:socket (constantly sock) :rel :board :where {}})]
    (try
      (is (eventually #(= 1 (count (rows-now c :board {})))))
      (is (eventually #(holds-the-engine-s? c x :board {})))
      (api/follow conn :board {} nil)
      ;; read before it is, by its key and among all
      (is (eventually #(= {} (rows-now c :board {:ws "brian/ws-new"}))))
      (commit! #(do (open! submit! "brian/ws-new" "nido/ws-b")
                    (submit! "brian/ws-new" {:command :close-workstream :stop? true})))
      (rows-now c :board {:ws "brian/ws-new"})
      (commit! #(do (submit! "brian/ws-new" {:command :reopen-workstream})
                    (open! submit! "nido/ws-c")))
      (let [{:keys [view sent] :as r} (followed-to sock conn :board {} (store/position store))]
        (is (= (rows-now c :board {}) (:rows view)) (str "sent " sent))
        (is (= 4 (count (:rows view))))
        (is (= 1 (count (filter #{:snapshot} sent))) (str "the whole once, when it asked: " sent))
        (is (eventually #(holds-the-engine-s? c x :board {})) "nido's own client holds the same")
        (is (nil? (:wrong (follower/held x))) "none of it asked for again")
        r)
      (finally (follower/stop! x) (api/disconnect conn)))))

(deftest a-new-workstream-reaches-a-follower-as-the-rows-it-adds
  (with-core #(new-workstreams! % (fn [commit] (commit)))))

(deftest one-the-engine-is-late-for-is-told-so-and-then-sent-the-rows
  (with-core
    (fn [{:keys [derivation] :as c}]
      (with-redefs [api/look-ms 20
                    policy/table (assoc-in policy/table [:follower :behind-ms] 100)]
        (let [late (fn [commit]
                     (let [held (promise) let-go (promise)
                           holder (future (locking (:lock (:engine @(:life @derivation))) (deliver held true) @let-go))]
                       @held
                       (try (commit) (Thread/sleep 400)
                            (finally (deliver let-go true) @holder))))]
          (is (some #{:behind} (:sent (new-workstreams! c late)))))))))

(deftest one-that-is-written-to-too-slowly-goes-on-where-it-was-cut-off
  (with-core
    (fn [{:keys [store derivation] :as c}]
      (let [send-text! @#'api/send-text! held? (atom false) let-go (promise) commits (atom 0)
            server #(:server @(:life @derivation))
            both-follow? #(= 2 (count @(:subs (server))))
            ;; a step is sent under the server's lock: with that free again, all of the last one was
            all-sent? #(and (= (store/position store) (get-in (engine/value (:engine (server))) [:state :pos]))
                            (locking (:lock (server)) true))]
        ;; a queue of half the commits: it is full whichever message the writer is held at
        (with-redefs [serve/defaults (assoc @#'serve/defaults :queue 4)
                      api/send-text! (fn [w ^String text]
                                       (when (and @held? (.contains text ":type")) (deref let-go 60000 nil))
                                       (send-text! w text))]
          (let [{:keys [sent]} (new-workstreams! c (fn [commit]
                                                     (is (eventually both-follow?))
                                                     (reset! held? true)
                                                     (commit)
                                                     (when (= 2 (swap! commits inc))
                                                       (is (eventually all-sent?) "no step waits for one that is not written to")
                                                       (deliver let-go true))))]
            (is (some #{:cut-off} sent) (str "sent " sent))))))))

(deftest a-follower-is-told-that-memory-halted-the-engine-and-not-that-it-is-behind
  (with-core
    (fn [{:keys [sock submit! start!] :as c}]
      (open! submit! "nido/ws-a")
      (let [guard! guard/guard armed (promise) before (System/currentTimeMillis)]
        (with-redefs [guard/guard (fn [opts] (let [g (guard! (assoc opts :backoff-ms 0))] (deliver armed (assoc g :trip! (:on-trip opts))) g))
                      policy/table (assoc-in policy/table [:derivation :guard-ms] 20)]
          (start!)
          (let [x (follower/follow! {:socket (constantly sock) :rel :ws-state :where {}})
                halted? #(let [{:keys [state why at]} (:standing (follower/held x))]
                           (and (= :failed state) (= "memory over budget halted the engine" why) (<= before at)))]
            (try
              (is (eventually #(holds-the-engine-s? c x :ws-state {})))
              (let [rows (:rows (follower/held x))]
                ;; no collection is known to have left room, so it stays halted
                (with-redefs [guard/after-collection-mb (constantly nil)]
                  (let [{:keys [tripped trip!]} (deref armed 20000 nil)]
                    (reset! tripped true)
                    (trip!))
                  (is (eventually halted?) "with nothing committed since")
                  (let [since (:at (:standing (follower/held x)))]
                    (submit! "nido/ws-a" {:command :retract-unit-goal :unit "u"})
                    (Thread/sleep 200)
                    (is (halted?) "nor behind once something is")
                    (is (= since (:at (:standing (follower/held x)))) "since when it halted"))
                  (is (= rows (:rows (follower/held x))) "the rows it had stand")
                  (is (int? (:at (follower/held x)))))
                (with-redefs [guard/after-collection-mb (constantly 0)]
                  (is (eventually #(holds-the-engine-s? c x :ws-state {})) "current once it runs again")))
              (finally (follower/stop! x)))))))))

(deftest a-follower-is-told-how-far-the-making-is-and-is-served-no-half-of-it
  (with-core
    (fn [{:keys [sock store submit! start! derivation] :as c}]
      (dotimes [i 12] (open! submit! (str "nido/ws-" i)))
      (let [step! engine/step! at (atom 10) told (atom [])
            head (store/position store)
            x (promise)]
        (with-redefs [engine/step! (fn [e & more]
                                     (while (and @at (<= @at (get-in (engine/value e) [:state :pos]))) (Thread/sleep 5))
                                     (apply step! e more))
                      policy/table (assoc-in policy/table [:derivation :batch] 5)]
          (start!)
          (deliver x (follower/follow! {:socket (constantly sock) :rel :board :where {}
                                        :on-change #(when (realized? x) (swap! told conj (follower/held @x)))}))
          (try
            (is (eventually #(= {:state :making :done (quot 1000 head)} (:standing (follower/held @x)))) "how far, while it stands still")
            (is (= {} (:rows (follower/held @x))) "nothing of a log half read")
            (reset! at 20)
            (is (eventually #(= {:state :making :done (quot 2000 head)} (:standing (follower/held @x)))))
            (reset! at nil)
            (is (eventually #(holds-the-engine-s? c @x :board {})))
            (is (every? (comp empty? :rows) (filter #(= :making (:state (:standing %))) @told)))
            (is (= 12 (count (:rows (follower/held @x)))))
            (testing "and why it failed, while the engine waits to start again"
              (with-redefs [engine/step! (fn [& _] {:failed {:pos 1 :rel :ws-state :rule :threw :why "on purpose"} :applied []})]
                (binding [*err* (java.io.StringWriter.)]
                  (notices! submit! "nido/ws-0" 1)
                  (is (eventually #(let [{:keys [state why]} (:standing (follower/held @x))] (and (= :failed state) (re-find #"on purpose" why))))))))
            (is (= 12 (count (:rows (follower/held @x)))) "the rows it had stand")
            (is (eventually #(holds-the-engine-s? c @x :board {})))
            (finally (follower/stop! @x))))))))
