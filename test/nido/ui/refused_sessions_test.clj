(ns nido.ui.refused-sessions-test
  "A unit session whose destroy was refused is listed on the Operations page — closed and discarded
   workstreams included — with its workstream, unit and the path kept."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.core.client :as client]
   [nido.core.domain :as d]
   [nido.core.replica]
   [nido.coordinator.work :as work]
   [nido.platform.core :as core]
   [nido.platform.project :as project]
   [nido.ui.views :as views]))

(def ^:private no-schedules
  "What the schedules view answers where no project declares a scheduled trigger."
  {:schedules [] :unavailable {}})

(def ^:private host {:cores 4 :load nil :memory nil :disk nil :coordinator nil :kinds nil :need nil})

(defn- commit! [ws-id cmds]
  (doseq [[i c] (map-indexed vector cmds)]
    (let [o (client/command! (client/ws-key :nido ws-id) (str ws-id "-" i) c)]
      (when (:refused o) (throw (ex-info "refused" {:command c :outcome o}))))))

(defn- refused-unit [unit cwd ends]
  (concat [{:command :create-workstream
            :identity {:project :nido :external-refs [] :created-at "2026-11-26T00:00:00Z"}}
           {:command :open-unit :unit unit :project "nido" :goal "g"}
           {:command :record-provision-outcome :unit unit :attempt "up" :want :up :outcome :done :cwd cwd}]
          ends
          [{:command :record-provision-outcome :unit unit :attempt "d" :want :destroyed :outcome :refused
            :detail   (str "Refusing to destroy session " unit ": " cwd " holds work. Commit it, or destroy with :force true.")
            :why-kept (str "Refusing to destroy session " unit ": " cwd " holds work. Commit it.")}]))

(deftest a-summary-carries-refused-sessions-only-when-there-is-one
  (is (not (contains? (d/summary d/empty-state) :refused-sessions))
      "so a summary stored before the key existed still reads equal to its state's")
  (let [s (reduce (fn [s c] (first (d/step s c))) d/empty-state
                  (refused-unit "u" "/src/nido" [{:command :record-merge :unit "u"} {:command :close-workstream}]))]
    (is (= [{:unit "u" :cwd "/src/nido" 
             :detail   "Refusing to destroy session u: /src/nido holds work. Commit it, or destroy with :force true."
             :why-kept "Refusing to destroy session u: /src/nido holds work. Commit it."}]
           (:refused-sessions (d/summary s))))))

(deftest refused-sessions-are-read-on-every-workstream-of-every-project
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root        (constantly (str tmp))
                    project/list-projects (fn [] {:nido {:directory (str tmp)}})]
        (commit! "ws-closed" (refused-unit "a" "/src/nido" [{:command :record-merge :unit "a"}
                                                            {:command :close-workstream}]))
        (commit! "ws-discarded" (refused-unit "b" "/home/me/Code/nido" [{:command :retract-unit-goal :unit "b"}
                                                                       {:command :discard-workstream}]))
        (commit! "ws-open" [{:command :create-workstream
                             :identity {:project :nido :external-refs [] :created-at "2026-11-26T00:00:00Z"}}
                            {:command :open-unit :unit "c" :project "nido" :goal "g"}])
        (let [[rs reads] (nido.core.replica/traced #(work/refused-sessions))]
          (is (contains? reads [:prefix "nido/"])
              "read through the replica, so the page is told when a workstream of the project moves")
          (is (= [["ws-closed" "a" "/src/nido" true false]
                  ["ws-discarded" "b" "/home/me/Code/nido" false true]]
                 (mapv (juxt :ws :unit :path :closed? :discarded?) rs)))
          (testing "and listed on the Operations page with workstream, unit and kept path"
            (let [html (str (views/operations-home-fragment
                             (views/operations-home-cards nil [] {:casualties [] :refused rs} host nil no-schedules)))]
              (is (str/includes? html "Refused destroys"))
              (is (str/includes? html "2 sessions kept"))
              (doseq [s ["nido/ws-closed" "unit a" "/src/nido" "nido/ws-discarded" "(discarded)" "/home/me/Code/nido"
                         "Refusing to destroy session a: /src/nido holds work. Commit it."]]
                (is (str/includes? html s) s))
              (is (not (str/includes? html ":force")) "the card names no way to lose the work")
              (let [html (str (views/operations-home-fragment
                               (views/operations-home-cards nil [] {:casualties [] :refused (map #(dissoc % :why-kept) rs)}
                                                            host nil no-schedules)))]
                (is (str/includes? html "/home/me/Code/nido"))
                (is (not (str/includes? html ":force")) "nor for a refusal recorded with no reason of its own"))))))
      (finally (fs/delete-tree tmp)))))

(deftest the-notice-says-when-it-could-not-read-and-is-absent-when-nothing-was-refused
  (let [cards (fn [n] (str (views/operations-home-fragment (views/operations-home-cards nil [] n host nil no-schedules))))]
    (is (not (str/includes? (cards {:casualties [] :refused []}) "Refused destroys")))
    (is (not (str/includes? (cards nil) "Refused destroys")))
    (is (str/includes? (cards {:casualties [] :refused nil}) "could not be read"))))

