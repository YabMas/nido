(ns tasks.nido-workstream-test
  (:require
   [nido.test.old-records :as old-records]
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is use-fixtures testing]]
   [nido.platform.core :as core]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.work]
   [nido.coordinator.work.core :as wcore]
   [nido.core.domain :as d]
   [nido.test.fake-core :as fake-core]
   [tasks.nido-envision]
   [tasks.nido-workstream :as task]))

(use-fixtures :each old-records/writes-old-records)

(defn- with-tmp [f]
  (let [tmp (fs/create-temp-dir)]
    (try (with-redefs [core/nido-root (constantly (str tmp))
                       ;; GitHub holds no PR a test has not said it does
                       nido.github.client/merge-state (constantly {:status :ok :merge :none})
                       ;; the working copy here is this repository's: no test of a verb reviews it
                       tasks.nido-envision/review-first! (constantly nil)]
           (cstate/ensure-dirs!) (f tmp))
         (finally (fs/delete-tree tmp)))))

(deftest stage-advance-routes-through-set-stage
  (let [calls (atom [])]
    (with-redefs [nido.coordinator.work/set-stage! (fn [p w t] (swap! calls conj [p w t]) {:decision :advanced})]
      (#'tasks.nido-workstream/stage-advance*
        {:project "brian" :ws-id "ws-1" :stage "in-progress"})
      (is (= [[:brian "ws-1" :in-progress]] @calls)
          "delegates to work/set-stage! so :in-progress provisions the planning leg"))))

(deftest entry-add-stage-advance-close
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs [{:adapter :notion :id "BR-3"}]})]
        (task/entry-add* {:project "brian" :ref "BR-3" :kind "note" :content "found a bug"})
        (let [w2 (ws/read-ws :brian (:id w))]
          (is (= 1 (count (:entries w2))))
          (is (= :note (-> w2 :entries first :kind))))
        (task/stage-advance* {:project "brian" :ref "BR-3" :stage "ready"})
        (is (= :ready (:stage (ws/newest-choice (ws/read-ws :brian (:id w))))))
        (fake-core/with-fake-core
          (fn [c]
            (task/close* {:project "brian" :ref "BR-3" :outcome "done"})
            (is (:closed? (get @(:states c) (str "brian/" (:id w)))) "the close is the person's command to the core")
            (is (nil? (ws/closure (ws/read-ws :brian (:id w)))) "and no closure is appended to the ledger")))))))

(deftest a-blocker-answer-answers-the-ask-and-gives-the-grant
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs []})]
        (fake-core/with-fake-core
          (fn [c]
            (fake-core/seed! c :brian (:id w) fake-core/asking)
            (with-redefs [tasks.nido-workstream/here (fn [_] [:brian (:id w)])]
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Land button"
                                    (task/blocker-answer* {:answer "Yes, ship it" :grants "merge"}))
                  "an answer never lands the work")
              (is (empty? (:grants (get @(:states c) (str "brian/" (:id w))))) "and a refused one does nothing")
              (is (= :open (get-in @(:states c) [(str "brian/" (:id w)) :operator-asks "a1" :status])))
              (task/blocker-answer* {:answer "Yes, ship it" :grants "intent"}))
            (let [st (get @(:states c) (str "brian/" (:id w)))]
              (is (= :answered (get-in st [:operator-asks "a1" :status])))
              (is (= {:answered "Yes, ship it"} (get-in st [:jobs "c1" :resolution])))
              (is (= #{:intent} (set (keys (:grants st))))))
            (is (every? :input? @(:sent c)) "every act is sent as the person's input")
            (is (empty? (ws/entries-of :brian (:id w) :blocker-answered))
                "an ask is the core's: no ledger entry answers it")))))))

(deftest tell-never-lands-the-work
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs []})]
        (fake-core/with-fake-core
          (fn [c]
            (with-redefs [tasks.nido-workstream/here (fn [_] [:brian (:id w)])]
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Land button"
                                    (task/tell* {:text "Land it" :grants "merge"}))))
            (is (empty? @(:sent c)) "and nothing is passed on")))))))

(deftest tell-posts-the-persons-word-to-the-conductor
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs []})]
        (fake-core/with-fake-core
          (fn [c]
            (with-redefs [tasks.nido-workstream/here (fn [_] [:brian (:id w)])]
              (is (:posted (task/tell* {:text "look at the flaky test"}))))
            (is (= ["look at the flaky test"]
                   (map :text (:chat (get @(:states c) (str "brian/" (:id w)))))))))))))

(deftest a-turns-words-answer-no-ask-of-the-persons
  ;; [a-drains-claim-is-approved-by-the-persons-answer]: an answer the core holds is the person's own
  (with-tmp
    (fn [_]
      (let [w    (ws/create! :brian {:external-refs []})
            k    (str "brian/" (:id w))
            tell (fn [env] (with-redefs [tasks.nido-workstream/here (fn [_] [:brian (:id w)])
                                         tasks.nido-workstream/turn-env (constantly env)]
                             (task/tell* {:text "Approve claim #7"})))]
        (fake-core/with-fake-core
          (fn [c]
            (let [state #(get @(:states c) k)]
              (fake-core/seed! c :brian (:id w)
                               [{:command :start-job :job "c1" :unit nil :spec {:executor :fake :instructions "i"}}])
              (is (:posted (tell {"NIDO_CORE_WS" k})) "with nothing asked, they reach the conductor's chat")
              (fake-core/seed! c :brian (:id w)
                               [{:command :record-outcome :job "c1" :attempt 1 :outcome :asked
                                 :call {:id "call-1" :question "Which?" :explored "x"}}
                                {:command :raise-operator-ask :ask "a1" :binds #{"c1"}
                                 :content {:question "Which?" :explored "x"}}])
              (doseq [env [{"NIDO_CORE_WS" k} {"NIDO_CORE_WS" "brian/other" "NIDO_CORE_UNIT" "u"} {"NIDO_CORE_WORK" "work:brian/r"}]]
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"awaits the person" (tell env)) (pr-str env)))
              (is (= [:open 1] [(get-in (state) [:operator-asks "a1" :status]) (count (:chat (state)))]) "and nothing is passed on")
              (is (= "a1" (:answered (tell {}))) "outside every turn they are the person's answer"))))))))

(deftest an-intent-amending-a-built-on-goal-is-followed-by-what-it-owes
  ;; The append that starts an amendment is the first moment its author can be
  ;; told the whole chain, rather than learning it one refusal at a time.
  (with-tmp
    (fn [_]
      (let [w   (ws/create! :brian {:external-refs []})
            add #(task/entry-add* {:project "brian" :ws-id (:id w) :kind %1 :content (pr-str %2)})]
        (add "intent" {:format :intent :goal "g" :done-when ["d"]})
        (add "baseline" {:format :baseline :strata [] :intent {:seq 1}
                         :area "a" :bounded-by "b" :shape "s"
                         :model {:elements [{:id "m" :sort :module :hides "h" :interface "i"}]
                                 :claims [{:id "c1" :about ["m"] :statement "p"
                                           :falsified-by "f" :evidence {:by :round}}]}
                         :read ["src/a.clj"] :surveyed-at "abc1234"})
        (let [out (with-out-str
                    (add "intent" {:format :intent :goal "g2" :done-when ["d"]
                                   :supersedes {:seq 1 :why "moved"}}))]
          (is (str/includes? out "The goal amended to entry 3 still owes, in order:"))
          (is (str/includes? out "a :design, envisioned (/design), with :intent {:seq 3}")
              "a design under the amended goal is owed, and no survey before it"))
        (let [opts {:project "brian" :ws-id (:id w)}
              e    (try (add "baseline-review" {:format :baseline-review :baseline-seq 2
                                                :verdict :sufficient :reason "holds"})
                        nil
                        (catch clojure.lang.ExceptionInfo e e))]
          (is (= "The goal amended to entry 3 still owes, in order:"
                 (first (#'task/refusal-lines opts e)))
              "a refusal over the replaced goal is followed by what its unit owes"))))))

(deftest stage-advance-refuses-a-stage-outside-the-vocabulary
  (with-tmp
    (fn [_]
      (ws/create! :brian {:external-refs [{:adapter :notion :id "BR-3"}]})
      ;; :implementing is a ticket status. The CLI keywordizes whatever you type,
      ;; so this is the surface a stage nothing projects arrived through.
      (is (thrown-with-msg?
            clojure.lang.ExceptionInfo #"Unknown workstream stage"
            (task/stage-advance* {:project "brian" :ref "BR-3" :stage "implementing"})))
      (is (nil? (ws/newest-choice (ws/read-ws :brian (:id (ws/find-by-ref :brian :notion "BR-3")))))
          "the refused stage is not recorded"))))

(deftest ref-add-stamps-github-ref
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs [{:adapter :notion :id "BR-9"}]})]
        (task/ref-add* {:project "brian" :ref "BR-9"
                        :adapter "github" :id "brian-study/brian#412"
                        :url "https://github.com/brian-study/brian/pull/412"
                        :title "Fix X"})
        (let [refs (:external-refs (ws/read-ws :brian (:id w)))]
          (is (= 2 (count refs)))
          (is (some #(and (= :github (:adapter %))
                          (= "brian-study/brian#412" (:id %))
                          (= "https://github.com/brian-study/brian/pull/412" (:url %)))
                    refs)))
        ;; idempotent: same id ⇒ no duplicate
        (task/ref-add* {:project "brian" :ref "BR-9"
                        :adapter "github" :id "brian-study/brian#412"})
        (is (= 2 (count (:external-refs (ws/read-ws :brian (:id w))))))))))

