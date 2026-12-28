(ns nido.core.provision-test
  (:require [clojure.test :refer [deftest is testing]]
            [nido.core.domain :as d]
            [nido.core.policy :as policy]
            [nido.core.provision :as provision]
            [nido.platform.runtime :as runtime]))

(deftest the-session-verb-is-told-the-units-profile
  (let [argv (fn [a] (provision/verb-argv {:nido-dir "/n"} (merge {:unit "u" :want :up :project "brian"} a)))]
    (is (= ["bb" "--config" "/n/bb.edn" "nido:session:provision" ":project" "brian" ":want" "up" "u"]
           (argv {})))
    (is (= [":for-ws" "brian/ws-1" ":for-unit" "u" ":runtime-key" "ws-1"]
           (take-last 6 (argv {:ws "brian/ws-1"})))
        "a start names the unit it is for, which a failure keeps as its origin")
    (is (not-any? #{":for-unit"} (argv {:want :stopped :ws "brian/ws-1"})) "only a start does")
    (is (= ["u" ":for-ws" "brian/ws-1"] (take-last 3 (argv {:want :destroyed :ws "brian/ws-1"})))
        "a destroy names the workstream, for the work it keeps")
    (is (= [":profile" "lite"] (take-last 2 (argv {:profile :lite}))))))

(deftest the-verbs-container-is-asked-for-by-the-sessions-name
  ;; whatever options follow the session in the verb's argv
  (doseq [a [{:want :stopped} {:want :up :ws "brian/ws-1" :profile :lite :cwd "/w/u"} {:want :destroyed :ws "brian/ws-1"}]]
    (let [asked (atom nil)]
      (with-redefs [runtime/start-session-verb! (fn [_ m] (reset! asked m) {:started "c"})
                    runtime/await-verb!         (fn [& _] {:exit 0 :out "{}"})]
        (#'provision/run-in-verb-container! (provision/verb-argv {:nido-dir "/n"} (merge {:unit "u" :project "brian"} a)) 1000))
      (is (= "u" (:session @asked)) (pr-str a)))))

(deftest a-verb-given-up-on-is-ended
  ;; [external-calls-are-bounded-by-reconcile]: left running it holds the session's lock
  (let [argv  (provision/verb-argv {:nido-dir "/n"} {:unit "u" :project "brian" :want :destroyed})
        asked (atom [])
        run   (fn [answer end]
                (reset! asked [])
                (with-redefs [runtime/start-session-verb! (constantly {:started "0123456789ab"})
                              runtime/await-verb!         (constantly answer)
                              runtime/end-verb!           (fn [_ id] (swap! asked conj id) end)]
                  (#'provision/run-in-verb-container! argv 1000)))]
    (is (= {:exit nil :out "so far"} (run {:exit nil :out "so far"} {:ended true})))
    (is (= ["0123456789ab"] @asked))
    (is (re-find #"0123456789ab may still run: no answer" (:out (run {:exit nil :out ""} {:ended false :why "no answer"}))))
    (run {:exit 1 :out ""} nil)
    (is (= [] @asked) "one that ended by itself is not")))

;; A held session brought up under its own name lands on a fresh runtime, off the database its
;; workstream's runtime was isolated onto, and the migration guard refuses it on the shared cluster.
(deftest a-workstreams-session-is-brought-up-on-the-workstreams-runtime
  (let [argv (fn [a] (provision/verb-argv {:nido-dir "/n"} (merge {:unit "u" :project "brian"} a)))]
    (is (= [":runtime-key" "ws-1"] (take-last 2 (argv {:want :up :ws "brian/ws-1"}))))
    (is (not-any? #{":runtime-key"} (argv {:want :up :ws "run:brian/recover-1"})) "a run's on its own")
    (is (= [":runtime-key" "ws-1"] (take-last 2 (argv {:want :stopped :ws "brian/ws-1"})))
        "a stop names it too: its session's registry entry may be gone")
    (is (not-any? #{":runtime-key"} (argv {:want :destroyed :ws "brian/ws-1"})))))

(def ^:private refusal-out
  (str "Refusing to destroy session nido: /src/nido is not its own to remove\n"
       (pr-str {:error "Refusing to destroy session nido: /src/nido is not its own to remove"
                :refused :not-owned :path "/src/nido" :why-kept "/src/nido is not its own"})))

(deftest a-destroy-the-verb-refused-is-recorded-refused
  (let [a {:ws "nido/ws-1" :unit "u" :attempt "a1"}
        cmd #(:command (provision/outcome-command (assoc a :want %) {:exit 1 :out refusal-out}))]
    (is (= :refused (:outcome (cmd :destroyed))))
    (is (re-find #"/src/nido is not its own" (:detail (cmd :destroyed))) "carrying the refusal's detail")
    (is (= "/src/nido is not its own" (:why-kept (cmd :destroyed))) "and the reason a page shows, apart")
    (testing "one refused for the uncommitted work it would take is recorded the same"
      (is (= :refused (:outcome (:command (provision/outcome-command
                                           (assoc a :want :destroyed)
                                           {:exit 1 :out "{:error \"x\" :refused :uncommitted-work :path \"/w\"}"}))))))
    (testing "any other attempt that meets the refusal is an ordinary failure, with its detail"
      (doseq [w [:up :stopped]]
        (is (= :failed (:outcome (cmd w))))
        (is (re-find #"not its own" (:detail (cmd w))))
        (is (not (contains? (cmd w) :why-kept)))))
    (testing "an untyped failure of a destroy stays :failed"
      (is (= :failed (:outcome (:command (provision/outcome-command (assoc a :want :destroyed)
                                                                    {:exit 1 :out "{:error \"jj lock\"}"}))))))))

(deftest a-units-session-is-named-by-its-unit-unless-it-was-adopted
  (is (= "u" (provision/session-name {:unit "u"})) "no cwd yet")
  (is (= "u" (provision/session-name {:unit "u" :cwd "/wt/u"})))
  (is (= "feat/x" (provision/session-name {:unit "feat/x" :cwd "/wt/feat/x"}))
      "a slash-namespaced unit keeps its whole id, whose worktree-path the cwd is")
  (is (= "nido" (provision/session-name {:unit "ws-1-unit" :cwd "/home/me/Code/nido"}))
      "an adopted cwd keeps its own name")
  (is (= "barfoo" (provision/session-name {:unit "foo" :cwd "/wt/barfoo"}))
      "a cwd ending in the id's characters but not its segment is not the unit's"))

(deftest an-up-carries-the-dirs-the-verb-named-writable
  (let [a   {:ws "nido/ws-1" :unit "u" :attempt "a1" :want :up}
        cmd #(:command (provision/outcome-command a {:exit 0 :out (pr-str %)}))]
    (is (= ["/w/canvas"] (:writable (cmd {:cwd "/w" :writable ["/w/canvas"]})))
        "as opaque paths, the way the verb gave them")
    (is (not (contains? (cmd {:cwd "/w"}) :writable)) "a project with no declaration names none")))

(deftest the-removal-port-destroys-the-units-session-through-the-verb
  (let [argvs  (atom [])
        remove (provision/remover {:nido-dir "/n"
                                   :run-verb (fn [argv _] (swap! argvs conj argv)
                                               {:exit 0 :out (pr-str {:destroyed true})})})
        env    (remove {:ws "nido/ws-1" :unit "u" :attempt "u destroyed 1" :want :destroyed
                        :project "nido" :cwd "/wt/u"})]
    (is (= [["bb" "--config" "/n/bb.edn" "nido:session:provision" ":project" "nido" ":want" "destroyed"
             "u" ":path" "/wt/u" ":for-ws" "nido/ws-1"]]
           @argvs)
        "naming the workstream it was for, which the kept work of a destroyed session records")
    (is (= {:key "provision/nido/ws-1/u/u destroyed 1" :ws "nido/ws-1"
            :command {:command :record-provision-outcome :unit "u" :attempt "u destroyed 1" :want :destroyed
                      :outcome :done}}
           env))
    (testing "a refusal is recorded refused, so it is never made again"
      (is (= :refused (get-in ((provision/remover {:nido-dir "/n" :run-verb (fn [_ _] {:exit 1 :out refusal-out})})
                               {:ws "nido/ws-1" :unit "u" :attempt "a"})
                              [:command :outcome]))))))

(defn- step! [s c]
  (let [[s2 _ r] (d/step s c)]
    (assert (nil? r) (pr-str r c))
    s2))

(def ^:private opened
  (-> (assoc d/empty-state :identity {:project :p :created-at "2026-12-11T00:00:00Z"})
      (step! {:command :open-unit :unit "u" :project "p" :goal "g"})))

(def ^:private up (step! opened {:command :record-provision-outcome :unit "u" :attempt "a" :want :up :outcome :done
                                 :cwd "/wt/u"}))

(def ^:private merged (step! up {:command :record-merge :unit "u"}))

(defn- control
  "Control as the core wires it, kept in atoms: the attempts being made, and what failed of them."
  []
  (let [kept (atom {})]
    {:in-flight (atom #{})
     :attempt   (fn [ws unit] (get @kept [ws unit]))
     :attempt!  (fn [ws unit a] (if a (swap! kept assoc [ws unit] a) (swap! kept dissoc [ws unit])))
     :kept      kept}))

(defn- await-until [f ms]
  (let [end (+ (System/currentTimeMillis) ms)]
    (loop [] (or (f) (when (< (System/currentTimeMillis) end) (Thread/sleep 20) (recur))))))

(defn- provisioner
  "A provisioner over `c` whose verb answers `answer` (fn [argv] -> {:exit :out}); every argv it
   ran in `ran`, every command it posted in `posted`."
  [c ran posted answer]
  ;; the writer answers each post with its outcome
  (provision/start {:submit   (fn [env] (swap! posted conj (:command env)) (doto (promise) (deliver {:events []})))
                    :control  c :nido-dir "/n"
                    :run-verb (fn [argv _] (swap! ran conj argv) (answer argv))}))

(deftest the-provisioner-makes-what-is-owed-and-posts-its-outcome-at-its-want
  (let [c (control) ran (atom []) posted (atom [])
        p (provisioner c ran posted (fn [_] {:exit 0 :out (pr-str {:cwd "/wt/u"})}))]
    (try
      (provision/changed! p [{:ws "p/ws" :state opened :pos 1}])
      (is (await-until #(seq @posted) 5000))
      (is (= [["bb" "--config" "/n/bb.edn" "nido:session:provision" ":project" "p" ":want" "up" "u"
             ":for-ws" "p/ws" ":for-unit" "u" ":runtime-key" "ws"]]
             @ran))
      (is (= [{:unit "u" :want :up :outcome :done :cwd "/wt/u"}]
             (map #(select-keys % [:unit :want :outcome :cwd]) @posted)))
      (is (await-until #(empty? @(:in-flight c)) 1000) "its claim released once it is made")
      (is (empty? @(:kept c)) "a success keeps nothing")
      (finally ((:stop p))))))

(deftest the-provisioner-makes-no-attempt-another-is-making
  (let [c (control) ran (atom []) posted (atom [])
        p (provisioner c ran posted (fn [_] {:exit 0 :out "{}"}))]
    (try
      (swap! (:in-flight c) conj ["p/ws" "u"])
      (provision/changed! p [{:ws "p/ws" :state opened :pos 1}])
      (Thread/sleep 200)
      (is (empty? @ran))
      (finally ((:stop p))))))

(deftest a-unit-skipped-while-another-attempt-ran-is-made-once-that-one-is-over
  ;; nothing need commit for it to be looked at again: the reaper's removal, or a post refused
  (let [of policy/of]
    (with-redefs [policy/of (fn [path] (if (= path [:provision :in-flight-recheck-ms]) 100 (of path)))]
      (let [c (control) ran (atom []) posted (atom [])
            p (provisioner c ran posted (fn [_] {:exit 0 :out (pr-str {:cwd "/wt/u"})}))]
        (try
          (swap! (:in-flight c) conj ["p/ws" "u"])
          (provision/changed! p [{:ws "p/ws" :state opened :pos 1}])
          (Thread/sleep 250)
          (is (empty? @ran) "not while the other runs")
          (swap! (:in-flight c) disj ["p/ws" "u"])
          (is (await-until #(seq @ran) 5000) "made once it is over")
          (finally ((:stop p))))))))

(deftest an-older-snapshot-never-replaces-a-newer-one
  (let [c (control) ran (atom []) posted (atom [])
        p (provisioner c ran posted (fn [_] {:exit 0 :out (pr-str {:cwd "/wt/u"})}))
        closed (step! merged {:command :close-workstream})]
    (try
      (provision/changed! p [{:ws "p/ws" :state closed :pos 5}])
      (provision/changed! p [{:ws "p/ws" :state opened :pos 3}])
      (Thread/sleep 200)
      (is (empty? @ran) "the stale open state is not acted on")
      (finally ((:stop p))))))

(deftest the-provisioner-leaves-a-destroy-to-the-reaper
  (let [c (control) ran (atom []) posted (atom [])
        p (provisioner c ran posted (fn [_] {:exit 0 :out "{}"}))
        closed (step! merged {:command :close-workstream})]
    (try
      (is (= [:destroyed] (map :want (d/sessions-owed closed))))
      (provision/changed! p [{:ws "p/ws" :state closed :pos 1}])
      (Thread/sleep 200)
      (is (empty? @ran))
      (finally ((:stop p))))))

(deftest a-failed-stop-is-made-again-after-its-backoff-with-nothing-written-meanwhile
  (with-redefs [policy/backoff-ms (fn [_ _] 150)]
    (let [c (control) ran (atom []) posted (atom [])
          p (provisioner c ran posted (fn [_] {:exit 1 :out (pr-str {:error "jj lock"})}))]
      (try
        (is (= [:stopped] (map :want (d/sessions-owed merged))))
        (provision/changed! p [{:ws "p/ws" :state merged :pos 1}])
        (is (await-until #(>= (count @ran) 3) 5000) "made again on the provisioner's own timer")
        (is (= [{:want :stopped :outcome :failed :detail "jj lock"}]
               (map #(select-keys % [:want :outcome :detail]) @posted))
            "only the first failure is written")
        (is (= "jj lock" (:reason (get @(:kept c) ["p/ws" "u"]))))
        (finally ((:stop p)))))))

(deftest a-failed-up-is-posted-every-time-and-kept-nothing-of
  (let [c (control) ran (atom []) posted (atom [])
        p (provisioner c ran posted (fn [_] {:exit 1 :out (pr-str {:error "no disk"})}))]
    (try
      (provision/changed! p [{:ws "p/ws" :state opened :pos 1}])
      (is (await-until #(seq @posted) 5000))
      (is (await-until #(empty? @(:in-flight c)) 1000))
      (provision/changed! p [{:ws "p/ws" :state opened :pos 2}])
      (is (await-until #(= 2 (count @posted)) 5000) "the conductor hears each; it retries, not control")
      (is (= [:failed :failed] (map :outcome @posted)))
      (is (empty? @(:kept c)))
      (finally ((:stop p))))))

;; ── settle: what of an attempt's outcome is written ──────────────────────────

(defn- outcome [want o & [detail]]
  {:key "k" :ws "p/ws"
   :command (cond-> {:command :record-provision-outcome :unit "u" :attempt "a" :want want :outcome o}
              detail (assoc :detail detail))})

(deftest settle-writes-what-adds-something-and-keeps-what-failed
  (let [base (policy/of [:provision :backoff])
        cap  (policy/of [:provision :max-attempts])
        failing {:want :stopped :n 1 :reason "x" :next-at 0}]
    (testing "a success is written and forgets what failed"
      (is (= [(outcome :stopped :done) nil] (provision/settle (outcome :stopped :done) failing :stopped 0)))
      (is (= [(outcome :destroyed :refused "r") nil]
             (provision/settle (outcome :destroyed :refused "r") nil :destroyed 0))
          "a refusal too: it is terminal, never made again"))
    (testing "a failed up is always written and kept nothing of"
      (is (= [(outcome :up :failed "x") nil] (provision/settle (outcome :up :failed "x") nil :up 0)))
      (is (= [(outcome :up :failed "x") nil]
             (provision/settle (outcome :up :failed "x") {:want :up :n 3 :reason "x" :next-at 0} :up 0))))
    (testing "a stop's first failure is written, and kept"
      (is (= [(outcome :stopped :failed "x") {:want :stopped :n 1 :reason "x" :next-at (+ 1000 (policy/backoff-ms base 1))}]
             (provision/settle (outcome :stopped :failed "x") nil :stopped 1000)))
      (is (= 1 (:n (second (provision/settle (outcome :stopped :failed "x") {:want :destroyed :n 4 :reason "x"}
                                              :stopped 0))))
          "a failure at another want counts from one"))
    (testing "the same failure again is not written, and waits longer"
      (is (= [nil {:want :stopped :n 2 :reason "x" :next-at (+ 1000 (policy/backoff-ms base 2))}]
             (provision/settle (outcome :stopped :failed "x") failing :stopped 1000))))
    (testing "a changed reason is written"
      (let [[post rec] (provision/settle (outcome :stopped :failed "y") failing :stopped 0)]
        (is (= (outcome :stopped :failed "y") post))
        (is (= {:n 2 :reason "y"} (select-keys rec [:n :reason])))))
    (testing "at the policy's cap it is written as a give-up"
      (let [[post rec] (provision/settle (outcome :destroyed :failed "x") {:want :destroyed :n (dec cap) :reason "x"}
                                         :destroyed 0)]
        (is (true? (get-in post [:command :gave-up?])))
        (is (= cap (:n rec)))))))

(deftest an-attempt-waits-out-only-its-own-wants-backoff
  (is (false? (provision/backing-off? nil :stopped 0)))
  (is (true? (provision/backing-off? {:want :stopped :next-at 10} :stopped 9)))
  (is (false? (provision/backing-off? {:want :stopped :next-at 10} :stopped 10)) "its time come")
  (is (false? (provision/backing-off? {:want :stopped :next-at 10} :destroyed 0)) "another want's")
  (is (false? (provision/backing-off? {:want :up :next-at 10} :up 0)) "an up never waits: the conductor retries it"))

(deftest an-attempt-key-is-claimed-once-at-a-time
  (let [c {:in-flight (atom #{})}]
    (is (true? (provision/claim! c ["p/ws" "u"])))
    (is (false? (provision/claim! c ["p/ws" "u"])))
    (is (true? (provision/claim! c ["p/ws" "v"])))
    (swap! (:in-flight c) disj ["p/ws" "u"])
    (is (true? (provision/claim! c ["p/ws" "u"])) "free again once released")))

(deftest a-record-at-the-cap-no-longer-stands-and-only-a-decided-answer-counts
  (let [cap (policy/of [:provision :max-attempts])]
    (is (nil? (provision/standing {:want :stopped :n cap :next-at 0 :reason "x"}))
        "its give-up holds the want off; once a retry lifts it, the attempts start over")
    (is (= {:want :stopped :n 1 :next-at 0 :reason "x"} (provision/standing {:want :stopped :n 1 :next-at 0 :reason "x"}))))
  (is (provision/answered? {:events []}))
  (is (provision/answered? {:refused {:reason :x}}))
  (is (not (provision/answered? nil)) "timed out")
  (is (not (provision/answered? {:error "writer failed"}))))
