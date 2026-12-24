(ns nido.coordinator.lane.establish-test
  "lane-establish: an Establish workstream is started with its unit opened on the guideline; only
   its own session proposes, and a proposal that does not parse is refused :invalid; confirming an
   established proposal waits for what it leverages to be on main, then concludes and closes the
   workstream; a rejection is told to the conductor once; and an established conclusion is worded
   for a drain's coordinator."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.lane.establish :as lane]
   [nido.coordinator.record.establish :as est]
   [nido.coordinator.record.workstream :as ws]
   [nido.platform.core :as core]
   [nido.coordinator.work :as work]
   [nido.platform.project :as project]))

(def ^:private p :nido)

(defn- fake-core []
  (let [states (atom {}) opened (atom [])]
    {:states  states
     :opened  opened
     :open!   (fn [_ ws-id brief] (swap! opened conj [ws-id brief]))
     :state   (fn [_ ws-id] (get @states ws-id {}))
     :notice! (fn [_ ws-id k text]
                (when-not (get-in @states [ws-id :notices k])
                  (swap! states assoc-in [ws-id :notices k] text)))
     ;; as the core decides :close-workstream: refused while a unit is open
     :close!  (fn [_ ws-id]
                (if-let [open (seq (get-in @states [ws-id :open-units]))]
                  {:refused {:reason :units-not-landed :units (vec open)}}
                  (do (swap! states assoc-in [ws-id :closed?] true) {:events [{:event :workstream-closed}]})))}))

(defn- with-tmp [f]
  (let [tmp (fs/create-temp-dir)]
    (try (with-redefs [core/nido-root (constantly (str tmp))]
           (f (fake-core)))
         (finally (fs/delete-tree tmp)))))