(deftest ref-add-files-the-pr-opened-event
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs [{:adapter :notion :id "BR-9"}]})]
        (task/ref-add* {:project "brian" :ref "BR-9"
                        :adapter "github" :id "brian-study/brian#412"
                        :url "https://gh/412" :title "Fix X"
                        :summary "collapses the two writers into one"})
        (is (= {:format :pr-opened :url "https://gh/412" :title "Fix X"
                :summary "collapses the two writers into one"}
               (dissoc (ws/latest-entry :brian (:id w) :pr-opened) :seq :at)))
        ;; the stack case: later layers stamp refs and stay silent
        (task/ref-add* {:project "brian" :ref "BR-9"
                        :adapter "github" :id "brian-study/brian#413"
                        :url "https://gh/413" :title "layer 2"})
        (is (= 1 (count (filter #(= :pr-opened (:kind %))
                                (:entries (ws/read-ws :brian (:id w))))))
            "one event per shipment, not one per layer")))))

(deftest ref-add-without-url-still-stamps-the-ref
  ;; PrOpened needs a :url and :title; correlation is what the merge poller
  ;; needs, so a malformed event must never cost the ref.
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs [{:adapter :notion :id "BR-9"}]})]
        (task/ref-add* {:project "brian" :ref "BR-9"
                        :adapter "github" :id "brian-study/brian#414"})
        (let [w' (ws/read-ws :brian (:id w))]
          (is (some #(= "brian-study/brian#414" (:id %)) (:external-refs w')))
          (is (empty? (filter #(= :pr-opened (:kind %)) (:entries w')))))))))

(deftest ref-add-notion-files-nothing
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs []})]
        (task/ref-add* {:project "brian" :ws-id (:id w)
                        :adapter "notion" :id "BR-9" :url "https://notion/9" :title "t"})
        (is (empty? (:entries (ws/read-ws :brian (:id w)))))))))

;; The arg path, not the fn: every test above calls entry-add* with a map
;; already built, which is how a typed body could never survive `bb
;; nido:workstream:entry:add` without anyone noticing. split-args read the
;; leading brace as a map and handed entry-payload something it could not parse,
;; so the one documented route for a ledger-only workstream (/design §7) could
;; append notes and nothing else.
(def ^:private a-typed-event
  "Any registered kind proves the claim — that an EDN body survives the arg path.
   :blocker on purpose: the design schema is the one most likely to be tightened
   by later work, and a test down here has no business depending on that."
  {:format :blocker
   :summary "the importer bypasses the aggregate"
   :needs   "Should the importer go through the aggregate?"
   :after   "The importer is rewritten once you answer."})

(deftest entry-add-keeps-a-typed-body-intact-through-the-arg-path
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs []})]
        (task/entry-add ":project" "brian" ":ws-id" (:id w)
                        ":kind" "blocker" ":content" (pr-str a-typed-event))
        (is (= a-typed-event (dissoc (ws/latest-entry :brian (:id w) :blocker) :seq :at))
            "the EDN body round-trips: parsed, validated, and readable back")))))

(deftest entry-add-reads-a-typed-body-from-file
  (with-tmp
    (fn [tmp]
      (let [w    (ws/create! :brian {:external-refs []})
            path (str (fs/path tmp "blocker.edn"))]
        (spit path (pr-str a-typed-event))
        (task/entry-add ":project" "brian" ":ws-id" (:id w)
                        ":kind" "blocker" ":file" path)
        (is (= a-typed-event (dissoc (ws/latest-entry :brian (:id w) :blocker) :seq :at))
            ":file is the route a report of any real size has to take")))))

(deftest entry-add-still-appends-a-freeform-note
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs []})]
        (task/entry-add ":project" "brian" ":ws-id" (:id w)
                        ":kind" "note" ":content" "found a bug in the parser")
        (let [e (first (:entries (ws/read-ws :brian (:id w))))]
          (is (= :note (:kind e)))
          (is (= "found a bug in the parser"
                 (ws/entry-text (ws/read-ws :brian (:id w)) (:seq e)))
              "an untyped body is still stored verbatim, not EDN-mangled"))))))

(deftest ref-add-keeps-a-stack-pr-title-verbatim
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs [{:adapter :notion :id "BR-77"}]})]
        ;; Through the CLI arg path, not ref-add* — the bug was in parsing.
        ;; "[2/2] …" read as EDN is a vector holding the ratio 2/2, i.e. [1],
        ;; and the Workstream schema then rejects the whole record. Every stack
        ;; PR above the bottom carries this title shape (/prepare-draft-pr §3).
        (task/ref-add ":project" "brian" ":ref" "BR-77"
                      ":adapter" "github" ":id" "brian-study/brian#4696"
                      ":url" "https://github.com/brian-study/brian/pull/4696"
                      ":title" "[2/2] feat(course): let a course be taught in the language it teaches")
        (let [r (->> (:external-refs (ws/read-ws :brian (:id w)))
                     (filter #(= :github (:adapter %)))
                     first)]
          (is (= "[2/2] feat(course): let a course be taught in the language it teaches"
                 (:title r)))
          (is (= "https://github.com/brian-study/brian/pull/4696" (:url r))))))))

(deftest ref-add-keeps-a-summary-that-opens-with-a-number
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs [{:adapter :notion :id "BR-78"}]})]
        ;; The symbol carve-out rescues prose starting with a letter; a summary
        ;; opening on a digit is read as a number and everything after it lost.
        (task/ref-add ":project" "brian" ":ref" "BR-78"
                      ":adapter" "github" ":id" "brian-study/brian#1"
                      ":url" "https://github.com/brian-study/brian/pull/1"
                      ":title" "Some PR"
                      ":summary" "2 layers: copy, then behaviour. Refs BR-78")
        (let [e (last (:entries (ws/read-ws :brian (:id w))))]
          (is (= :pr-opened (:kind e)))
          (is (str/includes?
                (ws/entry-text (ws/read-ws :brian (:id w)) (:seq e))
                "2 layers: copy, then behaviour")
              "the whole sentence survives, not the leading 2"))))))

(defn- list-out [rows & [opts]]
  (with-redefs [nido.coordinator.work/list-workstreams (fn [_] rows)]
    (str/split-lines (with-out-str (task/list* (merge {:project "nido"} opts))))))