(deftest a-runs-refused-destroy-is-listed-too
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root        (constantly (str tmp))
                    project/list-projects (fn [] {:nido {:directory (str tmp)}})]
        (doseq [[i c] (map-indexed
                       vector
                       [{:command :start-unit-of-work
                         :unit-of-work {:id "r1" :project "nido" :trigger "t" :goal "g" :payload {}
                               :fired-at "2026-11-26T00:00:00Z"}
                         :spec {:executor :claude :ask? false :instructions "/x"}}
                        {:command :record-provision-outcome :unit "r1" :attempt "up" :want :up :outcome :done
                         :cwd "/w/r1"}
                        {:command :start-job :job "r1 first" :unit "r1"
                         :spec {:executor :claude :ask? false :instructions "/x"}}
                        {:command :record-outcome :job "r1 first" :outcome :completed}])]
          (let [o (client/command! (client/unit-of-work-key :nido "r1") (str "r1-" i) c)]
            (when (:refused o) (throw (ex-info "refused" {:command c :outcome o})))))
        (let [k (client/unit-of-work-key :nido "r1")
              owed (fn [] (d/sessions-owed (client/value! (client/state k) :state)))]
          (is (= [{:unit "r1" :want :destroyed :project "nido" :cwd "/w/r1"}] (owed)) "a run whose turn ended owes its destroy")
          (doseq [[i c] (map-indexed
                         vector
                         [{:command :record-provision-outcome :unit "r1" :attempt "d" :want :destroyed :outcome :refused
                           :detail "Refusing to destroy session r1"}])]
            (let [o (client/command! k (str "r1-d-" i) c)]
              (when (:refused o) (throw (ex-info "refused" {:command c :outcome o}))))))
        (is (= [["r1" true "r1" "/w/r1"]] (mapv (juxt :ws :run? :unit :path) (work/refused-sessions)))))
      (finally (fs/delete-tree tmp)))))

(deftest a-removed-projects-refusals-stay-listed
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root        (constantly (str tmp))
                    project/list-projects (fn [] {})]
        (commit! "ws-gone" (refused-unit "a" "/src/nido" [{:command :record-merge :unit "a"}
                                                         {:command :close-workstream}]))
        (is (= [["nido" "ws-gone" "a" "/src/nido"]]
               (mapv (juxt :project :ws :unit :path) (work/refused-sessions)))
            "read off the core's records, not the project registry"))
      (finally (fs/delete-tree tmp)))))

(deftest flaky-tests-are-listed-with-the-landings-they-were-seen-on
  (let [cards #(str (views/operations-home-fragment
                     (views/operations-home-cards nil [] (assoc % :nido "docker exec nido-x-cli nido") host nil no-schedules)))]
    (let [html (cards {:casualties [] :refused []
                       :flaky [{:project "nido" :test "a.b-test/c"
                                :landings [{:ws "ws-2" :commit "0123456789ab" :at "2026-12-20T10:00:00Z"}
                                           {:ws "ws-1" :commit "ba9876543210" :at "2026-12-19T10:00:00Z"}]}]})]
      (is (str/includes? html "1 test passed only on a rerun"))
      (doseq [t ["a.b-test/c" "2 landings: " "ws-2 at 01234567 on 2026-12-20" "ws-1 at ba987654 on 2026-12-19"]]
        (is (str/includes? html t) t)))
    (is (str/includes? (cards {:casualties [] :refused [] :flaky nil}) "Flaky tests"))
    (is (not (str/includes? (cards {:casualties [] :refused [] :flaky []}) "Flaky tests")))
    (testing "an upgrade given up on is said, with why and what puts it in"
      (let [html (cards {:casualties [] :refused [] :flaky [] :upgrade {:commit "0123456789ab" :place 1 :words "the host path is gone"}})]
        (doseq [t ["Failed upgrade" "01234567" "the host path is gone" "<code>docker exec nido-x-cli nido core:upgrade</code>"]]
          (is (str/includes? html t) t)))
      (let [html (cards {:flaky [] :refused [] :upgrade {:unreadable "the core did not answer"}})]
        (doseq [t ["Whether an upgrade failed could not be read" "the core did not answer" "<code>docker exec nido-x-cli nido core:status</code>"]]
          (is (str/includes? html t) t)))
      (is (not (str/includes? (cards {:casualties [] :refused [] :flaky [] :upgrade nil}) "Failed upgrade"))))
    (testing "a command to revive is printed whole, as the others are"
      (is (str/includes? (cards {:casualties [{:project "x" :session "s"}] :refused [] :flaky []})
                         "<code>docker exec nido-x-cli nido session:revive</code>")))
    (testing "so is one cut off that nido stopped putting back"
      (let [html (cards {:casualties [] :refused [] :flaky [] :cut-off {:id "u1" :words "core set aside, and 5 recoveries failed: no space"}})]
        (doseq [t ["Cut-off upgrade" "5 recoveries failed: no space" "<code>docker exec nido-x-cli nido core:upgrade</code>"]]
          (is (str/includes? html t) t)))
      (is (not (str/includes? (cards {:casualties [] :refused [] :flaky [] :cut-off nil}) "Cut-off upgrade"))))))