(defn- as-session
  "Run `f` as if from `ws-id`'s own session."
  [ws-id f]
  (with-redefs-fn {#'lane/calling-ws (fn [] [(name p) ws-id])} f))

(def ^:private established
  "{:outcome :established :pattern \"every reader goes through the door\"
    :edge-cases [\"a reader inside the door\"]
    :leverages {:own-landing? false :commits [\"abcdef1\"]}
    :counter {:command \"bb countdown\"}}")

(deftest start-opens-the-unit-on-the-guideline
  (with-tmp
    (fn [core]
      (let [id (lane/start! core p "readers go through the door")
            [[opened brief]] @(:opened core)]
        (is (est/establish? (ws/read-ws p id)))
        (is (= id opened))
        (is (str/includes? brief "nido:establish:propose") "the guideline names the propose verb")
        ;; A claim's verdict lapses with the code it reads, never with a text file, so this is
        ;; what fails when the guideline stops saying it.
        (is (str/includes? brief "**Propose before you land anything.**") "and the order")
        (is (str/includes? brief "readers go through the door") "and the candidate is told")))))

(deftest only-the-workstreams-own-session-proposes
  (with-tmp
    (fn [core]
      (let [id (lane/start! core p "candidate")]
        (with-redefs-fn {#'lane/calling-ws (constantly nil)}
          #(is (thrown-with-msg? clojure.lang.ExceptionInfo #"own session"
                                 (lane/propose! p id established))))
        (as-session id
                    #(do (is (= :invalid (:refused (lane/propose! p id "{:outcome :established}"))))
                         (is (= :invalid (:refused (lane/propose! p id "{:outcome"))))
                         (is (pos-int? (:seq (lane/propose! p id established))))))))))

(deftest confirm-waits-for-the-leverage-on-main
  (with-tmp
    (fn [core]
      (let [id (lane/start! core p "candidate")
            n  (:seq (as-session id #(lane/propose! p id established)))]
        (with-redefs-fn {#'lane/on-main? (constantly false)}
          #(let [r (lane/confirm! core p id n)]
             (is (= :not-on-main (:refused r)))
             (is (= ["abcdef1"] (:missing r)))
             (is (nil? (est/conclusion (ws/read-ws p id))))))
        (with-redefs-fn {#'lane/on-main? (constantly true)}
          #(is (pos-int? (:seq (lane/confirm! core p id n)))))
        (let [w (ws/read-ws p id)]
          (is (= :established (est/establish-position w)))
          (is (ws/closure w) "confirming closes the workstream on its ledger")
          (is (get-in @(:states core) [id :closed?]) "and in the core"))
        (testing "the conclusion as a drain's coordinator is told it"
          (let [t (lane/conclusion-text p id)]
            (is (str/includes? t "every reader goes through the door"))
            (is (str/includes? t "a reader inside the door"))
            (is (str/includes? t "abcdef1"))
            (is (str/includes? t "bb countdown"))))))))

(deftest an-invalidated-conclusion-gives-no-drain-text
  (with-tmp
    (fn [core]
      (let [id (lane/start! core p "candidate")
            n  (:seq (as-session id #(lane/propose! p id "{:outcome :invalidated :counterexample \"the cache\"}")))]
        (is (pos-int? (:seq (lane/confirm! core p id n))))
        (is (= :invalidated (est/establish-position (ws/read-ws p id))))
        (is (nil? (lane/conclusion-text p id)))))))

(deftest a-rejection-is-told-to-the-conductor-once
  (with-tmp
    (fn [core]
      (let [id (lane/start! core p "candidate")
            n  (:seq (as-session id #(lane/propose! p id established)))]
        (is (thrown? clojure.lang.ExceptionInfo (lane/reject! core p id n "  ")))
        (is (pos-int? (:seq (lane/reject! core p id n "the counter misses generated code"))))
        (is (str/includes? (get-in @(:states core) [id :notices (str "establish-rejected-" n)])
                           "the counter misses generated code"))
        (is (= :not-pending (:refused (lane/reject! core p id n "again"))))))))

(deftest a-close-the-core-refuses-records-nothing
  (with-tmp
    (fn [core]
      (let [id (lane/start! core p "candidate")
            n  (:seq (as-session id #(lane/propose! p id "{:outcome :invalidated :counterexample \"the cache\"}")))]
        (swap! (:states core) assoc-in [id :open-units] ["establish-1"])
        (let [r (lane/confirm! core p id n)]
          (is (= :core-refused (:refused r)))
          (is (str/includes? (:why r) "units-not-landed")))
        (let [w (ws/read-ws p id)]
          (is (nil? (est/conclusion w)) "nothing concluded while the core stays open")
          (is (nil? (ws/closure w)) "nor closed on the ledger"))
        (swap! (:states core) update id dissoc :open-units)
        (is (pos-int? (:seq (lane/confirm! core p id n))) "once the core closes, the confirm goes through")
        (is (ws/closure (ws/read-ws p id)))
        (is (get-in @(:states core) [id :closed?]))))))

(deftest a-reject-racing-a-confirm-waits-for-its-decision
  (with-tmp
    (fn [core]
      (let [id     (lane/start! core p "candidate")
            n      (:seq (as-session id #(lane/propose! p id "{:outcome :invalidated :counterexample \"the cache\"}")))
            racing (atom nil)
            core   (assoc core :close!
                          (fn [pr ws-id]
                            ;; a person's Reject arriving while the confirm closes the core
                            (let [f (future (lane/reject! core p id n "too soon"))]
                              (reset! racing f)
                              (deref f 300 nil))
                            ((:close! core) pr ws-id)))]
        (is (pos-int? (:seq (lane/confirm! core p id n))))
        (is (= :concluded (:refused @@racing)) "the rejection finds the proposal concluded")
        (let [w (ws/read-ws p id)]
          (is (= :invalidated (est/establish-position w)))
          (is (ws/closure w))
          (is (get-in @(:states core) [id :closed?])))))))

(deftest a-confirm-repeated-finishes-the-closing
  (with-tmp
    (fn [core]
      (let [id (lane/start! core p "candidate")
            n  (:seq (as-session id #(lane/propose! p id "{:outcome :invalidated :counterexample \"the cache\"}")))]
        (is (pos-int? (:seq (with-redefs [ws/close! (fn [& _] (throw (ex-info "ledger down" {})))]
                              (try (lane/confirm! core p id n) (catch Exception _ {:seq 1}))))))
        (is (nil? (ws/closure (ws/read-ws p id))) "the first confirm concluded but did not close")
        (is (pos-int? (:seq (lane/confirm! core p id n))) "confirming again is answered")
        (is (ws/closure (ws/read-ws p id)) "and closes it on its ledger")))))

(deftest a-rejection-whose-telling-failed-is-told-on-retry
  (with-tmp
    (fn [core]
      (let [id (lane/start! core p "candidate")
            n  (:seq (as-session id #(lane/propose! p id established)))
            k  (str "establish-rejected-" n)]
        (is (thrown? clojure.lang.ExceptionInfo
                     (lane/reject! (assoc core :notice! (fn [& _] (throw (ex-info "core down" {}))))
                                   p id n "the counter misses generated code")))
        (is (nil? (get-in @(:states core) [id :notices k])))
        (is (= :not-pending (:refused (lane/reject! core p id n "again"))))
        (is (str/includes? (get-in @(:states core) [id :notices k]) "the counter misses generated code")
            "the recorded reason is told, once the retry gets through")))))

(deftest a-start-whose-open-fails-leaves-no-workstream-stress-testing
  (with-tmp
    (fn [core]
      (let [before (set (map :id (ws/project-records p)))]
        (is (thrown? clojure.lang.ExceptionInfo
                     (lane/start! (assoc core :open! (fn [& _] (throw (ex-info "core refused" {}))))
                                  p "candidate")))
        (let [[w] (remove #(before (:id %)) (ws/project-records p))]
          (is (est/establish? w))
          (is (= :closed-unconcluded (est/establish-position (ws/read-ws p (:id w)))))
          (is (true? (get-in @(:states core) [(:id w) :closed?])) "and it is closed in the core too"))))))

(deftest a-start-that-fails-with-the-core-away-still-says-why-and-its-close-is-carried-later
  (with-tmp
    (fn [core]
      (let [away (fn [why] (fn [& _] (throw (ex-info why {}))))]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no open"
                              (lane/start! (assoc core :open! (away "no open") :close! (away "no close")) p "candidate")))
        (let [[w] (ws/project-records p {:open? true})]
          (is (= :dropped (:outcome (ws/closure w))))
          (is (= [(:id w)] (work/carry-closes! p)))
          (is (empty? (ws/project-records p {:open? true}))))))))

(defn- sh! [dir & argv]
  (let [r (apply babashka.process/shell {:dir (str dir) :out :string :err :string :continue true} argv)]
    (assert (zero? (:exit r)) (str argv (:err r)))
    (str/trim (:out r))))

(deftest only-a-commit-id-main-holds-is-on-main
  (let [dir (fs/create-temp-dir)]
    (try
      (sh! dir "jj" "git" "init")
      (sh! dir "jj" "describe" "-m" "on main")
      (sh! dir "jj" "bookmark" "create" "main" "-r" "@")
      (let [a (sh! dir "jj" "log" "--no-graph" "-r" "@" "-T" "commit_id")]
        (sh! dir "jj" "new" "-m" "not on main")
        (let [b (sh! dir "jj" "log" "--no-graph" "-r" "@" "-T" "commit_id")]
          (with-redefs [project/list-projects (constantly {"nido" {:directory (str dir)}})]
            (is (#'lane/on-main? p a))
            (is (#'lane/on-main? p (subs a 0 8)) "a prefix of it")
            (is (not (#'lane/on-main? p b)))
            (is (not (#'lane/on-main? p (str b " | main"))) "an expression naming main besides is no commit")
            (let [hex-name (if (str/starts-with? a "dead") "beefbeef" "deadbeef")]
              (sh! dir "jj" "bookmark" "create" hex-name "-r" a)
              (is (not (#'lane/on-main? p hex-name))
                  "a bookmark named in hex, pointing at main, is not the commit it spells")))))
      (finally (fs/delete-tree dir)))))

(deftest a-branch-named-in-hex-is-not-the-commit-it-spells
  (let [dir (fs/create-temp-dir)]
    (try
      (sh! dir "git" "init" "-q" "-b" "main")
      (sh! dir "git" "-c" "user.name=t" "-c" "user.email=t@t" "commit" "-q" "--allow-empty" "-m" "on main")
      (let [a        (sh! dir "git" "rev-parse" "main")
            hex-name (if (str/starts-with? a "dead") "beefbeef" "deadbeef")]
        (sh! dir "git" "branch" hex-name "main")
        (with-redefs [project/list-projects (constantly {"nido" {:directory (str dir)}})]
          (is (#'lane/on-main? p (subs a 0 8)) "the commit's own prefix is on main")
          (is (not (#'lane/on-main? p hex-name)) "a branch named in hex, pointing at main, is not")))
      (finally (fs/delete-tree dir)))))

(deftest a-commit-on-main-is-read-from-a-jj-workspace-too
  (let [tmp  (fs/create-temp-dir)
        repo (fs/path tmp "repo")
        ws   (fs/path tmp "ws")]
    (try
      (fs/create-dirs repo)
      (sh! repo "jj" "git" "init" "--no-colocate")
      (sh! repo "jj" "describe" "-m" "on main")
      (sh! repo "jj" "bookmark" "create" "main" "-r" "@")
      (let [a (sh! repo "jj" "log" "--no-graph" "-r" "@" "-T" "commit_id")]
        (sh! repo "jj" "workspace" "add" "--name" "other" (str ws))
        (with-redefs [project/list-projects (constantly {"nido" {:directory (str ws)}})]
          (is (#'lane/on-main? p (subs a 0 8))
              "a workspace, whose .jj/repo is a pointer, is read through jj")))
      (finally (fs/delete-tree tmp)))))

(deftest a-landing-through-a-pull-request-is-in-the-drain-text
  (with-tmp
    (fn [core]
      (let [id (lane/start! core p "candidate")
            n  (:seq (as-session id #(lane/propose! p id "{:outcome :established :pattern \"the door\"
                                                          :edge-cases [\"inside\"]
                                                          :leverages {:own-landing? true :commits []}
                                                          :counter {:command \"bb countdown\"}}")))]
        (ws/append-entry! p id {:kind :merged}
                          (pr-str {:format :merged :pr "acme/nido#42"
                                   :url "https://github.com/acme/nido/pull/42" :title "the door"}))
        (is (pos-int? (:seq (lane/confirm! core p id n))))
        (let [t (lane/conclusion-text p id)]
          (is (str/includes? t "acme/nido#42") "the PR landing is named")
          (is (not (str/includes? t "leverages nothing new"))))))))