(deftest list-prints-the-work-planes-reading-of-each-row
  ;; The band and who owes are printed as the listing answered them: nothing is created on disk,
  ;; so a line that derived either itself would have nothing to derive it from.
  (let [[line total] (list-out [{:ws-id "ws-a" :stage :in-progress :label "Build it"
                                 :status {:owed-by :agent} :needs-you false
                                 :last-activity "2026-11-16T10:00:00Z"}])]
    (is (re-find #"^ws-a\s+in-progress\s+agent\s+-\s+Build it$" line))
    (is (= "1 workstream(s), 0 waiting on a person" total))))

(deftest list-puts-what-waits-on-a-person-first
  (let [lines (list-out [{:ws-id "ws-new" :stage :in-progress :label "n" :needs-you false
                          :last-activity "2026-11-16T12:00:00Z"}
                         {:ws-id "ws-you" :stage :awaiting-gate :label "y" :needs-you true
                          :status {:owed-by :person} :last-activity "2026-11-15T09:00:00Z"}
                         {:ws-id "ws-old" :stage :in-progress :label "o" :needs-you false
                          :last-activity "2026-11-14T09:00:00Z"}])]
    (is (= ["ws-you" "ws-new" "ws-old"] (mapv #(first (str/split % #"\s+")) (butlast lines))))
    (is (= "3 workstream(s), 1 waiting on a person" (last lines)))))

(deftest list-leaves-out-settled-work-unless-asked
  (let [rows [{:ws-id "ws-live" :stage :in-progress :label "l" :needs-you false}
              {:ws-id "ws-done" :stage :done :label "d" :needs-you false}]]
    (is (= ["ws-live" "1"] (mapv #(first (str/split % #"\s+")) (list-out rows))))
    (is (= ["ws-live" "ws-done" "2"]
           (mapv #(first (str/split % #"\s+")) (list-out rows {:all true})))
        ":all adds settled work")))

(deftest pr-land-lands-only-the-workstreams-own-pr
  (with-tmp
    (fn [_]
      (let [w      (ws/create! :brian {:external-refs [{:adapter :github :id "brian-study/brian#412"}
                                                       {:adapter :github :id "other/repo#7"}
                                                       {:adapter :github :id "brian-study/brian#7"}]})
            landed (atom [])]
        (with-redefs [nido.review.cwd/project+ws-from-cwd (fn [_] [:brian (:id w)])
                      nido.github.client/sh!          (fn [args] (throw (ex-info "a real gh call" {:args args})))
                      nido.session.change/arc-tip     (fn [_] nil)
                      nido.github.client/pr-branches  (fn [_ n] {:status :ok :state "open" :base "main" :head (str "h" n)
                                                                 :default-branch "main"})
                      nido.github.client/pr-stack     (fn [_ _] {:status :ok :stack nil})
                      nido.github.client/land-pr! (fn [repo n] (swap! landed conj [repo n]) {:status :ok :via :queue})]
          (is (= {:status :ok :via :queue :procedure :pr-auto :pr "brian-study/brian#412"}
                 (task/pr-land* {:pr "brian-study/brian#412"}))
              "an undeclared project lands by :pr-auto")
          (is (= [["brian-study" "brian" ] ] (map #(vec (take 2 (str/split (first %) #"/"))) @landed))
              "the repository is the ref's")
          (is (= 412 (second (first @landed))) "and so is the number")
          (task/pr-land* {:pr "412"})
          (is (= 2 (count @landed)) "a bare number names the one ref that has it")
          (doseq [pr ["7" "brian-study/brian#413" "elsewhere/brian#412"]]
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not one workstream"
                                  (task/pr-land* {:pr pr}))
                (str (pr-str pr) " is refused")))
          (is (= 2 (count @landed)) "and nothing it refused reached gh"))
        (with-redefs [nido.review.cwd/project+ws-from-cwd (fn [_] nil)
                      nido.github.client/land-pr! (fn [& _] (swap! landed conj :called) {:status :ok})]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"No workstream here"
                                (task/pr-land* {:pr "412"})))
          (is (= 2 (count @landed)) "outside every workstream, nothing lands"))))))

(deftest pr-land-tells-land-the-working-copys-finished-commit
  (with-tmp
    (fn [_]
      (let [w    (ws/create! :brian {:external-refs [{:adapter :github :id "brian-study/brian#412"}]})
            told (atom [])]
        (doseq [tip ["mine" nil]]
          (with-redefs [nido.review.cwd/project+ws-from-cwd     (fn [_] [:brian (:id w)])
                        nido.session.change/arc-tip             (fn [_] tip)
                        nido.coordinator.lane.landing/land!     (fn [_ _ opts] (swap! told conj opts)
                                                                  {:status :ok :via :queue})]
            (task/pr-land* {})))
        (is (= [{:prs ["brian-study/brian#412"] :commit "mine"} {:prs ["brian-study/brian#412"]}] @told)
            "named when there is one, and no commit is named when there is none")
        (testing "a finished commit that cannot be read lands nothing, and the refusal is recorded"
          (with-redefs [nido.review.cwd/project+ws-from-cwd (fn [_] [:brian (:id w)])
                        nido.session.change/arc-tip         (fn [_] (throw (ex-info "could not be read" {:reason :tip-unread})))
                        nido.coordinator.lane.landing/land! (fn [& _] (swap! told conj :landed) {:status :ok})]
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"could not be read" (task/pr-land* {})))
            (is (= 2 (count @told)))
            (is (= :refused (:step (last (ws/entries-of :brian (:id w) :landing)))))))))))

(deftest a-pr-is-reviewed-before-it-lands
  (with-tmp
    (fn [_]
      (let [w    (ws/create! :brian {:external-refs [{:adapter :github :id "brian-study/brian#412"}]})
            did  (atom [])
            land (fn [answer & [opts]]
                   (reset! did [])
                   (with-redefs [nido.review.cwd/project+ws-from-cwd (fn [_] [:brian (:id w)])
                                 tasks.nido-envision/review-first!   (fn [_] (swap! did conj :review) answer)
                                 nido.session.change/arc-tip         (fn [_] (swap! did conj :tip) "c")
                                 nido.coordinator.lane.landing/land! (fn [& _] (swap! did conj :land)
                                                                       {:status :ok :via :queue})]
                     (task/pr-land* (or opts {}))))]
        (land nil)
        (is (= [:review :tip :land] @did) "before the finished commit is read, which its fixer may add to")
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"did not end clear — settle it"
                              (land {:refused "the review did not end clear" :way-out "settle it"})))
        (is (= [:review] @did) "and what it refuses reaches no PR")
        (is (= :refused (:step (last (ws/entries-of :brian (:id w) :landing)))))
        (is (thrown? clojure.lang.ExceptionInfo (land nil {:pr "999"})))
        (is (= [] @did) "a PR that is not its own is refused before any review")
        (let [bare (ws/create! :brian {})]
          (with-redefs [nido.review.cwd/project+ws-from-cwd (fn [_] [:brian (:id bare)])
                        tasks.nido-envision/review-first!   (fn [_] (swap! did conj :review) nil)
                        nido.session.change/arc-tip         (fn [_] (throw (ex-info "side by side" {:reason :tips-side-by-side})))]
            (is (not= :ok (:status (task/pr-land* {}))) "land! says so, though the working copy names no one finished commit")
            (is (= [] @did) "with no PR there is nothing to land, so nothing is reviewed")))))))

(deftest a-push-main-change-is-reviewed-before-its-landing-job-opens
  (with-tmp
    (fn [_]
      (let [w    (ws/create! :brian {})
            did  (atom [])
            land (fn [answer]
                   (reset! did [])
                   (with-redefs [nido.review.cwd/project+ws-from-cwd     (fn [_] [:brian (:id w)])
                                 nido.coordinator.lane.landing/names-pr? (constantly false)
                                 tasks.nido-envision/review-first!       (fn [_] (swap! did conj :review) answer)
                                 nido.coordinator.lane.landing/land!     (fn [& _] (swap! did conj :land)
                                                                           {:status :ok :via :push})]
                     (task/pr-land* {})))]
        (is (= :ok (:status (land nil))))
        (is (= [:review :land] @did) "the review first, then land!, which queues the change")
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"did not end clear — settle it"
                              (land {:refused "the review did not end clear" :way-out "settle it"})))
        (is (= [:review] @did) "and what it refuses opens no landing Job")
        (is (= :refused (:step (last (ws/entries-of :brian (:id w) :landing)))))
        (testing "a refusal that cannot be recorded is warned about, and is the refusal all the same"
          (doseq [append [(fn [& _] {:refused :no-such-workstream}) (fn [& _] (throw (ex-info "no core" {})))]]
            (let [err (java.io.StringWriter.)]
              (with-redefs [ws/append-landing-refused! append]
                (binding [*err* err]
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"did not end clear"
                                        (land {:refused "the review did not end clear" :way-out "settle it"})))))
              (is (= [:review] @did))
              (is (seq (str err))))))))))

