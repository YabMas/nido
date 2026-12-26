(ns nido.session.casualties-test
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.process :as process]
   [nido.session.casualties :as casualties]
   [nido.session.state :as state]))

(def ^:private boot {:id "1761000000" :began-at "2026-10-25T10:00:00Z"})

(defn- entry [id wt at]
  {:instance-id id :project-name "brian" :project-dir wt :created-at at})

(defn- with-dirs
  "Run `f` with the casualty record and the registry pointed at a temp dir and `registry`."
  [registry f]
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [state/casualties-dir (constantly (str (fs/path tmp "casualties")))
                    state/read-registry  (fn [] @registry)
                    process/host-boot    (constantly boot)]
        (f tmp))
      (finally (fs/delete-tree tmp)))))

(deftest pre-boot-is-registration-against-the-boot
  (is (casualties/pre-boot? (entry "a" "/w" "2026-10-24T12:00:00Z") boot))
  (is (not (casualties/pre-boot? (entry "a" "/w" "2026-10-25T11:00:00Z") boot)))
  (testing "no readable time is taken as old, as the prune takes it"
    (is (casualties/pre-boot? (entry "a" "/w" nil) boot))
    (is (casualties/pre-boot? (entry "a" "/w" "garbage") boot)))
  (testing "an unknown boot classifies nothing"
    (is (not (casualties/pre-boot? (entry "a" "/w" nil) nil)))))

(deftest a-loss-is-told-by-the-boot-an-entry-names-whatever-the-clock-says
  ;; a clock set forward after a sleep moves the instant the kernel says it booted at
  (let [here  (assoc (entry "brian--a" "/w" "2026-10-24T12:00:00Z") :host-boot (:id boot))
        lost  (assoc (entry "brian--b" "/w" "2026-10-25T13:00:00Z") :host-boot "1760000000")]
    (is (false? (casualties/pre-boot? here boot)))
    (is (true? (casualties/pre-boot? lost boot)))
    (let [registry (atom {})]
      (with-dirs registry
        (fn [tmp]
          (let [wt   (fn [e n] (assoc e :project-dir (str (fs/create-dirs (fs/path tmp n)))))
                owed #(mapv :instance-id (:casualties (casualties/unsettled)))
                here (wt here "a") lost (wt lost "b")]
            (reset! registry {"a" here "b" lost})
            (casualties/record! [here lost])
            (is (= ["brian--b"] (owed)) "one that runs is owed no revive, one the reboot stopped is")
            (swap! registry assoc "b" (assoc lost :host-boot (:id boot) :created-at "2026-10-25T09:00:00Z"))
            (is (= [] (owed)) "until it is brought up in this boot, by whatever clock")))))))

