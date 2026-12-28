(ns nido.core.landing-test
  "The landing queue: its rules (`nido.core.landing`), and what the core decides, folds and keeps of
   it, read through the facts as a core that starts again reads them."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.core.buffer :as b]
            [nido.core.domain :as d]
            [nido.core.facts :as facts]
            [nido.core.fold :as fold]
            [nido.core.landing :as l]
            [nido.core.policy :as policy]
            [nido.core.reconcile :as reconcile]))

(defn- steps-owed
  "What `l/owed` answers where no upgrade waits for anything."
  [states now]
  (l/owed states now (constantly true)))

(def cap (policy/of [:landing :max-interruptions]))

(defn- interrupted [& [cause]]
  {:outcome :interrupted :cause (or cause :died) :words "it died" :ms {}})
(def needs-work {:outcome :needs-work :cause :tests-red :words "two tests fail" :ms {:tests 5}})
(defn- landed [c] {:outcome :landed :commit c :flaky [{:ns "a" :test "t"}] :ms {:tests 7}})

;; ── the rules ────────────────────────────────────────────────────────────────

(def waiting {:unit "u" :place 7 :step :waiting :interrupted 0})

(defn- moves [q & es] (reduce l/transition q es))

(deftest a-change-moves-through-its-steps-and-keeps-its-place
  (let [ready   (moves waiting {:event :started :step :prepare} {:event :prepared :onto "m1" :tip "t1"})
        landing (moves ready {:event :started :step :land})
        pushing (moves landing {:event :push-admitted :commit "c"})]
    (is (= {:unit "u" :place 7 :step :ready :interrupted 0 :onto "m1" :tip "t1"} ready))
    (is (= [:landing :pushing "c"] [(:step landing) (:step pushing) (:pushing pushing)]))
    (is (= {:refused :landing-step-does-not-follow} (l/transition waiting {:event :started :step :land}))
        "an unprepared change is never landed")
    (is (every? #(= 7 (:place %)) [ready landing pushing]))))

(deftest an-interruption-waits-longer-each-time-and-then-asks
  (let [once  (fn [q at] (moves q {:event :started :step :prepare} {:event :ended :outcome (interrupted) :at at}))
        q1    (once waiting 0)
        q2    (once q1 0)]
    (is (= [:waiting 1 60000 "it died"] ((juxt :step :interrupted :retry-at :words) q1)))
    (is (= 120000 (:retry-at q2)) "the delay doubles")
    (let [asked (nth (iterate #(once % 0) waiting) cap)]
      (is (= [:asks-person cap] ((juxt :step :interrupted) asked)))
      (is (= [:waiting 0] ((juxt :step :interrupted) (moves asked {:event :requeued})))))
    (testing "sent back to be prepared again: no delay, and the count stands"
      (let [q (moves q1 {:event :started :step :prepare} {:event :prepared :onto "m" :tip "t"}
                     {:event :started :step :land} {:event :prepare-again :words "main moved"})]
        (is (= [:waiting 1 nil "main moved"] ((juxt :step :interrupted :retry-at :words) q)))
        (is (= ["t" nil] ((juxt :tip :onto) q)) "it prepares again the revision it started with")))
    (testing "an interrupted attempt keeps the revision it started with"
      (let [q (moves waiting {:event :started :step :prepare} {:event :prepared :onto "m" :tip "t"}
                     {:event :started :step :land} {:event :ended :outcome (interrupted) :at 0})]
        (is (= ["t" nil] ((juxt :tip :onto) q)))))))

(deftest no-preparation-starts-before-the-delay-is-over
  ;; [interruption-requeued-with-backoff]
  (let [q     (moves waiting {:event :started :step :prepare} {:event :ended :outcome (interrupted) :at 1000})
        start #(l/transition q {:event :started :step :prepare :now %})]
    (is (= {:refused :landing-backing-off :until 61000} (start 1001) (start 60999)))
    (is (= [:preparing nil] ((juxt :step :retry-at) (start 61000))))))

(deftest only-the-outcome-decides
  (let [p (moves waiting {:event :started :step :prepare})
        end #(dissoc (moves p {:event :ended :outcome (assoc % :words %2) :at 0}) :words)]
    (is (= (end needs-work "a") (end needs-work "refused; try again later")))
    (is (= :needs-work (:step (end needs-work "x"))))
    (is (= {:refused :landing-step-does-not-follow}
           (l/transition (moves p {:event :ended :outcome needs-work :at 0}) {:event :ended :outcome needs-work :at 0}))
        "an attempt ends once")))

(deftest a-cut-off-push-stays-named-until-origin-was-read
  (let [q (moves waiting {:event :started :step :prepare} {:event :prepared :onto "m" :tip "t"}
                 {:event :started :step :land} {:event :push-admitted :commit "c"}
                 {:event :ended :outcome (interrupted) :at 0})]
    (is (= [:waiting "c"] ((juxt :step :pushing) q)))
    (is (nil? (:pushing (moves q {:event :push-refused}))))))

(defn- st [& [q m]]
  (merge {:units {"u" {:id "u" :status :open :held? false :unknowns #{} :session {:status :ready}}}
          :jobs {} :operator-asks {} :queued-landing (when q (merge waiting q))} m))

(deftest the-queue-owes-its-steps-in-land-order
  (is (= ["b" "a"] (map :ws (l/queue {"a" (st {:place 9}) "b" (st {:place 2}) "c" (st)}))))
  (testing "preparations side by side, up to the bound, in order"
    (is (= [["a" :prepare] ["b" :prepare] ["c" :prepare]]
           (map (juxt :ws :step) (steps-owed (into {} (for [[w p] [["d" 4] ["a" 1] ["c" 3] ["b" 2]]] [w (st {:place p})])) 0)))))
  (testing "work behind a change that cannot go on still lands"
    (let [states {"a" (st {:place 1 :step :needs-work}) "b" (st {:place 2 :step :asks-person})
                  "c" (st {:place 3 :retry-at 50}) "d" (st {:place 4 :step :ready}) "e" (st {:place 5 :step :ready})}]
      (is (= [{:ws "d" :unit "u" :step :land}] (steps-owed states 10)) "one landing, the earliest ready")
      (is (= 50 (l/next-due states 10)))
      (is (some #{{:ws "c" :unit "u" :step :prepare}} (steps-owed states 50)) "its backoff over, it is prepared")))
  (testing "a change still being prepared keeps no ready one behind it waiting"
    (is (= [{:ws "b" :unit "u" :step :land}]
           (steps-owed {"a" (st {:place 1 :step :preparing}) "b" (st {:place 2 :step :ready})} 0))))
  (testing "nothing starts on a unit somebody holds"
    (let [none #(is (= [] (steps-owed {"a" %} 0)))]
      (none (assoc-in (st {}) [:units "u" :held?] true))
      (none (assoc-in (st {}) [:units "u" :unknowns] #{"k"}))
      (none (assoc-in (st {}) [:units "u" :session :status] :none))
      (none (st {} {:jobs {"j" {:id "j" :unit "u" :status :running}}}))
      (none (st {} {:operator-asks {"q" {:status :open :concerns "u"}}})))))

(deftest a-queued-change-moves-on-by-itself-or-is-said-not-to
  (doseq [[step on?] {:waiting true :preparing true :ready true :landing true :pushing true
                      :needs-work false :asks-person false}]
    (is (= on? (l/moves-on? (st {:step step}))) step))
  (is (false? (l/moves-on? (st))) "nothing queued")
  (is (false? (l/moves-on? (assoc-in (st {}) [:units "u" :unknowns] #{"k"}))) "its unit can start nothing"))

(deftest one-landing-in-the-lane-at-a-time
  (let [lane {"j" {:id "j" :unit nil :status :running
                   :machine {:state :starved :requests [{:resource "merge-lane" :amount 1}]}}}]
    (is (= [] (steps-owed {"a" (st {:step :ready}) "b" (st nil {:jobs lane})} 0)) "a Job waiting for it counts")
    (is (= 1 (count (steps-owed {"a" (st {:step :ready})
                             "b" (st nil {:jobs (assoc-in lane ["j" :machine :state] :succeeded)})} 0))))))

(deftest the-upgrade-is-combined-and-waits-for-a-quiet-queue
  (let [a {:commit "a" :at 10 :place 1 :dashboard-only true} b {:commit "b" :at 20 :place 2 :dashboard-only false}
        c {:commit "c" :at 25 :place 3 :dashboard-only false}
        owing (fn [& ls] {"x" {:unpaid-landings (vec ls)}})
        owed (fn [& ls] (l/upgrade-owed (apply owing ls)))
        due  (fn [ls step now ready?] (:commit (l/upgrade-due (assoc (apply owing ls) "q" (st {:step step})) now ready?)))
        made (fn [ls now ready?] (:commit (l/preparation-due (apply owing ls) now ready?)))
        bound (policy/of [:landing :upgrade-after-ms])
        always (constantly true) never (constantly false)]
    (is (= {:commit "b" :since 10 :dashboard-only false} (owed b a)) "the newest commit, waiting since the oldest")
    (is (= "a" (due [a] :landing 11 never)) "the dashboard's move is due at once, and goes on from nothing")
    (doseq [s [:preparing :ready :landing :pushing]]
      (is (nil? (due [a b] s 30 always)) s))
    (is (= "b" (due [a b] :waiting 30 always)))
    (is (= "b" (due [a b] :landing (+ 10 bound) always)) "a busy queue does not keep it waiting")
    (testing "a full one goes only to a release that has what it goes on from"
      (is (nil? (due [a b] :waiting 30 never)))
      (is (nil? (due [a b] :waiting (+ 10 bound) never)) "however long it waited")
      (is (nil? (due [b c] :waiting 30 #{"b"})) "with a quiet queue it waits for the newest")
      (is (= "b" (due [b c] :landing (+ 20 bound) #{"b"})) "past the bound the newest that has it goes")
      (is (= #{"a" "b"} (l/stands-for (owing a b c) "b")) "paying what main took up to it, and no more")
      (is (nil? (due [(assoc b :failed? true) c] :landing (+ 20 bound) #{"b"})) "but not one that failed"))
    (testing "which is made as soon as the upgrade is owed"
      (is (= "b" (made [a b] 30 never)))
      (is (nil? (made [a b] 30 always)))
      (is (nil? (made [a] 30 never)) "the dashboard's move needs none")
      (is (= "c" (made [b c] 30 #{"b"})))
      (is (= "b" (made [a b] (+ 10 bound) never)) "past the bound too")
      (is (nil? (made [b c] (+ 20 bound) #{"b"})) "but not while an upgrade is due"))
    (is (nil? (owed (assoc b :failed? true))) "one that failed is not tried again")
    (is (= "c" (:commit (owed (assoc b :failed? true) {:commit "c" :at 30 :place 3 :dashboard-only true}))) "until a newer landing joins it")
    (is (nil? (owed (assoc b :place 9 :failed? true) (assoc a :place 5 :at 40)))
        "an older landing recorded after the failure is no newer one")
    (is (= "c" (:commit (owed (assoc b :place 9 :failed? true) (assoc a :place 5 :at 40) {:commit "c" :at 50 :place 12}))))
    (is (= [] (steps-owed {"q" (st {:step :ready}) "x" {:unpaid-landings [a]}} 30)) "no landing starts while one is due")
    (is (= 1 (count (steps-owed {"q" (st {:step :ready}) "x" {:unpaid-landings [b]}} 30))))))

;; ── through the core ─────────────────────────────────────────────────────────

(def ^:private rows (atom nil))

(defn- refold
  "The state the facts of `txs` ([position events] in order) fold to, as a core that starts folds them;
   less the rows `unwritten?` says the release that wrote them had no fact for."
  [txs & [unwritten?]]
  (let [blobs (atom {})
        put   (fn [v] (let [k (str "b" (count @blobs))] (swap! blobs assoc k v) k))
        all   (loop [ctx {} txs txs out []]
                (if-let [[tx events] (first txs)]
                  (let [{:keys [ctx rows]} (facts/translate ctx "p/w" tx events put)]
                    (recur ctx (rest txs)
                           (into out (map-indexed (fn [i [f r]] (assoc r :f f :ws "p/w" :tx tx :i i)) rows))))
                  out))]
    (reset! rows all)
    (binding [fold/*fetch* #(get @blobs %)]
      (fold/state (reduce fold/add nil (remove (or unwritten? (constantly false)) all))))))

(defn- unnamed
  "State `s` with its inbox, and what each Job heard of it, read as what it holds: an item is named by
   the row it was heard from in one fold and by its ordinal in the other."
  [s]
  (let [held #(frequencies (map (fn [i] (dissoc i :id)) (vals %)))]
    (-> (update s :inbox held)
        (update :jobs update-vals #(cond-> % (:hears %) (update :hears held))))))

(defn- play
  "`commands` decided in order from nothing, each stamped as the writer stamps it: {:state :refused}.
   A preparation that names no time of its own starts once its change's delay is over, as the
   dispatcher starts it, and the clock runs on from there. Every step is checked to break no invariant and to be what its facts fold to."
  [commands]
  (let [[s txs refused]
        (reduce (fn [[s txs refused late] c]
                  (let [tx    (inc (count txs))
                        due   (when (= :prepare (:landing c)) (get-in s [:queued-landing :retry-at]))
                        late  (max late (- (or due 0) (* 1000 tx)))
                        [s' es why] (d/step s (merge {:now (+ late (* 1000 tx)) :position tx :stream "p/w"} c))]
                    (is (empty? (d/violations s')) (pr-str c))
                    [s' (conj txs [tx (vec es)]) (conj refused (:reason why)) late]))
                [d/empty-state [] [] 0] commands)
        back (refold (remove (comp empty? second) txs))]
    (is (= (unnamed s) (unnamed back)) "the facts fold to the state the events did")
    {:state s :refused refused}))

(defn- open [u] [{:command :open-unit :unit u :project "p" :goal "g"}
                 {:command :record-provision-outcome :unit u :attempt (str "p" u) :want :up :outcome :done :cwd (str "/w/" u)}])
(def begun
  (into [{:command :create-workstream :identity {:project :p :external-refs [] :created-at "t"}
          :binding {:qa nil :landing :push-main}}]
        (open "u")))
(def land {:command :give-grant :grant :merge :by "person"})
(defn- start [job step & [u]]
  {:command :start-job :job job :unit (or u "u") :landing step
   :spec {:executor :command :argv ["bb" "step"] :cwd "/elsewhere" :job-type (if (= :land step) :landing :landing-prepare)}})
(defn- prepared [job & [u]] {:command :record-landing-prepared :unit (or u "u") :job job :onto "m" :tip "t"})
(defn- end [job o & [u]] {:command :end-landing :unit (or u "u") :job job :outcome o})
(defn- exit [job & [o]] {:command :record-outcome :job job :outcome (or o :completed)})
(defn- admit [job] {:command :admit-job :job job})
(def to-landing [land (start "p1" :prepare) (admit "p1") (prepared "p1") (exit "p1") (start "l1" :land) (admit "l1")])
(def push {:command :admit-push :unit "u" :job "l1" :commit "c"})

(defn- heard [s] (remove #{:unit-ready} (map :kind (vals (:inbox s)))))
(defn- ledger [s] (map :kind (:ledger s)))
(defn- last-entry
  "The newest :landing entry the rows just folded hold."
  []
  (last (filter #(= :landing (:kind %)) @rows)))

(deftest a-land-queues-the-change-and-wakes-nobody
  (let [{s :state} (play (concat begun [land]))]
    (is (= {:unit "u" :place 4 :step :waiting :interrupted 0} (:queued-landing s)) "its place is its Land's commit")
    (is (empty? (heard s)))
    (is (contains? (:grants s) :merge)))
  (testing "of several units, the earliest opened the landing order lets go"
    (let [two (concat begun (open "a"))]
      (is (= "u" (get-in (play (concat two [land])) [:state :queued-landing :unit])))
      (is (= "a" (get-in (play (concat two [{:command :set-landing-order :pairs [["a" "u"]]} land]))
                         [:state :queued-landing :unit])))))
  (testing "a project that lands by pull request is directed as it was"
    (let [{s :state} (play (concat (assoc-in (vec begun) [0 :binding :landing] :pr-auto) [land]))]
      (is (nil? (:queued-landing s)))
      (is (= [:landing-granted] (heard s))))))

(deftest a-queued-change-is-never-put-behind-an-unmerged-unit
  (let [two     (concat begun (open "a"))
        behind  {:command :set-landing-order :pairs [["a" "u"]]}
        refusal (fn [cs c] (last (:refused (play (concat two cs [c])))))]
    (doseq [n (range 1 (inc (count to-landing)))]
      (is (= :order-puts-a-landing-after-unmerged (refusal (take n to-landing) behind)) n))
    (is (nil? (refusal to-landing {:command :set-landing-order :pairs [["u" "a"]]})) "it may still go first")
    (testing "one that needs work may be, and is queued again only once that unit has merged"
      (let [sent-back [land (start "p1" :prepare) (admit "p1") (end "p1" needs-work) (exit "p1") behind]
            {s :state r :refused} (play (concat two sent-back))]
        (is (nil? (last r)))
        (is (= {:reason :lands-after-unmerged :unit "u" :waits-on ["a"]}
               (nth (d/step s {:command :queue-landing :unit "u"}) 2)))
        (is (= :waiting (get-in (play (concat two sent-back [{:command :record-merge :unit "a"}
                                                             {:command :queue-landing :unit "u"}]))
                                [:state :queued-landing :step])))))))

(deftest a-change-lands-without-a-turn
  (let [{s :state r :refused}
        (play (concat begun to-landing [push (assoc (end "l1" (landed "c")) :dashboard-only? true) (exit "l1")]))]
    (is (every? nil? r))
    (is (nil? (:queued-landing s)))
    (is (= :merged (get-in s [:units "u" :status])))
    (is (empty? (:grants s)) "the merge spends the grant")
    (is (:closed? s))
    (is (= [:unit-merged] (heard s)) "nothing was heard of it but its merge")
    (is (= [{:commit "c" :at 12000 :place 11 :dashboard-only true}] (:unpaid-landings s)))
    (is (empty? (:pushes s)))
    (is (= "/w/u" (get-in s [:jobs "l1" :spec :cwd])) "it lands from its unit's own session")
    (is (= [{:resource "merge-lane" :amount 1}]
           (filter #(= "merge-lane" (:resource %)) (get-in s [:jobs "l1" :machine :requests]))))
    (is (not-any? #(= "merge-lane" (:resource %)) (get-in s [:jobs "p1" :machine :requests])))
    (is (every? #(pos-int? (get-in s [:jobs % :machine :timeouts :budget])) ["l1" "p1"]))
    (is (= :landed (:step (last-entry)))))
  (testing "a workstream with another unit open stays open, and only what landed merged"
    (let [{s :state} (play (concat begun (open "v") to-landing [push (end "l1" (landed "c"))]))]
      (is (= [:merged :open false] [(get-in s [:units "u" :status]) (get-in s [:units "v" :status]) (:closed? s)])))))

(deftest the-record-is-closed-in-the-landings-own-commit-or-not-at-all
  ;; [landing-closes-the-record-with-its-workstream]
  (let [ends   (assoc (end "l1" (landed "c")) :close {:outcome :between-phases :design {:seq 3}})
        closed (fn [evs] (keep #(when (= :closed (get-in % [:row :kind])) (edn/read-string (:content %))) evs))
        before (:state (play (concat begun to-landing [push])))]
    (let [[s evs] (d/step before ends)]
      (is (= [{:format :closed :outcome :between-phases :design {:seq 3}}] (closed evs)))
      (is (some #(= :workstream-closed (:event %)) evs))
      (is (= [true :between-phases] ((juxt :closed? :closed-as) s)))
      (is (= [:landing :closed] (ledger s)))
      (is (apply distinct? (map :seq (:ledger s)))))
    (testing "a unit opened while the landing was being recorded leaves both open"
      (let [[s evs] (d/step (:state (play (concat begun to-landing [push] (open "v")))) ends)]
        (is (empty? (closed evs)))
        (is (= [:merged false [:landing]] [(get-in s [:units "u" :status]) (:closed? s) (ledger s)]))))
    (testing "one that did not land closes nothing"
      (is (empty? (closed (second (d/step before (assoc (end "l1" {:outcome :interrupted :cause :unreadable :words "w" :ms {}})
                                                        :close {:outcome :done})))))))
    (is (= :close-outcome-is-a-keyword (:reason (nth (d/step before (assoc ends :close {:outcome "done"})) 2))))))

(deftest no-other-append-closes-the-record-of-a-queued-change
  ;; [landing-closes-the-record-with-its-workstream]
  (let [append (fn [s kind] (d/step s {:command :append-entry :after (d/latest-seq s) :row {:kind kind :at "t" :ext "edn"}
                                       :content (pr-str {:format kind :outcome :done})}))
        why    (fn [cs] (:reason (nth (append (:state (play cs)) :closed) 2)))
        steps  (conj to-landing push)]
    (doseq [n (range 1 (inc (count steps)))]
      (is (= :a-queued-change-closes-its-record-by-landing (why (concat begun (take n steps)))) n))
    (is (= :a-queued-change-closes-its-record-by-landing
           (why (concat begun [land (start "p1" :prepare) (admit "p1") (end "p1" needs-work) (exit "p1")])))
        "one that waits for its work included")
    (is (nil? (nth (append (:state (play (concat begun to-landing))) :note) 2)) "any other entry is appended")
    (testing "with no change queued, the entry is its author's"
      (is (nil? (why begun)))
      (is (nil? (why (concat begun (take 5 to-landing) [{:command :spend-grant :grant :merge}]))) "taken out of the queue")
      (is (nil? (why (concat begun (open "v") to-landing [push (end "l1" (landed "c"))]))) "landed, another unit open"))))

(deftest work-it-needs-is-the-conductors-and-is-refused-on-the-record
  (let [cs (concat begun [land (start "p1" :prepare) (admit "p1") (end "p1" needs-work) (end "p1" needs-work) (exit "p1")])
        {s :state r :refused} (play cs)]
    (is (= :landing-step-does-not-follow (nth r 7)) "a second ending is refused")
    (is (= :needs-work (get-in s [:queued-landing :step])))
    (is (= [:landing-needs-work] (heard s)))
    (is (= {:unit "u" :cause :tests-red :words "two tests fail"}
           (select-keys (first (filter #(= :landing-needs-work (:kind %)) (vals (:inbox s)))) [:unit :cause :words])))
    (is (= [:landing] (ledger s)))
    (is (= :refused (:step (last-entry))))
    (is (= 1 (count (get-in s [:units "u" :landing-refusals]))))
    (testing "queued again it keeps its place"
      (let [{s :state} (play (concat cs [{:command :queue-landing :unit "u"}]))]
        (is (= [4 :waiting] ((juxt :place :step) (:queued-landing s))))))))

(defn- last-landing-content
  "The content of the :landing entry the last of `commands` appends."
  [commands]
  (let [{s :state} (play (butlast commands))
        tx         (count commands)
        [_ events] (d/step s (merge {:now (* 1000 tx) :position tx :stream "p/w"} (last commands)))]
    (some #(when (= :landing (get-in % [:row :kind])) (:content %)) events)))

(defn- interrupt-times
  "The commands interrupting the queued change `n` times, each attempt ending silently."
  [n]
  (mapcat (fn [i] [(start (str "x" i) :prepare) (admit (str "x" i)) (exit (str "x" i) :failed)]) (range n)))

(deftest an-attempt-that-says-nothing-is-an-interruption-and-no-refusal
  (let [{s :state r :refused} (play (concat begun [land] (interrupt-times 2)))]
    (is (every? nil? r))
    (is (= [:waiting 2] ((juxt :step :interrupted) (:queued-landing s))))
    (is (empty? (heard s)) "nobody is woken")
    (is (nil? (get-in s [:units "u" :landing-refusals])))
    (is (not-any? :ended-under-merge? (vals (:jobs s))))
    (is (= :interrupted (:step (last-entry))))
    (is (= {:prepare 1000} (:ms (edn/read-string (last-landing-content (concat begun [land] (interrupt-times 1))))))
        "timed by the core, its process having said nothing"))
  (testing "an opening decided before its delay is over, however old the state it was read from, starts nothing"
    (let [{s :state} (play (concat begun [land] (interrupt-times 1)))
          due        (get-in s [:queued-landing :retry-at])
          at         (fn [now] (d/step s (assoc (start "p2" :prepare) :now now :position 20 :stream "p/w")))]
      (is (= [s {:reason :landing-backing-off :step :waiting :until due}] ((juxt first last) (at (dec due)))))
      (is (= :preparing (get-in (first (at due)) [:queued-landing :step])))))
  (testing "its time limit, and a person taking the unit over, interrupt it too"
    (let [over (* 1000 1000 1000)
          {s :state} (play (concat begun [land (start "p1" :prepare) (admit "p1")
                                          {:command :expire-job :job "p1" :clock :budget :now over}]))]
      (is (= [:waiting 1] ((juxt :step :interrupted) (:queued-landing s))))
      (is (= "The attempt ran past its time limit." (get-in s [:queued-landing :words])))))
  (testing "a step the machine can never run is the person's at once, with what it asks and what there is"
    (let [why "it asks 40.0G and this host has 23.5G"
          {s :state} (play (concat begun [land (start "p1" :prepare)
                                          {:command :expire-job :job "p1" :clock :never-fits :why why :now 5000}]))
          [ask & more] (d/awaiting-person s)]
      (is (= [:asks-person 1 nil] ((juxt :step :interrupted :retry-at) (:queued-landing s))))
      (is (= [:landing-interrupted nil] [(:kind ask) more]))
      (is (str/includes? (get-in ask [:content :explored]) why))
      (is (str/includes? (get-in ask [:content :question]) "more of the machine than it will ever have"))
      (is (str/includes? (last-landing-content (concat begun [land (start "p1" :prepare)
                                                              {:command :expire-job :job "p1" :clock :never-fits :why why :now 5000}]))
                         ":never-fits"))))
  (testing "a person taking the unit over interrupts it too"
    (let [{s :state} (play (concat begun to-landing [{:command :hold-unit :unit "u"}]))]
      (is (= :waiting (get-in s [:queued-landing :step])))
      (is (empty? (heard s))))))

(deftest a-takeover-discards-what-a-landing-step-reports
  ;; [held-job-report-is-discarded]
  (let [report  {:command :record-outcome :job "l1" :attempt 1 :outcome :failed :output {:outcome "late"}}
        running (concat begun to-landing [{:command :record-attempt :job "l1" :attempt 1 :enclosure "e" :now 1
                                           :bound {:launcher {:pid 1}}}])
        after   (fn [cancel] (get-in (play (concat running [cancel report])) [:state :jobs "l1"]))
        held    (after {:command :hold-unit :unit "u"})]
    (is (= [:cancelled 1 nil] ((juxt :status :exited :output) held))
        "its exit is recorded, and its report is not")
    (is (= {:outcome "late"} (:output (after {:command :spend-grant :grant :merge})))
        "a landing cancelled any other way keeps it")))

(deftest a-step-the-core-s-restart-cut-off-is-tried-again-by-the-queue
  ;; [silent-landing-job-is-interrupted] [effects-recorded-before-attempted-unknown-on-recovery]
  (let [record  (fn [job] {:command :record-attempt :job job :attempt 1 :enclosure "e" :now 1
                           :bound {:launcher {:pid 1}}})
        reaped  (fn [st]
                  (let [sent (atom [])]
                    (reconcile/reap! {:states (constantly {"p/ws" st}) :submit #(swap! sent conj %)
                                      :alive? (constantly false) :live (constantly {:live #{}})
                                      :kept (fn [_ _] nil) :retry-ms 1})
                    (is (= 1 (count @sent)))
                    (let [[s _ refused] (d/step st (assoc (:command (first @sent)) :now 20000))]
                      (is (nil? refused))
                      s)))]
    (doseq [[what cs pushing] [["preparing" [land (start "p1" :prepare) (admit "p1") (record "p1")] nil]
                               ["landing"   (concat to-landing [(record "l1")]) nil]
                               ["pushing"   (concat to-landing [(record "l1") push]) "c"]]]
      (testing what
        (let [s (reaped (:state (play (concat begun cs))))
              q (:queued-landing s)]
          (is (= [:waiting 1 pushing] ((juxt :step :interrupted :pushing) q)))
          (is (empty? (get-in s [:units "u" :unknowns])) "the next attempt reads what it did for itself")
          (is (empty? (heard s)) "nobody is woken")
          (is (= [{:ws "p/ws" :unit "u" :step :prepare}] (steps-owed {"p/ws" s} (:retry-at q)))))))))

(deftest at-the-cap-the-person-is-asked-once
  (let [cs (concat begun [land] (interrupt-times cap))
        {s :state} (play cs)
        ask (first (d/awaiting-person s))
        answer #(play (concat cs [{:command :answer-operator-ask :ask (:id ask) :by :person :answer %}]))]
    (is (= :asks-person (get-in s [:queued-landing :step])))
    (is (= (get-in s [:grants :merge :occurrence]) (get-in s [:units "u" :landing-asked-under]))
        "its failed landing is marked with the Land it failed under")
    (is (= 1 (count (d/awaiting-person s))))
    (is (empty? (heard s)))
    (is (= [d/landing-again d/landing-sent-back] (map :option (get-in ask [:content :options]))))
    (testing "sending the workstream back closes the question only by naming it"
      (let [sent (fn [asks] {:command :send-back :after (d/latest-seq s) :asks asks :reason "r"
                             :merge-occurrence (get-in s [:grants :merge :occurrence])
                             :row {:kind :sent-back :at "t" :ext "edn"} :content "{}"})
            [same events why] (d/step s (sent []))
            [s2 named r] (d/step s (sent [(:id ask)]))]
        (is (= {:reason :landing-ask-not-named :ask (:id ask)} (select-keys why [:reason :ask])))
        (is (= [s nil] [same events]) "refused whole")
        (is (nil? r))
        (is (nil? (:queued-landing s2)))
        (is (= :withdrawn (get-in s2 [:operator-asks (:id ask) :status])))
        (is (= ["r"] (map :reason (filter #(= :operator-ask-withdrawn (:event %)) named)))
            "withdrawn once, for the reason the command carries")
        (is (nil? (last (:refused (play (concat cs [(sent [(:id ask)])]))))) "and a core that starts again reads the same")))
    (testing "try again keeps its place and starts the count again"
      (let [{s :state} (answer d/landing-again)]
        (is (= [4 :waiting 0] ((juxt :place :step :interrupted) (:queued-landing s))))
        (is (empty? (heard s)))))
    (testing "try again with the person's comment, as the dashboard renders it, is still try again"
      (let [said (str "1. " (get-in ask [:content :question]) " — " d/landing-again "\n"
                      "   The person's comment on question 1:\n     The network is back.")
            {s :state} (answer said)]
        (is (= [4 :waiting 0] ((juxt :place :step :interrupted) (:queued-landing s))))
        (is (contains? (:grants s) :merge))
        (is (empty? (heard s)))))
    (testing "any other answer takes it out of the queue with the grant, and the conductor hears it"
      (doseq [a [d/landing-sent-back "drop the second half first"
                 (str "1. " (get-in ask [:content :question]) " — " d/landing-sent-back "\n"
                      "   The person's comment on question 1:\n     " d/landing-again)]
              :let [{s :state} (answer a)]]
        (is (nil? (:queued-landing s)))
        (is (empty? (:grants s)))
        (is (= [:ask-answered] (heard s)))))))

(deftest a-change-leaves-the-queue-at-any-step-before-its-push
  (let [back {:command :spend-grant :grant :merge}]
    (doseq [[n cs] {:waiting [land] :preparing [land (start "p1" :prepare) (admit "p1")]
                    :ready (take 5 to-landing) :landing to-landing}
            :let [{s :state r :refused} (play (concat begun cs [back]))]]
      (is (every? nil? r) n)
      (is (nil? (:queued-landing s)) n)
      (is (empty? (:grants s)) n)
      (is (not-any? #(= :running (:status %)) (vals (:jobs s))) n)
      (is (empty? (heard s)) n))
    (testing "a withdrawn change's push is not admitted"
      (is (= :not-granted (last (:refused (play (concat begun to-landing [back push])))))))
    (testing "not while its push is begun and unanswered, whatever became of the attempt"
      (is (= :push-begun (last (:refused (play (concat begun to-landing [push back]))))))
      (is (= :push-begun (last (:refused (play (concat begun to-landing [push (exit "l1" :failed) back]))))))
      (is (= :push-begun (last (:refused (play (concat begun to-landing [push (exit "l1" :failed)
                                                                          {:command :retract-unit-goal :unit "u"}])))))
          "nor by its unit leaving off")
      (let [{s :state r :refused}
            (play (concat begun to-landing [push {:command :record-push-refused :unit "u" :job "l1" :commit "c"} back]))]
        (is (nil? (last r)) "once origin is read not to hold it, it may be")
        (is (nil? (:queued-landing s)))))
    (testing "sending back takes it out in the commit that records why"
      (let [sent {:command :send-back :after 0 :asks [] :reason "r" :merge-occurrence 1
                  :row {:kind :sent-back :at "t" :ext "edn"} :content "{}"}
            {s :state} (play (concat begun [land sent]))]
        (is (nil? (:queued-landing s)))
        (is (empty? (:grants s)))
        (is (= :push-begun (last (:refused (play (concat begun to-landing [push sent]))))))
        (testing "and one that read no Land, or another, is refused whole while a change is queued under this one"
          (doseq [stale [nil 7]
                  :let [{s :state r :refused} (play (concat begun [land (assoc sent :merge-occurrence stale)]))]]
            (is (= :landing-granted-since (last r)))
            (is (= :waiting (get-in s [:queued-landing :step])))
            (is (empty? (ledger s)))))))
    (testing "a merge recorded another way waits for what main answered"
      (let [merge {:command :record-merge :unit "u"}]
        (is (= :push-begun (last (:refused (play (concat begun to-landing [push merge]))))))
        (let [{s :state r :refused} (play (concat begun to-landing [merge]))]
          (is (nil? (last r)))
          (is (= [nil :merged :cancelled] [(:queued-landing s) (get-in s [:units "u" :status]) (get-in s [:jobs "l1" :status])])))))))

;; ── main's closes, and the queue ─────────────────────────────────────────────

(deftest a-dismissal-takes-the-queued-change-with-it
  (let [dismiss {:command :close-workstream :stop? true :outcome :dismissed}]
    (doseq [[n cs] {:waiting [land] :preparing [land (start "p1" :prepare) (admit "p1")]
                    :ready (take 5 to-landing) :landing to-landing :asks-person (cons land (interrupt-times 5))}
            :let [{s :state r :refused} (play (concat begun cs [dismiss]))]]
      (is (nil? (last r)) n)
      (is (:closed? s) n)
      (is (nil? (:queued-landing s)) n)
      (is (empty? (:grants s)) n)
      (is (empty? (d/awaiting-person s)) n)
      (is (not-any? #(= :running (:status %)) (vals (:jobs s))) n))
    (testing "not while its push is begun and unanswered: main may hold it"
      (let [{s :state r :refused} (play (concat begun to-landing [push dismiss]))]
        (is (= :push-begun (last r)))
        (is (not (:closed? s)))
        (is (= :push-begun (get-in (d/decide (:state (play (concat begun to-landing [push]))) dismiss) [:refused :reason]))
            "decide itself refuses it, with nothing left to the step around it")))))

(deftest a-landing-that-closes-the-workstream-settles-what-waits-on-an-answer
  ;; an ask raised stops the step, so what can wait at a landing is a call no ask carries yet
  (let [asked [{:command :start-job :job "k1" :unit nil :spec {:executor :claude :instructions "go" :cwd "/w"}}
               (admit "k1")
               {:command :record-outcome :job "k1" :outcome :asked
                :call {:id "c1" :question "Which?" :explored "both" :recommendation "a"
                       :options [{:option "a" :consequence "x"} {:option "b" :consequence "y"}]}}]
        ends  [push (end "l1" (landed "c"))]
        k1    (fn [s] [(boolean (:closed? s)) (get-in s [:jobs "k1" :status])])
        {s :state r :refused} (play (concat begun to-landing asked ends))]
    (is (every? nil? r) (pr-str r))
    (is (= [true :cancelled] (k1 s)) "nobody answers on a closed workstream")
    (is (= [false :asked] (k1 (:state (play (concat begun (open "v") to-landing asked ends)))))
        "one that another unit keeps open keeps its question")))

(deftest a-spend-naming-its-giver-takes-no-other-s-land-out-of-the-queue
  (let [{s :state r :refused} (play (concat begun [land {:command :spend-grant :grant :merge :by :nido}]))]
    (is (= :granted-by-another (last r)))
    (is (= :waiting (get-in s [:queued-landing :step]))))
  (let [{s :state r :refused} (play (concat begun [land {:command :spend-grant :grant :merge :by "person"}]))]
    (is (nil? (last r)))
    (is (nil? (:queued-landing s)))))

(deftest sending-back-closes-an-ask-about-the-step-s-call-only-by-naming-it
  (let [content {:question "Which?" :explored "both" :recommendation "a"
                 :options [{:option "a" :consequence "x"} {:option "b" :consequence "y"}]}
        cs (concat begun to-landing
                   [{:command :record-outcome :job "l1" :outcome :asked :call (assoc content :id "c1")}
                    {:command :raise-operator-ask :ask "q" :binds ["l1"] :content content}])
        {s :state r :refused} (play cs)
        sent (fn [asks] {:command :send-back :after (d/latest-seq s) :asks asks :reason "r"
                         :merge-occurrence (get-in s [:grants :merge :occurrence])
                         :row {:kind :sent-back :at "t" :ext "edn"} :content "{}"})
        [same events why] (d/step s (sent []))
        [s2 named refused] (d/step s (sent ["q"]))]
    (is (every? nil? r))
    (is (= {:reason :landing-ask-not-named :ask "q"} (select-keys why [:reason :ask])))
    (is (= [s nil] [same events]) "refused whole")
    (is (nil? refused))
    (is (empty? (d/violations s2)))
    (is (nil? (:queued-landing s2)))
    (is (= [:withdrawn :cancelled] [(get-in s2 [:operator-asks "q" :status]) (get-in s2 [:jobs "l1" :status])]))
    (is (= {:refused "r"} (get-in s2 [:jobs "l1" :resolution])) "closed for the reason the command carries")
    (is (= ["r"] (map :reason (filter #(= :operator-ask-withdrawn (:event %)) named))))
    (is (nil? (last (:refused (play (concat cs [(sent ["q"])]))))) "and a core that starts again reads the same")))

(deftest a-queued-change-that-needs-somebody-stops-and-says-so
  (let [job {:command :start-job :job "t" :unit "u" :spec {:executor :fake :instructions "i"}}]
    (testing "what its unit does well is nobody's news"
      (let [{s :state} (play (concat begun [job (admit "t") land (exit "t")]))]
        (is (= [:waiting []] [(get-in s [:queued-landing :step]) (heard s)]))))
    (doseq [[o kind] [[:failed :job-ended] [:asked :job-asked]]
            :let [{s :state} (play (concat begun [job (admit "t") land
                                                  (assoc (exit "t" o) :call {:id "c" :question "Go?"})]))]]
      (is (= :needs-work (get-in s [:queued-landing :step])) o)
      (is (= [kind] (heard s)) o))))

(deftest no-rebase-is-owed-of-a-change-the-queue-moves-on
  (let [moved {:command :note-main-moved :project "p" :commit "m2" :observed-at 5 :holding []}]
    (is (seq (d/rebases-owed (:state (play (concat begun [moved]))))))
    (let [{s :state} (play (concat begun [land moved]))]
      (is (empty? (d/rebases-owed s)))
      (is (empty? (heard s))))
    (is (seq (d/rebases-owed (:state (play (concat begun [land moved (start "p1" :prepare) (end "p1" needs-work)])))))
        "one that needs work is worked on against the new main")))

(deftest a-hand-over-is-unheard-while-the-queue-moves-its-change
  ;; [queued-change-directed-to-no-rebase]
  (let [handed  (concat begun
                        [{:command :note-main-moved :project "p" :commit "m2" :observed-at 5 :holding []}
                         {:command :start-job :job "u rebase" :unit "u" :now 11
                          :spec {:executor :command :job-type :core-rebase :argv ["step"] :cwd "/w" :rebase-onto "m2"}}
                         {:command :record-outcome :job "u rebase" :outcome :completed :now 12
                          :output {:outcome :conflicted :onto "m2" :paths ["a.clj"]}}])
        hears   (fn [cs] (heard (:state (play cs))))
        brief   (fn [s] (b/brief "p/w" s (vals (:inbox s))))
        back    {:command :spend-grant :grant :merge}
        told    #"An agent makes the rebase now|owes a rebase onto"]
    (is (= [:rebase-handed-over] (hears handed)))
    (is (re-find told (brief (:state (play handed)))))
    (testing "a Land before the conductor heard it takes it out"
      (let [{s :state} (play (concat handed [land]))]
        (is (= [] (heard s)))
        (is (not (re-find told (brief s))))))
    (testing "out of the queue with the rebase still owed, it is heard once more"
      (is (= [:rebase-handed-over] (hears (concat handed [land back])))))
    (testing "and not where main moved on meanwhile, the rebase being the core's again"
      (is (= [] (hears (concat handed [land {:command :note-main-moved :project "p" :commit "m3" :observed-at 20 :holding []}
                                       back])))))
    (testing "a change that needs work says so alone, and the brief directs the rebase"
      (let [{s :state} (play (concat handed [land (start "p1" :prepare) (end "p1" needs-work)]))]
        (is (= [:landing-needs-work] (heard s)))
        (is (re-find #"owes a rebase onto m2" (brief s)))))
    (testing "interrupted until the person is asked, the rebase is directed all the same"
      (is (some #{:rebase-handed-over} (hears (concat handed [land] (interrupt-times cap))))))))

;; [handed-over-is-heard-once]: the core's rebase was under way as the change was queued, and ends in
;; a conflict while the queue moves it.
(deftest a-conflict-found-while-the-change-is-queued-is-heard-once-it-leaves-the-queue
  (let [main-at (fn [c at] {:command :note-main-moved :project "p" :commit c :observed-at at :holding []})
        queued  (concat begun
                        [(main-at "m2" 5)
                         {:command :start-job :job "u rebase" :unit "u" :now 11
                          :spec {:executor :command :job-type :core-rebase :argv ["step"] :cwd "/w" :rebase-onto "m2"}}
                         land
                         {:command :record-outcome :job "u rebase" :outcome :completed :now 12
                          :output {:outcome :conflicted :onto "m2" :paths ["a.clj"]}}])
        back    {:command :spend-grant :grant :merge}
        after   (fn [& cs] (let [{s :state r :refused} (play (concat queued cs))]
                             (is (every? nil? r) (pr-str r))
                             (is (empty? (d/violations s)))
                             s))
        told    (fn [s] (filter #(= :rebase-handed-over (:kind %)) (vals (:inbox s))))]
    (testing "nothing while the queue moves it"
      (is (= [] (heard (after)))))
    (testing "withdrawn, it is heard with its paths, once however often the change is queued and withdrawn"
      (is (= [["u" "m2" ["a.clj"]]] (map (juxt :unit :onto :paths) (told (after back)))))
      (is (= 1 (count (told (after back land back))))))
    (testing "a conductor that heard it is not told again by a later withdrawal"
      (let [hears {:command :start-job :job "k" :unit nil :spec {:executor :fake :instructions "i"}
                   :hears (vec (keys (:inbox (after back))))}]
        (is (= [] (told (after back hears))) "it is heard by that turn")
        (is (= [] (told (after back hears land back))))))
    (testing "nor is it heard where the landing landed the change"
      (is (= [] (told (after (start "p1" :prepare) (admit "p1") (prepared "p1") (exit "p1")
                             (start "l1" :land) (admit "l1") push (end "l1" (landed "c")))))))
    (testing "nor where its merge by another route took it out of the queue, in one commit"
      (let [s (after {:command :record-merge :unit "u"})]
        (is (= [] (told s)))
        (is (= [:unit-merged] (heard s)))))
    (testing "nor is it left unheard in the inbox where the change merges after a withdrawal"
      (is (= [] (told (after back {:command :record-merge :unit "u"})))))
    (testing "nor where main moved on, the rebase being the core's again"
      (is (= [] (told (after (main-at "m3" 20) back)))))
    (testing "needing work it is not heard beside that, nor by a withdrawal after it"
      (is (= [:landing-needs-work] (heard (after (start "p1" :prepare) (end "p1" needs-work)))))
      (is (= [] (told (after (start "p1" :prepare) (end "p1" needs-work) back)))))))

(def moved {:command :note-main-moved :project "p" :commit "m2" :observed-at 5 :holding []})
(def first-turn {:command :start-job :job "t" :unit "u" :spec {:executor :fake :instructions "i"}})

(deftest a-landing-step-is-admitted-while-its-unit-is-behind-main
  (let [{s :state r :refused} (play (concat begun [moved land (start "p1" :prepare) (admit "p1")]))]
    (is (every? nil? r) "the landing is what rebases the change, so it waits for no rebase")
    (is (= [:preparing :running] [(get-in s [:queued-landing :step]) (get-in s [:jobs "p1" :machine :state])])))
  (testing "but not while the core rebases the unit"
    (let [{s :state} (play (concat begun [moved]))
          due        (first (d/core-rebases-due s 100000))
          rebase     {:command :start-job :job "r" :unit "u"
                      :spec {:executor :command :argv ["bb" "rebase"] :cwd "/w/u" :job-type d/core-rebase
                             :rebase-onto (:onto due)}}
          {r :refused} (play (concat begun [moved rebase land (start "p1" :prepare) (admit "p1")]))]
      (is (some? due))
      (is (= [nil nil nil nil :unit-is-rebasing] (take-last 5 r)) "it began in the commit that opened it"))))

(deftest a-landing-goes-before-a-turn-that-never-began
  (let [queued (concat begun [first-turn moved land])
        {s :state} (play queued)]
    (is (= :queued-unit-is-behind-main (:reason (nth (d/step s (assoc (admit "t") :now 100000)) 2))))
    (is (= [:prepare] (map :step (steps-owed {"p/w" s} 100000))) "each would wait for the other for good")
    (is (l/moves-on? s))
    (let [{s :state r :refused} (play (concat queued [(start "p1" :prepare) (admit "p1") (prepared "p1") (exit "p1")
                                                      (start "l1" :land) (admit "l1") push (end "l1" (landed "c"))]))]
      (is (every? nil? r))
      (is (= :merged (get-in s [:units "u" :status])))
      (is (= :cancelled (get-in s [:jobs "t" :status])) "nothing is left for it to work on")
      (is (:closed? s))))
  (testing "a turn that began is waited for"
    (let [{s :state} (play (concat begun [first-turn (admit "t") moved land]))]
      (is (empty? (steps-owed {"p/w" s} 100000))))))

(deftest a-turn-that-waits-for-its-landing-keeps-it-from-no-lane
  ;; [owed-step-ignores-a-waiting-turn]: the turn's unit limits request the merge lane too
  (let [limited (assoc-in begun [1 :limits] {:exclusive ["merge-lane"]})
        {s :state r :refused} (play (concat limited [first-turn moved land (start "p1" :prepare) (admit "p1")
                                                     (prepared "p1") (exit "p1")]))
        without (update s :jobs dissoc "t")]
    (is (every? nil? r))
    (is (some #(= "merge-lane" (:resource %)) (get-in s [:jobs "t" :machine :requests])))
    (is (l/waits-for-the-landing? s (get-in s [:jobs "t"])))
    (is (= [{:ws "p/w" :unit "u" :step :land}] (steps-owed {"p/w" without} 100000) (steps-owed {"p/w" s} 100000)))
    (testing "and the dispatcher gives the lane to the landing, though the turn was opened first"
      (let [s (first (d/step s (assoc (start "l1" :land) :now 100000 :position 20 :stream "p/w")))]
        (is (= [[:admit-job "l1"]]
               (map (juxt (comp :command :command) (comp :job :command))
                    (remove nil? (#'b/dispatch {"p/w" {:state s :pos 20}} 100001 (constantly true))))))))))

(deftest a-push-main-took-is-owed-whatever-becomes-of-its-record
  ;; [landed-leaves-the-upgrade-owed]
  (let [taken  (fn [job] {:command :record-push-taken :unit "u" :job job :commit "c" :dashboard-only? true})
        unread {:outcome :interrupted :cause :unreadable :words "not recorded" :ms {}}
        cut    (concat begun to-landing [push (taken "l1") (end "l1" unread) (exit "l1")])
        {s :state r :refused} (play cut)]
    (is (every? nil? r))
    (is (= [["c" 11 true]] (map (juxt :commit :place :dashboard-only) (:unpaid-landings s))))
    (is (= ["c" :waiting] ((juxt :pushing :step) (:queued-landing s))) "and its record is still tried again")
    (testing "recorded at last, after its upgrade was paid: it owes no second one"
      (let [{s :state r :refused}
            (play (concat cut [{:command :answer-upgrade :commits ["c"] :paid? true}
                               (start "p2" :prepare) (admit "p2") (taken "p2") (end "p2" (landed "c"))]))]
        (is (= [nil :push-already-taken nil] (take-last 3 r)))
        (is (= :merged (get-in s [:units "u" :status])))
        (is (empty? (:unpaid-landings s)))
        (testing "and its entry says when main took it and when that upgrade paid, not when it was written"
          ;; [figures-give-the-median]
          (let [events  (fn [st cmd] (let [[_ es] (d/step st cmd)] es))
                before  (:state (play (concat cut [{:command :answer-upgrade :commits ["c"] :paid? true}
                                                   (start "p2" :prepare) (admit "p2")])))
                now     1000000
                es      (events before (assoc (end "p2" (landed "c")) :now now))
                ms      (some #(when (= :entry-appended (:event %)) (:ms (edn/read-string (:content %)))) es)]
            (is (= {:since-taken (- now (:joined-at before)) :since-paid (- now (:joined-paid-at before))
                    :since-land  (- (:joined-at before) (:land-at before))}
                   (select-keys ms [:since-taken :since-paid :since-land])))
            (is (< (:joined-at before) (:joined-paid-at before) now))))))
    (testing "only the push that was admitted"
      (is (= :no-such-push (last (:refused (play (concat begun to-landing [push (assoc (taken "l1") :commit "d")])))))))))

(deftest a-close-carried-from-the-ledger-waits-for-an-unanswered-push
  ;; The ledger is closed before the core hears the landing ended, so an attempt cut off between the
  ;; two leaves the ledger alone closed: the next attempt's recording merges the unit, where a close
  ;; carried over first would have retracted it.
  (let [unread {:outcome :interrupted :cause :unreadable :words "not recorded" :ms {}}
        carry  {:command :close-workstream :stop? true :when-finished? true :outcome :completed}
        {s :state r :refused} (play (concat begun to-landing [push (end "l1" unread) (exit "l1") carry]))]
    (is (= :push-begun (last r)))
    (is (= [:open false] [(get-in s [:units "u" :status]) (boolean (:closed? s))]))))

(deftest a-hand-started-landing-is-recorded-and-owes-the-upgrade
  (let [{s :state r :refused}
        (play (concat begun [land {:command :admit-push :commit "h" :by-hand? true}
                             {:command :record-hand-landing :unit "u" :outcome (landed "h")}
                             {:command :record-merge :unit "u"}]))]
    (is (every? nil? r))
    (is (= ["h"] (map :commit (:unpaid-landings s))))
    (is (nil? (:queued-landing s)) "the merge leaves the queue nothing to land")
    (is (empty? (:grants s)))
    (is (= [:landing] (ledger s))))
  (testing "one for no workstream is the operator's"
    (let [[s] (d/step d/empty-state {:command :open-operator :operator {:id "operator:c"}})
          [s _ r] (d/step s {:command :record-hand-landing :outcome (landed "h") :now 5})]
      (is (nil? r) (pr-str r))
      (is (= ["h"] (map :commit (:unpaid-landings s))))
      (let [[s _ r] (d/step s {:command :answer-upgrade :commits ["h"] :paid? true})]
        (is (nil? r))
        (is (empty? (:unpaid-landings s)))))))

(deftest a-push-by-hand-nobody-answered-for-is-kept-until-main-is-read
  ;; [landed-leaves-the-upgrade-owed]
  (let [push {:command :admit-push :commit "h" :by-hand? true :flaky [{:ns "a" :test "t"}] :dashboard-only? true}
        {s :state} (play (conj begun push))]
    (is (= {"h" {:at (* 1000 (inc (count begun))) :flaky [{:ns "a" :test "t"}] :dashboard-only? true}} (:hand-pushes s)))
    (testing "main took it: owed, at the place its push was admitted at"
      (let [{s :state} (play (conj begun push {:command :record-hand-landing :outcome (landed "h") :dashboard-only? true}))]
        (is (empty? (:hand-pushes s)))
        (is (= [["h" (inc (count begun)) true]] (map (juxt :commit :place :dashboard-only) (:unpaid-landings s))))))
    (testing "main did not: gone, and a queued change's own push is untouched"
      (let [no {:command :record-push-refused :commit "h" :by-hand? true}
            {s :state r :refused} (play (conj begun push no no))]
        (is (= [nil :no-such-push] (take-last 2 r)))
        (is (empty? (:hand-pushes s)))
        (is (empty? (:pushes s)))
        (is (empty? (:unpaid-landings s))))
      (let [admitted {:command :admit-push :commit "h" :by-hand? true}
            [s] (d/step (assoc d/empty-state :queued-landing {:unit "u" :place 1 :step :landing :interrupted 0}) admitted)
            s   (assoc-in s [:queued-landing :pushing] "c")
            s'  (d/evolve s {:event :push-refused :commit "h" :by-hand? true})]
        (is (= "c" (get-in s' [:queued-landing :pushing])))))))

(deftest main-is-read-for-a-push-by-hand-left-unanswered
  (let [bound (policy/of [:landing :settle-after-ms])
        run   (fn [states now running?]
                (let [a (atom [])]
                  (reconcile/pay-upgrade! {:states (constantly states) :now (constantly now)
                                           :running? (constantly true) :start! #(swap! a conj [:upgrade %])
                                           :settle {:running? (constantly running?) :start! #(swap! a conj (:commit %))}})
                  @a))
        held  {"p/a" {:closed? true :hand-pushes {"h" {:at 100}}} "operator:c" {:hand-pushes {"i" {:at 50}}}}]
    (is (= [] (run held (+ 40 bound) false)) "its landing may still be saying")
    (is (= ["i"] (run held (+ 100 bound) false)) "the oldest, whatever upgrade runs")
    (is (= [] (run held (+ 100 bound) true)))
    (is (= [] (run {"p/a" {}} (+ 100 bound) false)))))

(deftest the-owed-upgrade-names-the-landing-pushed-last
  ;; [owed-upgrade-names-the-newest-landing]
  (let [on   (fn [commit pushed at]
               (:state (play (concat begun to-landing
                                     [(assoc push :commit commit :position pushed)
                                      (assoc (end "l1" (landed commit)) :now at) (exit "l1")]))))
        owed (fn [& ls] (:commit (l/upgrade-owed (zipmap ["p/a" "p/b"] ls))))]
    (doseq [[older newer] [["a" "z"] ["z" "a"]]]
      (testing "recorded in one millisecond"
        (is (= newer (owed (on older 20 500) (on newer 30 500))))
        (is (= newer (owed (on newer 30 500) (on older 20 500)))))
      (testing "the older one's push was cut off, and a later attempt recorded it"
        (is (= newer (owed (on older 20 900) (on newer 30 500))))))))

(deftest a-grant-from-before-the-queue-is-queued-when-its-landing-is-asked-for
  ;; The release before queued nothing: its grant is held with no change queued.
  (let [old [[1 [{:event :workstream-created :identity {:project :p}}
                 {:event :recipe-bound :landing :push-main :by :opened}
                 {:event :unit-opened :unit "u" :project "p" :goal "g"}]]
             [2 [{:event :grant-given :grant :merge :by "person"}]]]
        s   (refold old #(= :land-given (:op %)))]
    (is (nil? (:queued-landing s)))
    (is (= [:landing-granted] (heard s)) "its conductor still hears the Land it was told of")
    (let [[s' _ r] (d/step s {:command :queue-landing :position 9})]
      (is (nil? r))
      (is (= ["u" 2] ((juxt :unit :place) (:queued-landing s'))) "its place is its Land's, not the asking's"))))

(deftest a-change-queued-after-its-land-stands-where-the-land-was-given
  (let [{s :state r :refused} (play (concat (take 1 begun) [land] (drop 1 begun) [{:command :queue-landing :unit "u"}]))]
    (is (every? nil? r))
    (is (= 2 (get-in s [:queued-landing :place])))))

(deftest withdrawing-a-change-cancels-its-step-stopped-on-a-call
  (let [{s :state r :refused}
        (play (concat begun [land (start "p1" :prepare) (admit "p1") (assoc (exit "p1" :asked) :call {:id "c" :question "Go?"})
                             {:command :spend-grant :grant :merge}]))]
    (is (every? nil? r))
    (is (nil? (:queued-landing s)))
    (is (= [:cancelled nil] ((juxt :status :call) (get-in s [:jobs "p1"]))))))

;; [every-outcome-recorded-with-its-times]
(deftest an-attempt-cut-short-is-kept-on-the-record
  (let [back      {:command :spend-grant :grant :merge}
        preparing [land (start "p1" :prepare) (admit "p1")]
        entry     (fn [cs c]
                    (let [{s :state} (play (concat begun cs))
                          [_ events] (d/step s (assoc c :now 100000 :position 20 :stream "p/w"))]
                      (some #(when (= :landing (get-in % [:row :kind])) (edn/read-string (:content %))) events)))
        cut       (fn [during job] {:step :interrupted :during during :unit "u" :job job :cause :cancelled})
        sent      {:command :send-back :after 0 :asks [] :reason "r" :merge-occurrence 1
                   :row {:kind :sent-back :at "t" :ext "edn"} :content "{}"}]
    (testing "however its change left the queue"
      (doseq [[n c] {:land-taken-back back
                     :merged-another-way {:command :record-merge :unit "u"}
                     :dismissed {:command :close-workstream :stop? true :outcome :dismissed}}
              [steps during job] [[preparing :prepare "p1"] [to-landing :land "l1"]]
              :let [{s :state r :refused} (play (concat begun steps [c]))]]
        (is (nil? (last r)) n)
        (is (= [:landing] (ledger s)) n)
        (is (= (cut during job) (select-keys (entry steps c) [:step :during :unit :job :cause])) n)
        (is (pos? (compare (:at (last (:ledger s))) "1970-01-01T00:00:01Z")) "at the time it ended")
        ;; each command is stamped a second after the one before, and `entry` ends it at 100 s
        (is (= {(if (= :land during) :lane :prepare) (- 100000 (* 1000 (+ (count begun) (count steps))))}
               (:ms (entry steps c)))
            "with how long it ran, which its process never said")))
    (testing "after the entry of the command that took it out"
      (let [{s :state r :refused} (play (concat begun to-landing [sent]))]
        (is (nil? (last r)))
        (is (= [[:sent-back 1] [:landing 2]] (map (juxt :kind :seq) (:ledger s))))))
    (testing "once, where its step stopped for somebody first"
      (let [{s :state r :refused}
            (play (concat begun preparing [(assoc (exit "p1" :asked) :call {:id "c" :question "Go?"}) back]))]
        (is (every? nil? r))
        (is (= [:landing] (ledger s)))))
    (testing "and nothing is kept where no attempt ran"
      (doseq [cs [[land] (take 5 to-landing)]]
        (is (empty? (ledger (:state (play (concat begun cs [back]))))))))))

(deftest work-it-needs-is-always-said
  (is (l/outcome? needs-work))
  (is (not (l/outcome? (assoc needs-work :words " "))))
  (is (l/outcome? (assoc (interrupted) :words ""))))

(deftest a-land-is-spent-by-the-change-it-queued-alone
  (let [two (concat begun (open "a") [land])
        {s :state} (play (concat two [{:command :record-merge :unit "a"}]))]
    (is (= "u" (get-in s [:queued-landing :unit])))
    (is (contains? (:grants s) :merge) "another unit's merge leaves the queued change its Land"))
  (is (not (contains? (:grants (:state (play (concat begun [land {:command :record-merge :unit "u"}])))) :merge))))

;; ── what the core opens for the queue ────────────────────────────────────────

(defn- argv [ws unit step] ["bb" "--config" "/release/bb.edn" "nido:land:step" ws unit (name step)])

(defn- owing
  "The landing commands the buffer answers at `now` over {ws [state pos]}."
  [now states]
  (b/landings {:now now :landing-argv argv} (update-vals states (fn [[s p]] {:state s :pos p}))))

(deftest each-owed-step-is-opened-once-as-a-job-of-the-release
  (let [s       (:state (play (concat begun [land])))
        [c & r] (owing 5000 {"p/w" [s 4]})]
    (is (nil? r))
    (is (= ["p/w" :start-job "u" :prepare]
           [(:ws c) (get-in c [:command :command]) (get-in c [:command :unit]) (get-in c [:command :landing])]))
    (is (= (argv "p/w" "u" :prepare) (get-in c [:command :spec :argv])) "the verb the port names, not the worktree's")
    (is (= :landing-prepare (get-in c [:command :spec :job-type])))
    (is (= (:key c) (:key (first (owing 9000 {"p/w" [s 4]})))) "the same state seen again issues nothing new")
    (is (empty? (b/landings {:now 5000} {"p/w" {:state s :pos 4}})) "no port, nothing landed")
    (let [s2 (first (d/step s (assoc (:command c) :now 5000 :position 5 :stream "p/w")))]
      (is (= :preparing (get-in s2 [:queued-landing :step])))
      (is (empty? (owing 5000 {"p/w" [s2 5]})) "under way"))))

(deftest preparations-wait-for-no-lane-and-landings-request-it
  (let [prep (first (owing 5000 {"p/w" [(:state (play (concat begun [land]))) 4]}))
        s    (:state (play (concat begun [land (start "p1" :prepare) (admit "p1") (prepared "p1") (exit "p1")])))
        go   (first (owing 9000 {"p/w" [s 9]}))
        lane #(some (fn [r] (= "merge-lane" (:resource r)))
                    (get-in (first (d/step %1 (assoc (:command %2) :now 9000 :position 10 :stream "p/w")))
                            [:jobs (get-in %2 [:command :job]) :machine :requests]))]
    (is (= [:land :landing] [(get-in go [:command :landing]) (get-in go [:command :spec :job-type])]))
    (is (lane s go))
    (is (not (lane (:state (play (concat begun [land]))) prep)))))

(deftest a-backoff-that-ends-starts-the-next-attempt-with-no-commit
  (let [s     (:state (play (concat begun [land (start "p1" :prepare) (end "p1" (interrupted))])))
        until (get-in s [:queued-landing :retry-at])
        s     (update s :jobs dissoc "p1")
        sent  (atom [])
        now   (System/currentTimeMillis)
        soon  (assoc-in s [:queued-landing :retry-at] (+ now 400))
        buf   (b/start {:submit #(swap! sent conj %) :spec-fn (constantly nil) :landing-argv argv})]
    (is (pos? until))
    (is (empty? (owing (dec until) {"p/w" [s 9]})))
    (is (= 1 (count (owing until {"p/w" [s 9]}))))
    (try
      (b/changed! buf [{:ws "p/w" :state soon :pos 9}])
      (Thread/sleep 150)
      (is (empty? (filter #(= :start-job (get-in % [:command :command])) @sent)))
      (loop [n 0] (when (and (< n 60) (empty? (filter #(get-in % [:command :landing]) @sent)))
                    (Thread/sleep 100) (recur (inc n))))
      (is (seq (filter #(get-in % [:command :landing]) @sent)) "woken by the backoff alone")
      (finally (b/stop! buf)))))

(deftest a-queued-change-is-given-no-second-direction
  (let [ledger (fn [s] (assoc s :ledger [{:seq 1 :kind :activated} {:seq 2 :kind :intent} {:seq 3 :kind :design}
                                         {:seq 4 :kind :design-cleared}]))
        refused {:at :landing-refused :refusal {:words "tests red" :in-a-row 1}}
        brief  (fn [s owed] (b/brief "p/w" s (vals (:inbox s)) owed))
        queued (ledger (:state (play (concat begun [land]))))
        text   (brief queued refused)]
    (is (str/includes? text "nido is landing unit u's change itself"))
    (is (str/includes? text "tests red") "the refusal it was queued again past is still quoted")
    (is (not (str/includes? text "nothing of you")) text)
    (is (str/includes? (brief queued nil) "Owed: nothing of you") "with none standing, nothing is owed")
    (is (not (str/includes? text "pr:land")) text)
    (is (not (str/includes? text "jj rebase")))
    (testing "once it needs work the conductor hears why, and the queue says nothing over it"
      (let [s    (ledger (:state (play (concat begun [land (start "p1" :prepare) (end "p1" needs-work)]))))
            text (brief s refused)]
        (is (str/includes? text "two tests fail"))
        (is (not (str/includes? text "nido is landing unit")))))
    (testing "waiting on the person, it is nobody else's either"
      (is (str/includes? (brief (assoc-in queued [:queued-landing :step] :asks-person) refused)
                         "direct nothing for it until they answer, save a unit's rebase")))
    (testing "a Land heard before the change was queued directs nothing either"
      (let [s    (assoc queued :inbox {"i" {:id "i" :kind :landing-granted :by "person"}})
            text (brief s nil)]
        (is (str/includes? text "Direct no unit to land"))
        (is (not (str/includes? text "pr:land")) text)))))

(deftest the-merge-lane-goes-to-the-landing-opened-first-whatever-its-class
  (let [ok!    (fn [s c] (let [[s' _ r] (d/step s c)] (assert (nil? r) (pr-str r)) s'))
        dispatched #(mapv (juxt :ws (comp :command :command)) (remove nil? (#'b/dispatch % 300 (constantly true))))
        op     "operator:clutch"
        mine   (-> (ok! d/empty-state {:command :open-operator :operator {:id op} :now 1})
                   (ok! {:command :open-job :job "late" :type :landing :owner {:kind :operator :id op}
                           :budget-ms 60000 :spec {} :now 200 :stream op}))
        ws     (-> (assoc d/empty-state :identity {:project :p :created-at "2026-12-10T00:00:00Z"})
                   (ok! {:command :open-job :job "early" :type :landing :owner {:kind :workstream :id "p/ws-1"}
                           :budget-ms 60000 :spec {} :now 100}))
        states {op {:state mine} "p/ws-1" {:state ws}}]
    (is (= #{[op :starve-job] ["p/ws-1" :admit-job]} (set (dispatched states))))
    (is (= [[op :admit-job]] (dispatched (dissoc states "p/ws-1"))))))

(deftest two-landings-opened-in-one-millisecond-take-the-lane-in-the-order-their-commits-took
  (let [ok!    (fn [s c] (let [[s' _ r] (d/step s c)] (assert (nil? r) (pr-str r)) s'))
        dispatched #(set (mapv (juxt :ws (comp :command :command)) (remove nil? (#'b/dispatch % 300 (constantly true)))))
        opened (fn [ws job position]
                 (-> (assoc d/empty-state :identity {:project :p :created-at "2026-12-10T00:00:00Z"})
                     (ok! {:command :open-job :job job :type :landing :owner {:kind :workstream :id ws}
                           :budget-ms 60000 :spec {} :now 100 :position position})))
        ;; the older on the stream whose lease key sorts last
        states {"p/z" {:state (opened "p/z" "older" 7)} "p/a" {:state (opened "p/a" "younger" 8)}}]
    (is (= 7 (get-in states ["p/z" :state :jobs "older" :machine :opened-pos])))
    (is (= #{["p/z" :admit-job] ["p/a" :starve-job]} (dispatched states)))
    (is (= #{["p/a" :admit-job] ["p/z" :starve-job]}
           (dispatched (-> states (assoc-in ["p/z" :state :jobs "older" :machine :opened-pos] 9)))))))

(deftest a-step-owed-at-any-commit-of-a-backlog-is-opened
  (let [s    (:state (play (concat begun [land])))
        sent (atom [])
        gate (promise)
        buf  (b/start {:submit #(swap! sent conj %) :spec-fn (constantly nil)
                       :landing-argv (fn [& args] (deref gate 5000 nil) (apply argv args))})
        opened #(filter (fn [e] (get-in e [:command :landing])) @sent)]
    (try
      ;; the first commit holds the dispatcher while the next two queue up behind it
      (b/changed! buf [{:ws "p/w" :state s :pos 4}])
      (Thread/sleep 100)
      (b/changed! buf [{:ws "p/x" :state s :pos 5}])
      (b/changed! buf [{:ws "p/x" :state (dissoc s :queued-landing) :pos 6}])
      (deliver gate true)
      (loop [n 0] (when (and (< n 60) (not-any? #(= "p/x" (:ws %)) (opened))) (Thread/sleep 50) (recur (inc n))))
      (is (some #(= "p/x" (:ws %)) (opened)))
      (testing "one a later commit of the same batch followed opens its step, and decides nothing else"
        (b/changed! buf [{:ws "p/y" :state s :pos 7 :superseded? true :followed? true}
                         {:ws "p/y" :state (dissoc s :queued-landing) :pos 8}])
        (loop [n 0] (when (and (< n 60) (not-any? #(= "p/y" (:ws %)) (opened))) (Thread/sleep 50) (recur (inc n))))
        (is (some #(= "p/y" (:ws %)) (opened))))
      (finally (b/stop! buf)))))

(deftest a-rebase-owed-at-a-followed-commit-of-a-batch-is-opened
  ;; [rebase-rules-run-on-every-commit]
  (let [behind (:state (play (concat begun [moved])))
        sent   (atom [])
        buf    (b/start {:submit #(swap! sent conj %) :spec-fn (constantly nil) :rebase-argv (fn [& args] (vec args))})
        opened #(filter (fn [e] (= d/core-rebase (get-in e [:command :spec :job-type]))) @sent)]
    (is (seq (d/rebases-owed behind)))
    (try
      (b/changed! buf [{:ws "p/w" :state behind :pos 4 :superseded? true :followed? true}
                       {:ws "p/w" :state (assoc-in behind [:units "u" :status] :closed) :pos 5}])
      (loop [n 0] (when (and (< n 60) (empty? (opened))) (Thread/sleep 50) (recur (inc n))))
      (is (= ["u rebase 4"] (map #(get-in % [:command :job]) (opened))))
      (finally (b/stop! buf)))))

(deftest the-owed-upgrade-is-started-once-it-is-due-and-none-runs
  (let [unpaid  (fn [& ls] {:unpaid-landings (vec ls)})
        full    {:commit "c1" :at 100 :dashboard-only false}
        surface {:commit "c2" :at 200 :dashboard-only true}
        bound   (policy/of [:landing :upgrade-after-ms])
        started (fn [states now running?]
                  (let [a (atom [])]
                    (reconcile/pay-upgrade! {:states (constantly states) :now (constantly now)
                                             :running? (constantly running?) :start! #(swap! a conj %)})
                    @a))
        busy    {:queued-landing (assoc waiting :step :landing)}]
    (is (= [] (started {"p/a" (unpaid)} 300 false)))
    (is (= ["c1"] (map :commit (started {"p/a" (unpaid full)} 300 false))))
    (is (= [] (started {"p/a" (unpaid full)} 300 true)) "one runs")
    (is (= [] (started {"p/a" (unpaid full) "p/b" busy} 300 false)) "a change is in the lane")
    (is (= 1 (count (started {"p/a" (unpaid full) "p/b" busy} (+ 100 bound) false))) "but not past the bound")
    (is (= [true] (map :dashboard-only (started {"p/a" (unpaid surface) "p/b" busy} 300 false))))
    (is (= [{:commit "c2" :since 100 :dashboard-only false}]
           (started {"p/a" (unpaid full) "p/c" (assoc (unpaid surface) :closed? true)} 300 false))
        "joined, a closed workstream's landing included")))

;; ── an upgrade that does not start ───────────────────────────────────────────

(defn- through-facts
  "Command `c` decided on `s`: the state folded from the facts it is kept as, or the refusal."
  [s c]
  (let [[s' _ r] (d/step s c)] (when r (throw (ex-info "refused" r))) s'))

(defn- landed-on
  "Stream state `s` with `commit` landed on it at `at`, pushed at `place`."
  [s commit place at]
  (d/evolve (assoc-in (or s d/empty-state) [:pushes commit] place)
            {:event :main-landed-on :commit commit :at at :dashboard-only? false}))

(defn- clutch
  "A clutch whose upgrade never starts, for the reason `(why n)` of its nth try — or, that being nil,
   goes through. {:sts atom :starts atom :look (fn [now])}: each look is a fresh `pay-upgrade!`, as a
   core that started in between makes it, over the runs kept and the states."
  [sts why & {:keys [another? served?] :or {another? (constantly false) served? (constantly false)}}]
  (let [sts (atom sts) runs (atom []) answered (atom {})]
    {:sts sts :runs runs
     :look (fn [now]
             (reconcile/pay-upgrade!
              {:states   #(deref sts) :now (constantly now) :running? (constantly false)
               :ended    #(last @runs) :another? #(another? now) :served? #(served? now %)
               :submit   (fn [{:keys [key ws command]}]
                           (when-not (@answered key)
                             (swap! answered assoc key true)
                             (swap! sts update ws through-facts (assoc command :now now))))
               :start!   (fn [{:keys [commit]}]
                           (let [n (inc (count @runs)) w (why n)]
                             (swap! runs conj {:at now :commit (subs commit 0 (min 12 (count commit))) :words w})
                             (when-not w
                               (doseq [[ws st] @sts :when (seq (:unpaid-landings st))]
                                 (swap! sts update ws through-facts
                                        {:command :answer-upgrade :paid? true :now now
                                         :commits (map :commit (:unpaid-landings st))})))))}))}))

(def ^:private minute 60000)

(defn- look-until [{:keys [look]} from to] (doseq [t (range from to 20000)] (look t)))

(deftest an-upgrade-that-never-starts-is-given-up-on-with-its-reason
  ;; the queue is never quiet, so the upgrade comes due once its landing has waited the bound: at 0
  (let [{:keys [sts runs] :as c} (clutch {"p/a" (landed-on nil "aaaaaaaaaaaaaaaa" 1 (- (policy/of [:landing :upgrade-after-ms])))
                                          "p/q" (st {:step :ready})} #(str "gone " %))
        lands? #(= [:land] (map :step (l/owed @sts % (constantly true))))]
    (is (not (lands? 0)) "due and startable, it goes before the next landing")
    (look-until c 0 60000)
    (is (= 1 (count @runs)))
    (testing "while it waits for its next try, landings go on, and the wait's end wakes the queue"
      (is (lands? 60000))
      (is (= (get-in @sts ["p/a" :unpaid-landings 0 :retry-at]) (l/next-due @sts 60000))))
    (look-until c 60000 (* 90 minute))
    (is (= cap (count @runs)) "as many tries as a landing is given")
    (let [gaps (map #(- %2 %1) (map :at @runs) (rest (map :at @runs)))]
      (is (= gaps (sort gaps)))
      (is (< (first gaps) (last gaps)) "each wait longer than the one before"))
    (is (nil? (l/upgrade-owed @sts)) "given up on: nothing is due")
    (is (lands? (* 90 minute)) "and the queue goes on")
    (is (str/includes? (:words (:failed-upgrade (d/summary (@sts "p/a")))) (str "gone " cap)) "with the last reason")
    (testing "the next landing owes a new one, counted anew"
      (swap! sts update "p/b" landed-on "bbbbbbbbbbbbbbbb" 9 (* 90 minute))
      (is (= [(* 90 minute) nil] ((juxt :since :tries) (update (l/upgrade-owed @sts) :since max (* 90 minute)))))
      (look-until c (* 90 minute) (* 180 minute))
      (is (= (* 2 cap) (count @runs))))))

(deftest an-upgrade-that-starts-on-a-later-try-is-paid
  (let [{:keys [sts runs] :as c} (clutch {"p/a" (landed-on nil "aaaaaaaaaaaaaaaa" 1 0)} #(when (< % 3) "not yet"))]
    (look-until c 0 (* 60 minute))
    (is (= 3 (count @runs)))
    (is (empty? (:unpaid-landings (@sts "p/a"))))
    (is (nil? (:failed-upgrade (d/summary (@sts "p/a")))))))

(deftest landings-between-the-tries-neither-restart-the-count-nor-the-wait
  (let [{:keys [sts runs look]} (clutch {"p/0" (landed-on nil "a0aaaaaaaaaaaaaa" 1 0)} #(str "gone " %))]
    (doseq [t (range 0 (* 40 minute) 20000) :while (l/upgrade-owed @sts)]
      (look t)
      ;; another lands a minute after every try, on a stream of its own
      (let [n (count @runs)]
        (when (and (< n cap) (nil? (@sts (str "p/" n))) (> t (+ minute (:at (last @runs)))))
          (let [before (l/upgrade-owed @sts)]
            (swap! sts assoc (str "p/" n) (landed-on nil (str "a" n "aaaaaaaaaaaaaa") (inc n) t))
            (is (= (select-keys before [:tries :retry-at]) (select-keys (l/upgrade-owed @sts) [:tries :retry-at])))))))
    (is (= cap (count @runs)) "the last try still comes, and is the last")
    (is (nil? (l/upgrade-owed @sts)))
    (is (every? :failed? (mapcat :unpaid-landings (vals @sts))) "every landing it stood for has failed with it")))

(deftest another-upgrade-is-awaited-and-counts-as-no-try
  ;; a person's own, running longer than the five tries would take together
  (let [ends  (* 50 minute)
        start (fn [& opts] (apply clutch {"p/a" (landed-on nil "aaaaaaaaaaaaaaaa" 1 0) "p/q" (st {:step :ready})} #(str "gone " %)
                                  :another? #(< % ends) opts))]
    (testing "it does not hold what is owed"
      (let [{:keys [sts runs] :as c} (start)]
        (look-until c 0 ends)
        (is (= [] @runs) "nothing is started beside it")
        (is (= [nil nil] ((juxt :tries :failed?) (get-in @sts ["p/a" :unpaid-landings 0]))))
        (is (some? (l/upgrade-owed @sts)))
        (is (= [:land] (map :step (l/owed @sts (- ends 1000) (constantly true)))) "landings go on meanwhile")
        (look-until c ends (+ ends (* 90 minute)))
        (is (= cap (count @runs)) "it ended without it: tried from there, the whole count left")
        (is (< (- (:at (first @runs)) ends) (* 2 minute)) "and at once")))
    (testing "it may itself have paid"
      (let [{:keys [sts runs] :as c} (start :served? (fn [now _] (>= now ends)))]
        (look-until c 0 (+ ends (* 5 minute)))
        (is (= [[] []] [@runs (:unpaid-landings (@sts "p/a"))]))))
    (testing "so does one a person runs after it was given up on"
      (let [{:keys [sts] :as c} (clutch {"p/a" (landed-on nil "aaaaaaaaaaaaaaaa" 1 0)} #(str "gone " %)
                                        :served? (fn [now _] (>= now ends)))]
        (look-until c 0 ends)
        (is (:failed-upgrade (d/summary (@sts "p/a"))))
        (look-until c ends (+ ends minute))
        (is (nil? (:failed-upgrade (d/summary (@sts "p/a")))))))
    (testing "a dashboard moved alone pays no landing that needed the whole clutch"
      (let [owed (d/evolve (assoc-in (landed-on nil "aaaaaaaaaaaaaaaa" 1 0) [:pushes "bbbbbbbbbbbbbbbb"] 2)
                           {:event :main-landed-on :commit "bbbbbbbbbbbbbbbb" :at 0 :dashboard-only? true})
            {:keys [sts] :as c} (clutch {"p/a" owed} #(str "gone " %)
                                        ;; the dashboard's release holds both, the core's neither
                                        :served? (fn [now u] (and (>= now ends) (boolean (:dashboard-only? u)))))]
        (look-until c 0 (+ ends (* 5 minute)))
        (is (= ["aaaaaaaaaaaaaaaa" "bbbbbbbbbbbbbbbb"] (map :commit (:unpaid-landings (@sts "p/a")))))
        (is (:failed-upgrade (d/summary (@sts "p/a"))) "and it goes on being told")))
    (testing "met between two counted tries, it leaves the count where it was"
      (let [s (through-facts (landed-on nil "a" 1 0) {:command :answer-upgrade :commits ["a"] :paid? false :tries 3 :words "gone" :now 500})
            b (first (:unpaid-landings (through-facts s {:command :answer-upgrade :commits ["a"] :paid? false :behind? true :now 900})))]
        (is (= [3 "gone" 900] ((juxt :tries :words :tried-at) b)))
        (is (= (l/after-another 900) (:retry-at (l/upgrade-owed {"x" {:unpaid-landings [b]}}))))))))

(deftest a-try-is-counted-once-whoever-tells-of-it
  (let [s    (landed-on nil "a" 1 0)
        told {:command :answer-upgrade :commits ["a"] :paid? false :tries 1 :words "busy" :now 500}
        s1   (through-facts s told)]
    (is (= [1 "busy" 500] ((juxt :tries :words :tried-at) (first (:unpaid-landings s1)))))
    (is (= :upgrade-try-already-counted
           (:reason (last (d/step s1 (assoc told :started-at 400 :words "silent" :now 900))))) "the verb told of it before it ended")
    (testing "and it is kept as facts a core that starts again reads"
      ;; `play` folds them and compares
      (let [by-hand [{:command :admit-push :commit "a" :by-hand? true}
                     {:command :record-hand-landing :outcome (landed "a")}]
            on      (fn [n] (-> (concat begun by-hand (for [i (range n)] (assoc (dissoc told :now) :tries (inc i))))
                                vec play :state :unpaid-landings first))]
        (is (= [2 "busy" nil] ((juxt :tries :words :failed?) (on 2))))
        (is (:failed? (on cap)))
        (is (= [nil true] ((juxt :tries (comp some? :retry-at))
                           (-> (concat begun by-hand [{:command :answer-upgrade :commits ["a"] :paid? false :behind? true}])
                               vec play :state :unpaid-landings first))))))
    (testing "one that started and failed ends the row at once"
      (is (= [true "boom" nil] ((juxt :failed? :words :tries)
                                (first (:unpaid-landings (through-facts s1 {:command :answer-upgrade :commits ["a"]
                                                                            :paid? false :words "boom"})))))))))

(deftest a-dashboard-that-may-not-move-alone-has-the-whole-clutch-owed
  (let [s     (d/evolve (assoc-in d/empty-state [:pushes "a"] 1) {:event :main-landed-on :commit "a" :at 0 :dashboard-only? true})
        row   (comp first :unpaid-landings)
        was   (row s)
        now   (row (through-facts s {:command :answer-upgrade :commits ["a"] :paid? false :wider? true}))]
    (is (true? (:dashboard-only was)))
    (is (false? (:dashboard-only now)))
    (is (= [nil nil nil] ((juxt :tries :retry-at :failed?) now)) "no try, no failure")
    (is (= (dissoc was :dashboard-only) (dissoc now :dashboard-only)))
    (testing "for a core that starts again too: `play` folds the facts and compares"
      (is (= [false] (map :dashboard-only
                          (-> begun
                              (into [{:command :admit-push :commit "a" :by-hand? true :dashboard-only? true}
                                     {:command :record-hand-landing :outcome (landed "a") :dashboard-only? true}
                                     {:command :answer-upgrade :commits ["a"] :paid? false :wider? true}])
                              play :state :unpaid-landings)))))
    (let [sts {"p/a" {:unpaid-landings [now]}}]
      (is (nil? (l/upgrade-due sts (+ (:at now) 90000000) (constantly false))) "it waits for its data, as any whole upgrade")
      (is (= "a" (:commit (l/upgrade-due sts (+ (:at now) 90000000) #{"a"})))))))

(defn- busy-day
  "Main taking a landing every `every` minutes, each making what readings go on from another, over
   `minutes` minutes of a queue never quiet, one making taking `takes`: every upgrade, {:at :commit
   :had?}, in minutes, and whether changes could land throughout but while one was due."
  [every takes minutes]
  (let [ms #(* 60000 %)
        unpaid (atom []) making (atom nil) ready (atom nil) upgrades (atom []) lands (atom #{})
        busy {:units {"u" {:status :open :session {:status :ready}}} :queued-landing (assoc waiting :unit "u" :step :ready)}
        states #(hash-map "p/a" {:unpaid-landings @unpaid} "p/b" busy)
        ready? #(= % @ready)]
    (doseq [now (range minutes)]
      (when (zero? (mod now every)) (swap! unpaid conj {:commit (str "c" now) :at (ms now) :place now :dashboard-only false}))
      (when-let [{:keys [commit until]} @making] (when (<= until now) (reset! ready commit) (reset! making nil)))
      (swap! lands conj [(boolean (l/upgrade-due (states) (ms now) ready?)) (count (filter #(= :land (:step %)) (l/owed (states) (ms now) ready?)))])
      (reconcile/pay-upgrade!
       {:states states :now (constantly (ms now)) :running? (constantly false)
        :start! (fn [{:keys [commit]}]
                  (swap! upgrades conj {:at now :commit commit :had? (ready? commit)})
                  (let [paid (l/stands-for (states) commit)] (swap! unpaid (fn [ls] (vec (remove (comp paid :commit) ls))))))
        :prepare {:ready? ready? :running? (fn [_] (some? @making))
                  :start! (fn [{:keys [commit]}] (reset! making {:commit commit :until (+ now takes)}))}}))
    {:upgrades @upgrades :lands @lands}))

(deftest a-busy-day-never-puts-an-upgrade-off-nor-has-it-go-without-its-data
  (let [bound (quot (policy/of [:landing :upgrade-after-ms]) 60000) every 10]
    (doseq [takes [1 6 12 25 50]
            :let [{:keys [upgrades lands]} (busy-day every takes 480)
                  gaps (map - (map :at upgrades) (cons 0 (map :at upgrades)))]]
      (testing (str "one making takes " takes " minutes")
        (is (seq upgrades))
        (is (every? :had? upgrades) "each goes to a release whose data is ready")
        (is (<= (:at (first upgrades)) (+ bound takes 1)) "within the bound and one making")
        (is (every? #(<= % (+ bound every takes takes 1)) gaps) "and so all day, each counted from the first landing it pays")
        (is (= #{[false 1] [true 0]} lands) "changes land but while one is due")))))

(deftest a-making-that-ended-well-is-followed-by-its-upgrade-at-the-next-look
  (let [sts  {"p/a" {:unpaid-landings [{:commit "c1" :at 0 :place 1 :dashboard-only false}]}}
        look (fn [ended]
               (let [did (atom [])]
                 (reconcile/pay-upgrade! {:states (constantly sts) :now (constantly 9000000) :running? (constantly false)
                                          :submit #(swap! did conj (:tries (:command %))) :start! #(swap! did conj [:upgrade (:commit %)])
                                          :prepare {:ready? #{"c1"} :running? (constantly false) :ended (constantly ended)
                                                    :start! #(swap! did conj [:prepare (:commit %)])}})
                 @did))]
    (is (= [[:upgrade "c1"]] (look nil)) "nothing is told of one that said how it went")
    (is (= [1] (look {:at 5 :commit "c1" :words "killed"})) "one that said nothing is a try, before anything starts")))

(deftest a-dashboard-move-ahead-of-a-newer-full-landing-leaves-that-one-owed
  ;; [dashboard-moved-alone-reads-the-rows-it-expects]
  (let [states {"p/a" {:unpaid-landings [{:commit "s" :at 100 :place 1 :dashboard-only true}
                                         {:commit "f" :at 200 :place 2 :dashboard-only false}]}}]
    (is (= {:commit "s" :dashboard-only true} (select-keys (l/upgrade-ready states #{"s"}) [:commit :dashboard-only])))
    (is (= #{"s"} (l/stands-for states "s")) "it pays its own landing alone")
    (is (false? (:dashboard-only (l/upgrade-ready states #{"s" "f"}))) "and is none once the newer one's data is made")))

(deftest what-is-being-made-is-let-finish-whatever-lands
  (let [owing (fn [& cs] {"p/a" {:unpaid-landings (vec (map-indexed (fn [i c] {:commit c :at 100 :place i :dashboard-only false}) cs))}})
        run   (fn [states {:keys [ready making?]}]
                (let [a (atom [])]
                  (reconcile/pay-upgrade! {:states (constantly states) :now (constantly 200)
                                           :running? (constantly false) :start! #(swap! a conj [:upgrade (:commit %)])
                                           :prepare {:ready? (set ready) :running? (constantly making?)
                                                     :start! #(swap! a conj [:prepare (:commit %)])}})
                  @a))]
    (is (= [[:prepare "c1"]] (run (owing "c1") {})) "made first, and nothing upgraded")
    (is (= [] (run (owing "c1" "c2") {:making? true})))
    (is (= [[:prepare "c2"]] (run (owing "c1" "c2") {:ready ["c1"]})) "then the newest's, the queue being quiet")
    (is (= [[:upgrade "c2"]] (run (owing "c1" "c2") {:ready ["c2"]})))))