(deftest pr-land-records-what-land-answered-as-the-landing-step
  (with-tmp
    (fn [_]
      (let [w     (ws/create! :brian {:external-refs [{:adapter :github :id "brian-study/brian#412"}]})
            steps #(mapv (fn [e] (dissoc e :seq :at)) (ws/entries-of :brian (:id w) :landing))]
        (with-redefs [nido.review.cwd/project+ws-from-cwd (fn [_] [:brian (:id w)])
                      nido.github.client/sh!          (fn [args] (throw (ex-info "a real gh call" {:args args})))
                      nido.session.change/arc-tip     (fn [_] nil)
                      nido.github.client/pr-branches  (fn [_ n] {:status :ok :state "open" :base "main" :head (str "h" n)
                                                                 :default-branch "main"})
                      nido.github.client/pr-stack     (fn [_ _] {:status :ok :stack nil})
                      nido.github.client/land-pr! (fn [_ _] {:status :ok :via :queue})]
          (task/pr-land* {:pr "412"})
          (is (= [{:format :landing :step :submitted :pr "brian-study/brian#412" :via :queue}] (steps))))
        (with-redefs [nido.review.cwd/project+ws-from-cwd (fn [_] [:brian (:id w)])
                      nido.github.client/sh!          (fn [args] (throw (ex-info "a real gh call" {:args args})))
                      nido.session.change/arc-tip     (fn [_] nil)
                      nido.github.client/pr-branches  (fn [_ n] {:status :ok :state "open" :base "main" :head (str "h" n)
                                                                 :default-branch "main"})
                      nido.github.client/pr-stack     (fn [_ _] {:status :ok :stack nil})
                      nido.github.client/land-pr! (fn [_ _] {:error :gh :detail "required checks are failing"})]
          (task/pr-land* {:pr "412"})
          (let [step (last (steps))]
            (is (= [:landing :refused "brian-study/brian#412"] ((juxt :format :step :pr) step)))
            (is (re-find #"^GitHub refused to merge brian-study/brian#412\..*press Land again\. GitHub said: required checks are failing$"
                         (:words step))
                "nido's sentence — what blocked it and what to do next — then GitHub's words")))
        (with-redefs [nido.review.cwd/project+ws-from-cwd (fn [_] [:brian (:id w)])
                      nido.coordinator.lane.landing/names-pr? (constantly false)
                      nido.coordinator.lane.landing/land!     (fn [_ _ _] {:status :ok :via :queued :procedure :push-main})]
          (task/pr-land* {})
          (is (= 2 (count (steps))) "a :push-main landing records no step here — the core keeps how the queued landing ended"))
        (with-redefs [nido.review.cwd/project+ws-from-cwd (fn [_] [:brian (:id w)])
                      nido.github.client/land-pr! (fn [_ _] {:status :ok :via :auto})]
          (is (thrown? clojure.lang.ExceptionInfo (task/pr-land* {:pr "999"})))
          (is (= 3 (count (steps))) "a PR refused before land! runs is a refusal recorded too")
          (is (= {:format :landing :step :refused
                  :words "PR \"999\" is not one workstream records as its own; its PRs: brian-study/brian#412"}
                 (update (last (steps)) :words str/replace (str " " (:id w)) ""))
              "in the words the refusal was answered in"))
        (with-redefs [nido.review.cwd/project+ws-from-cwd (fn [_] [:brian (:id w)])
                      nido.coordinator.lane.landing/names-pr? (constantly false)
                      nido.coordinator.lane.landing/land!
                      (fn [_ _ _] {:error :refused :detail "land REFUSED · the copy conflicts with origin's main\nHow to clear it:\njj rebase -b @ -d main@origin"})]
          (let [r (task/pr-land* {})]
            (is (= :refused (:error r)))
            (is (= {:format :landing :step :refused
                    :words "land REFUSED · the copy conflicts with origin's main\nHow to clear it:\njj rebase -b @ -d main@origin"}
                   (last (steps)))
                "a :push-main refusal is recorded, in its own words, of no PR")))))))

(deftest a-landing-under-way-is-not-made-again
  ;; [a-landing-under-way-is-not-made-again]
  (with-tmp
    (fn [_]
      (let [w     (ws/create! :brian {:external-refs [{:adapter :github :id "brian-study/brian#412"}]})
            steps #(mapv :step (ws/entries-of :brian (:id w) :landing))
            did   (atom [])
            land  (fn [state & [opts]]
                    (reset! did [])
                    (with-redefs [nido.review.cwd/project+ws-from-cwd (fn [_] [:brian (:id w)])
                                  nido.github.client/merge-state      (fn [_ _] state)
                                  nido.github.client/commit-contains? (fn [& _] {:status :ok :contains? false})
                                  tasks.nido-envision/review-first!   (fn [_] (swap! did conj :review) nil)
                                  nido.session.change/arc-tip         (fn [_] (swap! did conj :tip) "rebased")
                                  nido.coordinator.lane.landing/land! (fn [& _] (swap! did conj :land)
                                                                        {:status :ok :via :queue :pr "brian-study/brian#412"})]
                      (task/pr-land* (or opts {}))))]
        (land {:status :ok :merge :none})
        (is (= [[:review :tip :land] [:submitted]] [@did (steps)]))
        (doseq [opts [{} {:pr "412"}]]
          (is (= {:status :ok :already :queued :pr "brian-study/brian#412" :left-out "rebased"} (land {:status :ok :merge :queued} opts)))
          (is (= [[:tip] [:submitted]] [@did (steps)]) "nothing reviewed, landed or recorded"))
        (testing "nor when it is only set to auto-merge and lacks the finished commit"
          (is (= :undecided (:status (land {:status :ok :merge :auto}))))
          (is (= [[:tip] [:submitted]] [@did (steps)]) "and that is no refusal"))
        (testing "nor when GitHub's answer cannot be had"
          (is (= :undecided (:status (land {:error :gh :detail "connection reset"}))))
          (is (= [[] [:submitted]] [@did (steps)]) "and it is no refusal"))
        (testing "a PR the queue dropped unrecorded is landed again"
          (land {:status :ok :merge :none})
          (is (= [[:review :tip :land] [:submitted :submitted]] [@did (steps)])))))))

(deftest pr-land-says-a-landing-under-way-was-left-alone
  (let [said (fn [m & [more]] (with-redefs [task/pr-land* (fn [_] (merge {:status :ok :already m :pr "o/r#4"} more))]
                       (with-out-str (task/pr-land-cmd))))]
    (doseq [m [:queued :auto :merged]]
      (is (re-find #"o/r#4 .* already — nothing was done; push nothing to it" (said m))))
    (is (not (str/includes? (said :queued) "NOT in this landing")))
    (is (re-find #"finished commit c9 is NOT in this landing" (said :queued {:left-out "c9"})))
    (is (re-find #"could not be read: cut off" (said :queued {:unread "cut off"})))))

(deftest pr-land-records-every-refusal-it-throws-once-the-workstream-is-resolved
  (with-tmp
    (fn [_]
      (let [w     (ws/create! :brian {})
            steps #(mapv (fn [e] (dissoc e :seq :at)) (ws/entries-of :brian (:id w) :landing))]
        (with-redefs [nido.review.cwd/project+ws-from-cwd (fn [_] [:brian (:id w)])
                      nido.coordinator.lane.landing/names-pr? (constantly {:error :undeclared :value :weird})]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"declares :landing :weird" (task/pr-land* {})))
          (is (= [{:format :landing :step :refused
                   :words "Project brian declares :landing :weird, which is none of :pr-auto, :pr-squash or :push-main"}]
                 (steps))
              "a landing declaration it cannot read is a refusal recorded in its words"))
        (with-redefs [nido.review.cwd/project+ws-from-cwd (fn [_] [:brian (:id w)])
                      nido.coordinator.lane.landing/names-pr? (constantly false)
                      nido.coordinator.lane.landing/land!     (fn [_ _ _] (throw (ex-info "the worktree is gone" {})))]
          (is (thrown? clojure.lang.ExceptionInfo (task/pr-land* {})))
          (is (= {:format :landing :step :refused :words "the worktree is gone"} (last (steps)))
              "and so is a refusal land! throws"))
        (with-redefs [nido.review.cwd/project+ws-from-cwd (fn [_] [:brian (:id w)])
                      nido.coordinator.lane.landing/names-pr? (fn [_ _] (throw (ex-info "the binding could not be read" {})))]
          (is (thrown? clojure.lang.ExceptionInfo (task/pr-land* {})))
          (is (= {:format :landing :step :refused :words "the binding could not be read"} (last (steps)))
              "and one met reading what its landing names"))))))

(deftest pr-land-says-what-it-could-not-record
  (with-tmp
    (fn [_]
      (let [w       (ws/create! :brian {:external-refs [{:adapter :github :id "o/r#3"}]})
            refusals (atom 0)
            thrown  (fn [land! append-refused! append!]
                      (with-redefs [nido.review.cwd/project+ws-from-cwd (fn [_] [:brian (:id w)])
                                    nido.session.change/arc-tip         (fn [_] nil)
                                    nido.coordinator.lane.landing/names-pr? (constantly true)
                                    nido.coordinator.lane.landing/land! land!
                                    ws/append-landing-refused! (fn [& _] (swap! refusals inc) (append-refused!))
                                    ws/append-entry!           (fn [& _] (append!))]
                        (try (task/pr-land* {}) (catch clojure.lang.ExceptionInfo e e))))
            unrecorded? #(= :landing-unrecorded (:reason (ex-data %)))]
        (testing "a PR handed over whose :submitted was not appended"
          (let [e (thrown (fn [& _] {:status :ok :via :queue :pr "o/r#3"})
                          (constantly 1) #(throw (ex-info "stale" {})))]
            (is (unrecorded? e) "is not answered as landed")
            (is (re-find #"o/r#3 was handed to GitHub.*do not land it again.*stale" (ex-message e)))
            (is (zero? @refusals) "nor recorded as a refusal")))
        (doseq [[what append] {"refused" (constantly {:refused :no-such-workstream})
                               "thrown"  #(throw (java.io.IOException. "no-such-workstream"))}
                land!         [(fn [& _] {:error :refused :detail "checks fail" :pr "o/r#3"})
                               (fn [& _] (throw (ex-info "checks fail" {})))]]
          (reset! refusals 0)
          (let [err (java.io.StringWriter.)
                e   (binding [*err* err] (thrown land! append (constantly 1)))]
            (is (not (unrecorded? e)) (str "a refusal whose append was " what " is the refusal all the same"))
            (is (re-find #"checks fail" (or (:detail e) (ex-message e))))
            (is (re-find #"no-such-workstream" (str err)) "and the lost record is warned about")
            (is (= 1 @refusals) "its append tried once")))))))

(deftest a-refusal-leaves-the-persons-land-held
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {})]
        (wcore/act! :brian (:id w) {:command :give-grant :grant :merge :by "person"})
        (is (int? (ws/append-landing-refused! :brian (:id w) {:format :landing :step :refused :words "no"})))
        (is (contains? (:grants (wcore/state :brian (:id w))) :merge) "the grant stands after the refusal")
        (is (= {:refused :not-a-refusal}
               (ws/append-landing-refused! :brian (:id w) {:format :landing :step :submitted :pr "o/r#1" :via :auto}))
            "only a refusal is appended by it")))))

(deftest pr-land-records-the-refusal-of-a-workstream-with-no-pr
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {})]
        (with-redefs [nido.review.cwd/project+ws-from-cwd (fn [_] [:brian (:id w)])
                      nido.github.client/sh! (fn [args] (throw (ex-info "a real gh call" {:args args})))
                      nido.session.change/arc-tip (fn [_] (throw (ex-info "could not be read" {:reason :tip-unread})))]
          (let [r     (task/pr-land* {})
                steps (mapv #(dissoc % :seq :at) (ws/entries-of :brian (:id w) :landing))]
            (is (:error r) "a workstream with no PR is refused")
            (is (= 1 (count steps)) "and the refusal is recorded")
            (is (= [:landing :refused] ((juxt :format :step) (first steps))))
            (is (not (contains? (first steps) :pr)) "of no PR, since there is none")
            (is (re-find #"records no pull request" (:words (first steps))))))))))

(deftest a-turn-lands-only-from-its-own-workstreams-session
  (with-tmp
    (fn [_]
      (let [mine  (ws/create! :nido {})
            other (ws/create! :nido {})
            calls (atom [])
            land  (fn [there]
                    (reset! calls [])
                    (with-redefs [ws/turn-ws (fn [& _] [:nido (:id mine)])
                                  nido.session.lifecycle/session-from-cwd (fn [_] (when there {:project "nido" :session there}))
                                  ws/of-session (fn [_ s] (get {"mine" (:id mine) "other" (:id other)} s))
                                  nido.coordinator.lane.landing/names-pr? (constantly false)
                                  tasks.nido-envision/review-first! (constantly nil)
                                  nido.coordinator.lane.landing/land! (fn [_ id _] (swap! calls conj id)
                                                                        {:status :ok :via :push})]
                      (task/pr-land* {})))]
        (is (= :ok (:status (land "mine"))))
        (is (= [(:id mine)] @calls))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"a session of " (land "other")))
        (is (= [] @calls) "another workstream's working copy never lands under this one's name")
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no session of an open workstream" (land "a-persons")))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no session of an open workstream" (land nil)))
        (is (= [] @calls))
        (testing "a unit's turn lands from that unit's working copy alone"
          (let [here (System/getProperty "user.dir")
                in   (fn [own] (with-redefs [task/turn-unit (constantly "u")
                                             wcore/state (fn [& _] {:units {"u" {:session {:cwd own}} "v" {:session {:cwd here}}}})]
                                 (land "mine")))]
            (is (= :ok (:status (in here))))
            (doseq [own [(str (fs/create-temp-dir {:prefix "another-unit"})) (str here "/gone") nil]]
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not its working copy" (in own)))
              (is (re-find #"not its working copy.*run it from there"
                           (str (:words (last (filter #(= :refused (:step %)) (ws/entries-of :nido (:id mine) :landing))))))
                  "and the refusal is recorded in its own words")
              (is (= [] @calls) "another unit's of the same workstream never lands"))
            (is (= 3 (count (ws/entries-of :nido (:id mine) :landing))) "one entry for each refusal")))))))

(deftest a-relay-naming-an-image-not-kept-copies-none
  (with-tmp
    (fn [_]
      (let [w     (ws/create! :brian {:external-refs []})
            home  (str (babashka.fs/create-temp-dir))
            store (str home "/core/images")
            image (fn [s] (let [bs (.getBytes ^String s)]
                            {:mime "image/png" :data (.encodeToString (java.util.Base64/getEncoder) bs)
                             :digest (apply str (map #(format "%02x" %)
                                                     (.digest (java.security.MessageDigest/getInstance "SHA-256") bs)))}))
            a (image "one") b (image "two")
            gone (apply str (repeat 64 "0"))
            files #(set (map (comp str babashka.fs/file-name) (when (babashka.fs/exists? store) (babashka.fs/list-dir store))))]
        (fake-core/with-fake-core
          (fn [c]
            (with-redefs [tasks.nido-workstream/here (fn [_] [:brian (:id w)])
                          nido.platform.core/nido-home (constantly home)
                          nido.core.release/paths (fn [& _] {:images store})]
              (doseq [i [a b]] (nido.coordinator.work.core/keep-chat-image! i))
              (is (thrown-with-msg? clojure.lang.ExceptionInfo (re-pattern gone)
                                    (task/tell* {:text "see" :images (str (:digest a) "," gone)})))
              (is (= #{} (files)) "the one that is kept is not copied either")
              (is (empty? (:chat (get @(:states c) (str "brian/" (:id w))))) "and nothing is sent")
              (is (:posted (task/tell* {:text "see" :images (str (:digest a) "," (:digest b))})))
              (is (every? (files) [(:digest a) (:digest b)]) "all of them when all are kept"))))))))

(deftest pr-land-runs-the-declared-procedure
  (with-tmp
    (fn [_]
      (let [w     (ws/create! :brian {:external-refs [{:adapter :github :id "o/r#3"}]})
            calls (atom [])]
        (with-redefs [nido.review.cwd/project+ws-from-cwd (fn [_] [:brian (:id w)])
                      nido.coordinator.lane.landing/names-pr? (constantly false)
                      nido.coordinator.lane.landing/land!     (fn [p id opts] (swap! calls conj [p id opts])
                                                                {:status :ok :via :queued :procedure :push-main})]
          (is (= :queued (:via (task/pr-land* {}))) "a project that lands no PR needs none named")
          (is (nil? (:pr (nth (first @calls) 2))) "and none is handed on"))
        (with-redefs [nido.review.cwd/project+ws-from-cwd (fn [_] [:brian (:id w)])
                      nido.coordinator.lane.landing/names-pr? (constantly {:error :undeclared-landing :value :x})]
          (is (thrown? clojure.lang.ExceptionInfo (task/pr-land* {:pr "o/r#3"}))
              "an undeclared landing value is refused before anything runs"))))))

;; ── a GitHub stack lands through the one verb as one merge ──────────────────────────────────

(def ^:private stack-layers
  "ws-20261120-d22b85's refs: #6652–#6657 and #6743, grouped by GitHub as stack 6658 on main."
  [6652 6653 6654 6655 6656 6657 6743])

(def ^:private stacked-refusal
  "This pull request is part of a stack and must be enqueued using the asynchronous merge REST API")

(defn- github-with-a-stack
  "A gh — the one sh! every GitHub call goes through — over a repository holding `stack-layers`
   as one open stack on main, every layer a draft based on the one beneath. It answers the stacks,
   pulls and compare reads, unstack, base edits and readying as GitHub does; refuses any merge,
   auto-merge or enqueue on a PR while it is stacked; and answers `merge` (the auto-merge's
   answer) otherwise. Every call is recorded in `calls` as [args stacked?]."
  [calls merge]
  (let [stacked (atom (set stack-layers))
        bases   (atom (into {} (map (fn [[b n]] [n (if b (str "s--" b) "main")])
                                    (map vector (cons nil stack-layers) stack-layers))))
        ok      (fn [out] {:exit 0 :out out :err ""})]
    (fn [args]
      (let [s   (str/join " " args)
            pr  (some->> (or (re-find #"pull_request=(\d+)" s) (re-find #"pulls/(\d+)" s)
                             (re-find #"pr \w+ (\d+)" s))
                         second parse-long)
            in? (contains? @stacked pr)]
        (swap! calls conj [args in?])
        (cond
          (str/includes? s "/stacks?")
          (ok (cheshire.core/generate-string
               (if in? [{:number 6658 :open true :base {:ref "main"}
                         :pull_requests (mapv (fn [n] {:number n}) stack-layers)}] [])))
          (str/includes? s "/stacks/6658/unstack") (do (reset! stacked #{}) (ok ""))
          (re-find #"pulls/\d+$" s)
          (ok (cheshire.core/generate-string {:state "open" :draft true
                                              :base {:ref (@bases pr) :repo {:default_branch "main"}}
                                              :head {:ref (str "s--" pr) :sha (str "sha" pr)}}))
          (some #{"--base"} args)
          (if in? {:exit 1 :out "" :err "Cannot change the base branch because the pull request is part of a stack."}
              (do (swap! bases assoc pr (last args)) (ok "")))
          (some #{"isDraft"} args) (ok "true")
          (some #{"ready"} args)   (ok "")
          (or (some #{"merge"} args) (str/includes? s "enqueuePullRequest") (str/includes? s "/merge"))
          (if in? {:exit 1 :out "" :err stacked-refusal} merge)
          :else (throw (ex-info "an unexpected gh call" {:args args})))))))

(defn- merge-request? [args]
  (let [s (str/join " " args)]
    (boolean (or (some #{"merge"} args) (str/includes? s "enqueuePullRequest")
                 (str/includes? s "/merge") (str/includes? s "merge-async")))))

(deftest pr-land-collapses-a-github-stack-and-lands-only-its-top
  (with-tmp
    (fn [_]
      (let [w     (ws/create! :brian {:external-refs (mapv (fn [n] {:adapter :github :id (str "brian-study/brian#" n)})
                                                           stack-layers)})
            calls (atom [])]
        (with-redefs [nido.session.change/arc-tip (fn [_] nil)
                      nido.review.cwd/project+ws-from-cwd (fn [_] [:brian (:id w)])
                      nido.github.client/sh! (github-with-a-stack calls {:exit 0 :out "" :err ""})]
          (let [r (task/pr-land* {})]
            (is (= {:status :ok :via :auto :collapsed 6658 :procedure :pr-auto :pr "brian-study/brian#6743"} r)
                "with no :pr, the stack's top — #6743 — is the PR that lands"))
          (let [writes (remove (fn [[args _]] (let [s (str/join " " args)]
                                                (or (str/includes? s "/stacks?") (re-find #"pulls/\d+$" s)
                                                    (some #{"isDraft"} args))))
                               @calls)]
            (is (= [["gh" "api" "--method" "POST" "repos/brian-study/brian/stacks/6658/unstack"]
                    ["gh" "pr" "edit" "6743" "--repo" "brian-study/brian" "--base" "main"]
                    ["gh" "pr" "ready" "6743" "--repo" "brian-study/brian"]
                    ["gh" "pr" "merge" "6743" "--repo" "brian-study/brian" "--auto"]]
                   (mapv first writes))
                "the stack record removed, the top's base moved to main, the top readied, then one merge request"))
          (is (not-any? (fn [[args in?]] (and in? (merge-request? args))) @calls)
              "no merge, auto-merge or enqueue on any PR while it is stacked")
          (is (every? #(str/includes? (str/join " " %) "6743") (filter merge-request? (map first @calls)))
              "and none on any lower layer")
          (is (= [{:format :landing :step :submitted :pr "brian-study/brian#6743" :via :auto}]
                 (mapv #(dissoc % :seq :at) (ws/entries-of :brian (:id w) :landing)))))))))

(deftest pr-land-records-githubs-refusal-after-the-collapse-as-a-next-step
  (with-tmp
    (fn [_]
      (let [w     (ws/create! :brian {:external-refs (mapv (fn [n] {:adapter :github :id (str "brian-study/brian#" n)})
                                                           stack-layers)})
            calls (atom [])]
        (with-redefs [nido.session.change/arc-tip (fn [_] nil)
                      nido.review.cwd/project+ws-from-cwd (fn [_] [:brian (:id w)])
                      nido.github.client/sh! (github-with-a-stack calls {:exit 1 :out "" :err "Required status check \"ci\" is expected."})]
          (let [r     (task/pr-land* {})
                words (:words (last (ws/entries-of :brian (:id w) :landing)))]
            (is (= :gh (:error r)))
            (is (re-find #"^Its stack #6658 was collapsed into it, but GitHub refused to merge brian-study/brian#6743\. .*press Land again\." words)
                "what blocked it and what the person does next")
            (is (str/ends-with? words "GitHub said: Required status check \"ci\" is expected.")
                "GitHub's own words beside it, never in its place")))))))

(deftest pr-land-lands-no-workstream-bound-to-no-recipe
  (with-tmp
    (fn [_]
      (let [w      (with-redefs [ws/registry-binding (constantly nil)] (ws/create! :brian {}))
            landed (atom nil)]
        (with-redefs [nido.review.cwd/project+ws-from-cwd (fn [_] [:brian (:id w)])
                      nido.coordinator.lane.landing/land! (fn [& args] (reset! landed args) {:status :ok})]
          (let [e (try (task/pr-land* {}) nil (catch clojure.lang.ExceptionInfo e e))]
            (is (= :unbound (:reason (ex-data e))) "refused, never landed by the registry's default")
            (is (re-find #"bindings :backfill true" (ex-message e)) "naming the backfill"))
          (is (nil? @landed) "land! never ran"))))))

(deftest an-intent-appended-under-a-grant-spends-it
  (with-tmp
    (fn [_]
      (let [w     (ws/create! :brian {:external-refs []})
            id    (:id w)
            env   {"NIDO_CORE_WS" (str "brian/" id) "NIDO_CORE_UNIT" "u"}
            spend (fn [n env] (#'task/spend-intent-grant! :brian id n env))]
        (fake-core/with-fake-core
          (fn [c]
            (let [held? #(contains? (:grants (get @(:states c) (str "brian/" id))) :intent)]
              (fake-core/seed! c :brian id [{:command :open-unit :unit "u" :project "brian" :goal "g" :session-cwd "/w"}
                                            {:command :give-grant :grant :intent :by "person"}])
              (spend 3 {})
              (spend 3 (dissoc env "NIDO_CORE_UNIT"))
              (spend 3 (assoc env "NIDO_CORE_WS" "brian/ws-other"))
              (is (held?) "only a unit's turn on this workstream appended under the grant")
              (spend 3 env)
              (is (not (held?)) "one grant, one intent")
              (fake-core/seed! c :brian id [{:command :give-grant :grant :intent :by "person"}])
              (spend 3 env)
              (is (held?) "the same append asked again spends no later grant"))))))))

(defn- answered-ask
  "Core state in which the person answered `answer` to an ask asking `question`."
  [question answer]
  {:operator-asks {"a" {:id "a" :status :answered :binds #{"c1"} :content {:question question :explored "x"}}}
   :jobs {"c1" {:id "c1" :resolution (when answer {:answered answer})}}})

(deftest a-land-approves-the-goal-as-it-stands
  ;; the grant names no goal: it approves what the work it lands is judged against
  (with-tmp
    (fn [_]
      (fake-core/with-fake-core
        (fn [c]
          (let [id    (:id (ws/create! :brian {:external-refs []}))
                env   {"NIDO_CORE_WS" (str "brian/" id) "NIDO_CORE_UNIT" "u"}
                goals (fn [] (filter (comp #{:intent} :kind) (:entries (ws/read-ws :brian id))))
                add   (fn [r] (with-redefs [task/turn-env (constantly env)]
                                (task/entry-add* {:project "brian" :ws-id id :kind "intent" :content (pr-str r)})))
                goal  {:format :intent :goal "g" :done-when ["d"]}]
            (fake-core/seed! c :brian id [{:command :open-unit :unit "u" :project "brian" :goal "g" :session-cwd "/w"}])
            (with-out-str
              (add goal)
              (add (assoc goal :goal "g1" :supersedes {:seq (:seq (last (goals))) :why "w"})))
            (is (= 2 (count (goals))) "before Land the agent adjusts its own goal")
            (let [stands (:seq (last (goals)))
                  change (assoc goal :goal "g2" :supersedes {:seq stands :why "w"})
                  refused? #(= :goal-change-not-granted
                               (try (add change) nil (catch clojure.lang.ExceptionInfo e (:reason (ex-data e)))))]
              (fake-core/seed! c :brian id [{:command :give-grant :grant :merge :by "person"}])
              (is (refused?))
              (is (= ["g1" stands] ((juxt :goal :seq) (ws/latest-entry :brian id :intent))) "the goal still stands")
              (fake-core/seed! c :brian id [{:command :spend-grant :grant :merge}])
              (is (refused?) "nor once the Land is spent"))))))))

(deftest an-approval-outlives-a-later-answer-in-the-same-job
  ;; a job keeps its newest call's resolution alone; each answer is still counted by its own words
  (let [state (fn [asks]
                (reduce (fn [s [ask answer]]
                          (reduce d/evolve s
                                  [{:event :job-asked :job "c1" :call {:id (str "call-" ask) :question "q"}}
                                   {:event :operator-ask-raised :ask ask :binds ["c1"] :content {:question "Which one?"}}
                                   {:event :operator-ask-answered :ask ask :answer answer :by :person}
                                   {:event :job-resumed :job "c1" :attempt 2}]))
                        (reduce d/evolve d/empty-state
                                [{:event :unit-opened :unit "u" :goal "g" :project "brian"}
                                 {:event :job-started :job "c1" :unit "u" :spec {}}])
                        asks))
        says  (fn [st] (#'task/says-on-the-goal :brian "ws-none" st))
        approved ["a" "The goal is approved"]
        colour   ["b" "Red"]]
    (is (= {:answered "Red"} (get-in (state [approved colour]) [:jobs "c1" :resolution])))
    (is (= [1 1 0 0] (map (comp says state) [[approved] [approved colour] [colour] [colour ["c" "Blue"]]])))
    (testing "once the conductor has heard them"
      (let [st (state [approved colour])]
        (is (= 1 (says (d/evolve st {:event :job-started :job "d1" :spec {} :hears (vec (keys (:inbox st)))}))))))
    (testing "an answer no longer told apart from another's counts"
      (is (= 2 (says (assoc (state [approved colour]) :inbox {})))))))

(deftest a-goal-is-changed-by-whoever-it-belongs-to
  ;; the person decided (2026-12-24): an agent writes a goal, and changes one an agent wrote; one the
  ;; person wrote or approved, or whose writer nothing says, takes their word
  (with-tmp
    (fn [_]
      (let [goal   {:format :intent :goal "g" :done-when ["d"]}
            state  (atom {})
            spent  (atom [])
            fresh  #(:id (ws/create! :brian {:external-refs []}))
            unit   (fn [id] {"NIDO_CORE_WS" (str "brian/" id) "NIDO_CORE_UNIT" "u"})
            seat   (fn [id] {"NIDO_CORE_WS" (str "brian/" id)})
            ;; each goal as read, with who its index row says wrote it
            goals  (fn [id] (mapv #(assoc (ws/entry-at-seq :brian id (:seq %)) :by (get-in % [:unapproved :by]))
                                  (filter (comp #{:intent} :kind) (:entries (ws/read-ws :brian id)))))
            add    (fn [env id r]
                     (with-redefs [task/turn-env (constantly env)]
                       (let [e (atom nil)]
                         (with-out-str
                           (try (task/entry-add* {:project "brian" :ws-id id :kind "intent" :content (pr-str r)})
                                (catch clojure.lang.ExceptionInfo x (reset! e x))))
                         (:reason (ex-data @e)))))
            change (fn [id] (assoc goal :goal (str "g" (count (goals id)))
                                   :supersedes {:seq (:seq (last (goals id))) :why "moved"}))
            agents (fn [] (let [id (fresh)] (is (nil? (add (unit id) id goal))) id))
            persons (fn [] (let [id (fresh)] (is (nil? (add {} id goal))) id))]
        (with-redefs [wcore/state (fn [_ _] @state)
                      task/spend-intent-grant! (fn [_ _ n _] (swap! spent conj n) (swap! state dissoc :grants))]
          (testing "the first goal needs no approval, and says an agent wrote it"
            (is (= [:agent] (map :by (goals (agents)))))
            (is (= [nil] (map :by (goals (persons)))) "while one written outside every turn does not"))
          (testing "an agent's goal nobody approved is changed by an agent of that workstream, both versions kept"
            (doseq [env [unit seat]]
              (let [id (agents)]
                (is (nil? (add (env id) id (change id))))
                (is (nil? (add (env id) id (change id))) "and again")
                (let [[a b c] (goals id)]
                  (is (= ["g" "g1" "g2"] (map :goal [a b c])))
                  (is (= [(:seq a) (:seq b)] (map #(get-in % [:supersedes :seq]) [b c])))
                  (is (= :agent (:by c))))))
            (is (= [] @spent) "no grant is spent"))
          (testing "but by no agent of another workstream, and no background run"
            (let [id (agents)]
              (doseq [env [(unit "ws-other") (seat "ws-other") {"NIDO_CORE_WORK" "work:brian/r"}]]
                (is (= :goal-change-not-granted (add env id (change id))) (pr-str env)))
              (is (= 1 (count (goals id))))))
          (testing "a second goal beside it stays the person's"
            (let [id (agents)]
              (is (= :goal-change-not-granted (add (unit id) id (assoc goal :independent true))))))
          (testing "a goal the person wrote, or whose writer nothing says, is the person's"
            (let [id (persons)]
              (doseq [env [unit seat]]
                (is (= :goal-change-not-granted (add (env id) id (change id)))))
              (is (= 1 (count (goals id))))))
          (testing "one the person approved, or answered about, is the person's from then on"
            (doseq [[what st] {"an ask about the goal"       (answered-ask "Is the goal right?" "Yes")
                               "an answer naming it"         (answered-ask "Which way?" "Yes, that goal is good")
                               "an answer in Dutch"          (answered-ask "Which way?" "Ja, dat doel klopt")
                               "an answer nothing holds"     (answered-ask "Which way?" nil)
                               "a message about it"          {:chat [{:id "m" :from :person :text "The goal is fine."}]}
                               "a message about its criteria" {:chat [{:id "m" :from :person :text "The acceptance criteria are approved; do not change them"}]}
                               "one in Dutch"                {:chat [{:id "m" :from :person :text "De acceptatiecriteria kloppen."}]}
                               "an answer on when it is done" (answered-ask "Which way?" "Keep the done-when as it is")
                               "a Land"                      {:grants {:merge {:by "person" :occurrence 1}} :grant-seq 1}
                               "a Land since spent"          {:grant-seq 1}}]
              (reset! state {})
              (let [id (agents)]
                (reset! state st)
                (is (= :goal-change-not-granted (add (unit id) id (change id))) what)
                (is (= 1 (count (goals id))))))
            (reset! state {})
            (let [id (agents)]
              (ws/append-entry! :brian id {:kind :blocker}
                                (pr-str {:format :blocker :summary "s" :needs "Is this goal right?" :after "it goes on"}))
              (is (nil? (add (unit id) id (change id))) "a question still open approves nothing")
              (ws/append-entry! :brian id {:kind :blocker-answered}
                                (pr-str {:format :blocker-answered :summary "Yes."
                                         :blocker-seq (:seq (last (:entries (ws/read-ws :brian id))))}))
              (is (some? (add (unit id) id (change id))))))
          (testing "what they said before it was written approves nothing written since"
            (reset! state {:chat [{:id "m" :from :person :text "The goal is up to you."}] :grant-seq 1})
            (let [id (agents)]
              (is (nil? (add (unit id) id (change id))))
              (is (nil? (add (unit id) id (change id))))
              (swap! state update :chat conj {:id "m2" :from :person :text "That goal is right."})
              (is (= :goal-change-not-granted (add (unit id) id (change id))) "and what they say after does")
              (is (= 3 (count (goals id)))))
            (reset! state {}))
          (testing "words that do not speak of it leave it the agent's"
            (let [id (agents)]
              (doseq [st [(answered-ask "Red or blue?" "Red")
                          {:chat [{:id "m" :from :conductor :text "The goal is written."}]}
                          (assoc-in (answered-ask "Is the goal right?" nil) [:operator-asks "a" :status] :withdrawn)]]
                (reset! state st)
                (is (nil? (add (unit id) id (change id))) (pr-str st))))
            (reset! state {}))
          (testing "the person's goal is changed under their grant, once, and stays the person's"
            (let [id (persons)]
              (reset! state {:grants {:merge {:by "person"}}})
              (is (= :goal-change-not-granted (add (unit id) id (change id))) "a Land is no word on the goal")
              (reset! state {:grants {:intent {:by "person"}}})
              (is (= :goal-change-not-granted (add (seat id) id (change id))) "the grant is a unit's")
              (is (nil? (add (unit id) id (change id))))
              (is (= 1 (count @spent)))
              (is (= [nil nil] (map :by (goals id))))
              (is (= :goal-change-not-granted (add (unit id) id (change id))))
              (reset! state {:grants {:intent {:by "person"}}})
              (is (nil? (add (unit id) id (assoc goal :independent true))) "or one is added beside it")
              (is (nil? (add {} id (assoc goal :goal "p" :supersedes {:seq (:seq (last (goals id))) :why "w"})))
                  "outside every turn the person changes it as before")))
          (testing "a first goal written under their grant is the person's, and spends it"
            (reset! spent [])
            (reset! state {:grants {:intent {:by "person"}} :grant-seq 1})
            (let [id (fresh)]
              (is (nil? (add (unit id) id goal)))
              (is (= [nil] (map :by (goals id))))
              (is (= [(:seq (last (goals id)))] @spent))
              (is (= :goal-change-not-granted (add (unit id) id (change id))) "once spent, it takes their word again"))
            (reset! spent [])
            (reset! state {:grants {:intent {:by "person"}} :grant-seq 1})
            (doseq [env [seat (fn [_] (unit "ws-other"))]]
              (let [id (fresh)]
                (is (nil? (add (env id) id goal)))
                (is (= [:agent] (map :by (goals id))) "the grant is held by a unit of that workstream alone")))
            (is (= [] @spent))
            (reset! state {}))
          (testing "nobody says for nido who wrote it"
            (let [id (fresh)]
              (doseq [env [{} (unit id)]]
                (doseq [k [:by :unapproved]]
                  (let [e (try (with-redefs [task/turn-env (constantly env)]
                                 (task/entry-add* {:project "brian" :ws-id id :kind "intent" :unapproved {:by :agent}
                                                   :content (pr-str (assoc goal k {:by :agent}))}))
                               (catch clojure.lang.ExceptionInfo x x))]
                    (is (instance? Throwable e) "the text takes no such field"))))
              (is (= [] (goals id)))
              (with-redefs [task/turn-env (constantly {})]
                (task/entry-add* {:project "brian" :ws-id id :kind "intent" :unapproved {:by :agent} :content (pr-str goal)}))
              (is (= [nil] (map :by (goals id))) "nor does the command")))
          (testing "one written while the core did not answer is an agent's, on which any say counts"
            (let [id (fresh)]
              (with-redefs [wcore/state (fn [_ _] (throw (ex-info "no core" {})))]
                (is (nil? (add (unit id) id goal))))
              (is (= [:agent] (map :by (goals id))))
              (reset! state {:chat [{:id "m" :from :person :text "The goal is fine."}]})
              (is (= :goal-change-not-granted (add (unit id) id (change id))))
              (reset! state {})
              (is (nil? (add (unit id) id (change id))))))
          (testing "a core that does not answer admits no change"
            (let [id (agents)]
              (with-redefs [wcore/state (fn [_ _] (throw (ex-info "no core" {})))]
                (is (= :core-unanswered (add (unit id) id (change id)))))
              (is (= 1 (count (goals id)))))))))))