(deftest record-holds-pre-boot-entries-once-and-unsettled-derives-the-rest
  (let [registry (atom {})]
    (with-dirs registry
      (fn [tmp]
        (let [wt-a (str (fs/create-dirs (fs/path tmp "a")))
              wt-b (str (fs/create-dirs (fs/path tmp "b")))
              a    (entry "brian--a" wt-a "2026-10-24T12:00:00Z")
              b    (entry "brian--b" wt-b "2026-10-24T13:00:00Z")
              gone (entry "brian--gone" (str (fs/path tmp "nope")) "2026-10-24T13:00:00Z")
              new  (entry "brian--new" wt-a "2026-10-25T11:00:00Z")
              held (casualties/record! [a b gone new])]
          (is (= :held (:outcome held)))
          (is (= #{"brian--a" "brian--b" "brian--gone"} (set (map :instance-id (:held held))))
              "only what was registered before the boot")
          (casualties/record! [(assoc a :created-at "2026-10-24T09:00:00Z")])
          (is (= ["brian--a" "brian--b"] (map :instance-id (:casualties (casualties/unsettled))))
              "held once, and a casualty whose worktree is gone is owed nothing")
          (is (= "2026-10-24T12:00:00Z"
                 (:registered-at (first (:casualties (casualties/unsettled)))))
              "an instance keeps the entry it was first held with")
          (testing "coming back up after the boot settles it"
            (reset! registry {wt-b (entry "brian--b" wt-b "2026-10-25T12:00:00Z")})
            (is (= ["brian--a"] (map :instance-id (:casualties (casualties/unsettled))))))
          (testing "settle! settles"
            (is (true? (casualties/settle! (:casualties (casualties/unsettled)))))
            (is (= [] (:casualties (casualties/unsettled))))))))))

(deftest record-holds-only-what-could-come-back-and-each-instance-once
  (with-dirs (atom {})
    (fn [tmp]
      (let [wt (str (fs/create-dirs (fs/path tmp "a")))
            {:keys [held]} (casualties/record! [(entry "brian--a" wt nil)
                                                {:instance-id "brian--a" :project-dir wt :project-name "brian"}
                                                {:instance-id "p--fixture" :session-name "a"}])]
        (is (= ["brian--a"] (map :instance-id held)))
        (is (= {:casualties ["brian--a"] :unreadable []}
               (update (casualties/unsettled) :casualties #(mapv :instance-id %))))))))

(deftest a-bad-entry-is-reported-without-costing-its-neighbours
  (with-dirs (atom {})
    (fn [tmp]
      (let [wt  (str (fs/create-dirs (fs/path tmp "a")))
            dir (fs/create-dirs (fs/path tmp "casualties"))]
        (spit (str (fs/path dir "b.edn"))
              (pr-str {:boot boot :settled #{}
                       :casualties [{:instance-id "brian--a" :entry (entry "brian--a" wt nil)}
                                    {:instance-id "x" :entry {}}]}))
        (let [{:keys [casualties unreadable]} (casualties/unsettled)]
          (is (= ["brian--a"] (map :instance-id casualties)))
          (is (= 1 (count unreadable))))))))

(deftest an-unreadable-record-is-reported-not-taken-as-empty
  (with-dirs (atom {})
    (fn [tmp]
      (let [dir (fs/create-dirs (fs/path tmp "casualties"))]
        (spit (str (fs/path dir "bad.edn")) "{:boot")
        (let [{:keys [casualties unreadable]} (casualties/unsettled)]
          (is (= [] casualties))
          (is (= 1 (count unreadable))))))))

(deftest record-answers-why-it-held-nothing
  (with-redefs [process/host-boot (constantly nil)]
    (is (= {:outcome :no-boot} (casualties/record! [(entry "a" "/w" nil)]))))
  (with-redefs [process/host-boot    (constantly boot)
                state/casualties-dir (constantly "/dev/null/cannot")]
    (is (= :failed (:outcome (casualties/record! [(entry "a" "/w" nil)]))))))

(defn- on-ws [session wt at]
  (assoc (entry "brian--ws-1" wt at) :runtime-key "ws-1" :session-name session))

(deftest each-session-on-one-runtime-is-a-casualty-of-its-own
  ;; The sessions of one workstream share an instance, and each is a container of its own.
  (doseq [[how hold!] {"a reboot"  casualties/record!
                       "its stop"  (fn [es] (casualties/record-stopped!
                                             (mapv #(vector {:id "stopped-1" :began-at (:began-at boot)} %) es)))}]
    (testing how
      (let [registry (atom {})]
        (with-dirs registry
          (fn [tmp]
            (let [wt     #(str (fs/create-dirs (fs/path tmp %)))
                  before "2026-10-24T12:00:00Z"
                  owed   #(mapv :session (:casualties (casualties/unsettled)))]
              (hold! [(on-ws "mine" (wt "mine") before) (on-ws "unit" (wt "unit") before)
                      (on-ws "third" (wt "third") before)])
              (hold! [(on-ws "mine" (wt "mine") "2026-10-24T09:00:00Z")])
              (is (= ["mine" "third" "unit"] (owed)) "each is held, once")
              (reset! registry {(wt "unit") (on-ws "unit" (wt "unit") "2026-10-25T12:00:00Z")})
              (is (= ["mine" "third"] (owed)) "one that came back settles no other")
              (is (true? (casualties/settle! (filterv #(= "third" (:session %))
                                                      (:casualties (casualties/unsettled))))))
              (is (= ["mine"] (owed)) "nor does one a revive settled")
              (is (= {["brian" "third"] (:began-at boot)} (:settled (casualties/unsettled)))))))))))

(deftest a-record-settled-by-instance-is-read-still
  (with-dirs (atom {})
    (fn [tmp]
      (let [wt  #(str (fs/create-dirs (fs/path tmp %)))
            dir (fs/create-dirs (fs/path tmp "casualties"))
            h   (fn [e] {:instance-id (:instance-id e) :entry e})]
        (spit (str (fs/path dir "b.edn"))
              (pr-str {:boot boot :settled #{"brian--ws-1"}
                       :casualties [(h (on-ws "mine" (wt "mine") nil))
                                    (h (assoc (on-ws "other" (wt "other") nil) :instance-id "brian--ws-2"))]}))
        (is (= ["other"] (mapv :session (:casualties (casualties/unsettled)))))
        (let [taken (casualties/take-projects! ["brian"])]
          (is (= #{"brian--ws-1"} (:settled (first taken))) "and a split carries its mark"))))))

(deftest a-mark-by-instance-settles-every-older-loss-of-it-too
  ;; Marks from before were an instance's, and one answered for every loss of it up to its boot.
  (with-dirs (atom {})
    (fn [tmp]
      (let [wt   #(str (fs/create-dirs (fs/path tmp %)))
            dir  (fs/create-dirs (fs/path tmp "casualties"))
            rec! (fn [id began settled & sessions]
                   (spit (str (fs/path dir (str id ".edn")))
                         (pr-str {:boot {:id id :began-at began} :settled settled
                                  :casualties (vec (for [s sessions :let [e (on-ws s (wt s) nil)]]
                                                     {:instance-id (:instance-id e) :entry e}))})))
            owed #(mapv :session (:casualties (casualties/unsettled)))]
        (rec! "1" "2026-10-20T10:00:00Z" #{} "mine")
        (rec! "2" "2026-10-22T10:00:00Z" #{"brian--ws-1"} "unit")
        (is (= [] (owed)) "the older boot's session, whose own record holds no mark, was answered with it")
        (rec! "3" "2026-10-24T10:00:00Z" #{} "later")
        (is (= ["later"] (owed)) "a loss since is none it answered")))))

(deftest a-split-takes-the-mark-of-a-session-settled-through-anothers-casualty
  ;; A person's session is offered through a unit's casualty and settled as its own, in the record
  ;; that holds the unit's alone (`work/owed-revivals`): left behind, it would be offered again.
  (with-dirs (atom {})
    (fn [tmp]
      (let [wt    #(str (fs/create-dirs (fs/path tmp %)))
            other (assoc (entry "fukan--ws-2" (wt "other") nil) :project-name "fukan" :session-name "other")]
        (casualties/record! [(on-ws "unit" (wt "unit") nil) other])
        (let [[unit] (filter #(= "unit" (:session %)) (:casualties (casualties/unsettled)))]
          (casualties/settle! [(assoc unit :session "mine" :key ["brian" "mine"])
                               (assoc unit :session "theirs" :key ["fukan" "theirs"])]))
        (is (= [#{["brian" "mine"]}] (mapv :settled (casualties/take-projects! ["brian"]))))
        (is (= #{["fukan" "theirs"]} (set (keys (:settled (casualties/unsettled))))) "what stays keeps its own")))))

(deftest a-session-the-runtime-stopped-is-a-casualty-of-that-stop
  ;; r4-sessions I8: a Docker daemon restart stops every session container and leaves the host
  ;; boot as it was, so no reboot's record named them and nothing offered their revive.
  (let [now (.toEpochMilli (java.time.Instant/parse "2026-12-20T12:10:00Z"))
        e   (fn [id c at] {:instance-id id :project-name "brian" :project-dir (str "/w/" id)
                           :container c :created-at at :session-name id})
        es  [(e "a" "nido-b-brian-a" "2026-12-20T09:00:00Z")
             (e "run" "nido-b-brian-run" "2026-12-20T09:00:00Z")
             (e "fresh" "nido-b-brian-fresh" "2026-12-20T09:00:00Z")
             (e "after" "nido-b-brian-after" "2026-12-20T12:05:00Z")
             (e "nobox" nil "2026-12-20T09:00:00Z")]
        st  {"nido-b-brian-a"     {:running false :finished-at "2026-12-20T12:00:03.123Z"}
             "nido-b-brian-run"   {:running true :finished-at "0001-01-01T00:00:00Z"}
             "nido-b-brian-fresh" {:running false :finished-at "2026-12-20T12:09:30Z"}
             "nido-b-brian-after" {:running false :finished-at "2026-12-20T12:00:03Z"}}
        out (casualties/stopped es st now)]
    (is (= ["a"] (map (comp :instance-id second) out))
        "stopped, after it was registered, past the grace a down takes; a running one, one stopped a
         moment ago (a down in progress), one registered since its stop and one with no container are not")
    (is (= {:id "stopped-20261220T1200" :began-at "2026-12-20T12:00:03.123Z"} (ffirst out)))
    (let [tmp (fs/create-temp-dir)]
      (try
        (with-redefs [nido.session.state/casualties-dir (constantly (str tmp))
                      nido.session.state/read-registry (constantly {})]
          (let [wt (str (fs/create-dirs (fs/path tmp "w" "a")))]
            (is (= :held (:outcome (casualties/record-stopped!
                                    [[(ffirst out) (assoc (second (first out)) :project-dir wt)]])))))
          (is (= ["a"] (map :instance-id (:casualties (casualties/unsettled))))
              "so session:revive offers it, and the banner counts it")
          (is (= "2026-12-20T12:00:03.123Z" (:lost-at (first (:casualties (casualties/unsettled)))))
              "lost at its container's stop — what revive reads its conversation against (r6-sessions I1)"))
        (finally (fs/delete-tree tmp))))))

(deftest each-container-stopped-in-one-minute-is-lost-at-its-own-stop
  ;; r7-sessions I2: one dockerd restart stops each container at its own instant, and one
  ;; stopped-<minute> record holds them all; each casualty is lost at its own container's stop,
  ;; never the first one held that minute — a slower container's agent may write after the first
  ;; stop and before its own.
  (let [now (.toEpochMilli (java.time.Instant/parse "2026-12-20T12:10:00Z"))
        tmp (fs/create-temp-dir)
        e   (fn [id] {:instance-id id :project-name "brian"
                      :project-dir (str (fs/create-dirs (fs/path tmp "w" id)))
                      :container (str "nido-b-brian-" id) :created-at "2026-12-20T09:00:00Z"
                      :session-name id})
        st  {"nido-b-brian-quick" {:running false :finished-at "2026-12-20T12:00:00.200Z"}
             "nido-b-brian-slow"  {:running false :finished-at "2026-12-20T12:00:03Z"}}
        out (casualties/stopped [(e "quick") (e "slow")] st now)]
    (try
      (with-redefs [nido.session.state/casualties-dir (constantly (str tmp))
                    nido.session.state/read-registry (constantly {})]
        (is (= #{"stopped-20261220T1200"} (set (map (comp :id first) out))) "one record for the minute")
        (is (= :held (:outcome (casualties/record-stopped! out))))
        (is (= {"quick" "2026-12-20T12:00:00.200Z" "slow" "2026-12-20T12:00:03Z"}
               (into {} (map (juxt :instance-id :lost-at)) (:casualties (casualties/unsettled))))
            "each lost at its own container's stop"))
      (finally (fs/delete-tree tmp)))))

(deftest one-dismiss-after-a-reboot-settles-both-of-its-records
  ;; r5-sessions N1: a reboot holds a session twice — in the record of its container's stop at
  ;; shutdown and in the boot's — and a dismiss settled only the newer, so it was offered again
  (let [registry (atom {})]
    (with-dirs registry
      (fn [tmp]
        (let [wt (str (fs/create-dirs (fs/path tmp "a")))
              e  (assoc (entry "brian--a" wt "2026-10-24T12:00:00Z") :container "nido-b-brian-a")]
          (casualties/record-stopped! [[{:id "stopped-20261025T0955" :began-at "2026-10-25T09:55:00Z"} e]])
          (casualties/record! [e])
          (let [[c :as cs] (:casualties (casualties/unsettled))]
            (is (= 1 (count cs)) "offered once")
            (is (= (:id boot) (:boot-id c)) "at the newer of its two records")
            (is (true? (casualties/settle! cs))))
          (is (= [] (:casualties (casualties/unsettled))) "and once dismissed there, not offered again"))))))

(deftest brought-up-since-its-loss-is-read-against-its-own-stop
  ;; r8-sessions N3: one stopped-<minute> record; A stops at M:05 and is held, B registered at M:30
  ;; and stopped unannounced at M:50. B's entry is older than B's own loss, so B is still owed —
  ;; not read as brought up since the record's first stop.
  (let [now (.toEpochMilli (java.time.Instant/parse "2026-12-20T12:10:00Z"))
        tmp (fs/create-temp-dir)
        e   (fn [id at] {:instance-id id :project-name "brian"
                         :project-dir (str (fs/create-dirs (fs/path tmp "w" id)))
                         :container (str "nido-b-brian-" id) :created-at at :session-name id})
        a   (e "a" "2026-12-20T09:00:00Z")
        b   (e "b" "2026-12-20T12:00:30Z")
        st  {"nido-b-brian-a" {:running false :finished-at "2026-12-20T12:00:05Z"}
             "nido-b-brian-b" {:running false :finished-at "2026-12-20T12:00:50Z"}}
        out (casualties/stopped [a b] st now)]
    (try
      (with-redefs [nido.session.state/casualties-dir (constantly (str tmp))
                    nido.session.state/read-registry (constantly {"wa" a "wb" b})]
        (is (= :held (:outcome (casualties/record-stopped! out))))
        (is (= #{"a" "b"} (set (map :instance-id (:casualties (casualties/unsettled)))))
            "B, registered before its own stop, is still owed a revive"))
      (finally (fs/delete-tree tmp)))))
