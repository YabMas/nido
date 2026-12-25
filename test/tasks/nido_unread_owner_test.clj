;; test/tasks/nido_unread_owner_test.clj
(ns tasks.nido-unread-owner-test
  "A verb that works on the workstream its directory belongs to never takes one it could not read
   for none: the core out of reach is said, with why and that the verb can be run again."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.record.fabric :as rf]
   [nido.coordinator.record.workstream :as ws]
   [nido.core.client :as client]
   [nido.design.check :as design]
   [nido.review.cwd :as rcwd]
   [nido.session.lifecycle :as lifecycle]
   [tasks.nido-attach :as attach]
   [tasks.nido-design :as nido-design]
   [tasks.nido-drain :as nido-drain]
   [tasks.nido-envision :as envision]
   [tasks.nido-establish :as establish]
   [tasks.nido-owed :as owed]))

(defn- at-session
  "What `f` answers at a session's worktree whose workstream the core is asked for by `of-session`:
   [answer printed], printed being both streams. An exit is answered as {:exit code}."
  [of-session f]
  (let [out (java.io.StringWriter.)]
    (binding [*out* out *err* out]
      [(with-redefs [lifecycle/worktree-from-cwd identity
                     lifecycle/session-from-cwd  (constantly {:project "nido" :session "s1"})
                     ws/turn-ws                  (constantly nil)
                     ws/of-session               of-session
                     envision/fail!              (fn [code & lines]
                                                   (doseq [l lines] (println l))
                                                   (throw (ex-info "exit" {:exit code})))]
         (try (f)
              (catch clojure.lang.ExceptionInfo e
                (if (contains? (ex-data e) :exit) (ex-data e) (throw e)))))
       (str out)])))

(defn- core-down [& _]
  (client/value! {:unavailable {:message "the core daemon does not answer" :socket "/s"}} :states))

(defn- says-why-and-again? [out]
  (is (str/includes? out "the core daemon does not answer") "why")
  (is (str/includes? out "Run this again once the core answers") "and that it can be run again"))

(deftest a-review-verb-does-not-run-as-nobodys-when-the-owner-cannot-be-read
  (doseq [task ["nido:review:loop" "nido:review:design"]]
    (testing task
      (let [ran         (atom 0)
            [r out]     (at-session core-down #(envision/as-review-job task [":cwd" "/wt"] (fn [] (swap! ran inc))))]
        (is (= {:exit 1} r))
        (is (zero? @ran) "it would run under no wall clock and record its :review nowhere")
        (says-why-and-again? out))))
  (testing "a directory the core says no workstream owns is still reviewed here"
    (let [ran (atom 0)]
      (at-session (constantly nil) #(envision/as-review-job "nido:review:loop" [":cwd" "/wt"] (fn [] (swap! ran inc))))
      (is (= 1 @ran)))))

(deftest a-review-whose-owner-goes-unread-once-it-runs-refuses-too
  (with-redefs [nido-design/coords (constantly [:nido "/wt"])]
    (let [[r out] (at-session core-down #(#'envision/review-cmd* {:cwd "/wt"}))]
      (is (= {:exit 1} r))
      (says-why-and-again? out))))

(deftest an-acceptance-is-not-recorded-on-the-project-when-the-owner-cannot-be-read
  (let [in-project (atom 0)]
    (with-redefs [envision/accept-in-project! (fn [& _] (swap! in-project inc))]
      (let [[r out] (at-session core-down #(envision/accept-cmd ":cwd" "/wt" ":claim" "c"))]
        (is (= {:exit 1} r))
        (is (zero? @in-project))
        (says-why-and-again? out))
      (at-session (constantly nil) #(envision/accept-cmd ":cwd" "/wt" ":claim" "c"))
      (is (= 1 @in-project) "a directory no workstream owns is the project's"))))

(deftest a-retrace-does-not-pass-over-a-workstreams-ledger-it-could-not-name
  (let [carried (atom 0)
        run     (fn [of-session]
                  (with-redefs [nido-design/coords       (constantly [:nido "/wt"])
                                design/design-of         (constantly {:spec-dirs ["canvas"]})
                                nido-design/spec-dirs-at (fn [& _] (str (fs/create-temp-dir)))
                                design/claim-renames     (constantly {"a/c" "b/c"})
                                rf/project-ledger-files  (constantly ["/ledger.edn"])
                                design/retrace           (fn [& _] (swap! carried inc) {:status :carried :records []})]
                    (at-session of-session #(nido-design/retrace ":cwd" "/wt"))))]
    (let [[code out] (run core-down)]
      (is (= 2 code))
      (is (zero? @carried))
      (says-why-and-again? out))
    (is (= 0 (first (run (constantly nil)))))
    (is (= 1 @carried) "with no workstream, the project's ledger is all there is to carry")))

(deftest what-is-owed-is-not-nothing-when-the-owner-cannot-be-read
  (doseq [opts [{:cwd "/wt"} {:cwd "/wt" :edn true}]]
    (let [[r out] (at-session core-down #(owed/owed-cmd* opts))]
      (is (= :unread r) "which its entry point exits non-zero on")
      (is (not (str/includes? out "nothing owes anything")))
      (says-why-and-again? out)))
  (let [[r out] (at-session (constantly nil) #(owed/owed-cmd* {:cwd "/wt"}))]
    (is (nil? r))
    (is (str/includes? out "resolves to no workstream"))))

(deftest a-verb-that-stops-anyway-gives-the-real-reason
  (doseq [[verb f] {"nido:attach"       #(attach/attach-cmd* {:cwd "/wt"})
                    "nido:drain:census" #(nido-drain/census-cmd* {:cwd "/wt"})
                    "nido:establish"    #(#'establish/target {})}]
    (testing verb
      (let [e (is (thrown? clojure.lang.ExceptionInfo (at-session core-down f)))]
        (says-why-and-again? (str (some-> e ex-message)))))))
