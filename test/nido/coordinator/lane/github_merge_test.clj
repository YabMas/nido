(ns nido.coordinator.lane.github-merge-test
  (:require
   [nido.test.old-records :as old-records]
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [nido.platform.core :as core]
   [nido.coordinator.lane.github-merge :as gm]
   [nido.coordinator.record.entry :as entry]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.lane.reentry :as reentry]
   [nido.coordinator.record.workstream :as ws]
   [nido.core.client :as client]
   [nido.github.client :as gh]
   [nido.notion.client :as notion]))

(use-fixtures :each old-records/writes-old-records)

(def ^:private cfg
  {:repo "brian-study/brian" :poll "5m"
   :on-merge {:notion-status "Code Review" :remove-ball-holder "jaap"}})

(defn- poll-and-react!
  "What the :github adapter and the intake host do with a listing: each merged pull request is
   one pr-merged event, handed to the Lane's consumer."
  [project {:keys [repo] :as cfg}]
  (doseq [{:keys [number] :as pr} (:prs (gh/list-merged-prs repo))]
    (gm/on-merged! project cfg (assoc pr :repo repo :pr (str repo "#" number)))))

(defn- with-tmp [f]
  (let [tmp (fs/create-temp-dir)]
    (try (with-redefs [core/nido-root (constantly (str tmp))]
           (cstate/ensure-dirs!) (f tmp))
         (finally (fs/delete-tree tmp)))))

(defn- decide-and-clear!
  "A proceeding decision round on the design at `d`, and the clearance it writes at its position."
  [id d]
  (ws/append-entry! :brian id {:kind :design-decision}
                    (pr-str {:format :design-decision :recommend :proceed :design-seq d :reason "r"
                             :checks [{:check :relation-honest :status :held :note "n"}]}))
  (ws/append-entry-at! :brian id (count (:entries (ws/read-ws :brian id))) {:kind :design-cleared}
                       (pr-str {:format :design-cleared :design {:seq d}})))

(deftest new-merge-closes-workstream-and-nudges-notion
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs [{:adapter :notion :id "BR-7" :page-id "PAGE7"}
                                                  {:adapter :github :id "brian-study/brian#2"}]})
            props (atom nil)]
        (with-redefs [gh/list-merged-prs (fn [_] {:status :ok
                                                  :prs [{:number 2 :url "u2" :title "t2" :merged-at "y" :base "main"}]})
                      notion/keychain-token (constantly "tok")
                      notion/retrieve-page  (fn [_ _] {:properties {(keyword "Ball Holder") {:people [{:id "jaap"} {:id "other"}]}}})
                      notion/update-page-properties! (fn [pg p _] (reset! props {:page pg :props p}) {:ok true})]
          (poll-and-react! :brian cfg)
          (is (= :done (:outcome (ws/closure (ws/read-ws :brian (:id w))))) "workstream closed")
          (is (= "PAGE7" (:page @props)))
          (is (= {:status {:name "Code Review"}} (get-in @props [:props "Status"])))
          (is (= {:people [{:id "other"}]} (get-in @props [:props "Ball Holder"]))
              "jaap removed from Ball Holder, other kept")
          (is (nil? (get-in @props [:props "Participants"])) "Participants untouched"))))))

(deftest merge-appends-the-terminal-ledger-event
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs [{:adapter :github :id "brian-study/brian#5"}]})]
        (with-redefs [gh/list-merged-prs (fn [_] {:status :ok
                                                  :prs [{:number 5 :url "https://gh/5"
                                                         :title "Fix rounding" :merged-at "2026-08-20T10:00:00Z" :base "main"}]})
                      notion/keychain-token (constantly nil)]
          (poll-and-react! :brian cfg)
          (is (= {:format :merged :pr "brian-study/brian#5" :url "https://gh/5"
                  :title "Fix rounding" :merged-at "2026-08-20T10:00:00Z"}
                 (dissoc (ws/latest-entry :brian (:id w) :merged) :seq :at))))))))

(def ^:private a-baseline
  {:format       :baseline :strata []
   :intent       {:seq 1}
   :area         "order totalling"
   :bounded-by   "everything that reads or writes a money amount on an order"
   :shape        "The aggregate is the only thing that sums lines."
   :model        {:elements [{:id "mod-the-order-aggregate" :sort :module
                              :hides "the order in which lines are summed"
                              :interface "an order's total"}]
                  :claims   [{:id "c1" :about ["mod-the-order-aggregate"]
                              :statement "the aggregate is the only summing path"
                              :falsified-by "a caller outside the aggregate that reads lines and sums them"
                              :readings [{:lens :parnas/dependency :verdict :on-interface
                                          :because "callers take the total, never the lines"}]
                              :evidence {:by :round}
                              :read-at ["src/order/aggregate.clj:12"]}]}
   :read         ["src/order/aggregate.clj"]})

(def ^:private a-design
  {:format     :design :strata []
   :summary    "Round on the total."
   :shape      "One rounding boundary at the aggregate."
   :model      {:elements [{:id "mod-the-order-aggregate" :sort :module}]
                :claims   [{:id "rounded-once" :about ["mod-the-order-aggregate"]
                            :statement "a total is rounded exactly once"
                            :falsified-by "a total rounded twice"
                            :evidence {:by :round}}]}
   :standing   {:relation :conforms}
   :baseline   {:seq 2 :relation :within}
   :intent     {:seq 1}
   :effort     :M})

(deftest a-merge-names-the-design-its-pr-was-opened-under
  ;; The poll sees a landing after the fact. A design appended between the PR
  ;; opening and that poll is one the PR was never made under, so citing the
  ;; newest would record D1's work as shipping D2.
  (with-tmp
    (fn [_]
      (let [id   (:id (ws/create! :brian {:external-refs []}))
            add! #(ws/append-entry! :brian id {:kind %1} (pr-str %2))]
        (add! :intent {:format    :intent
                       :goal      "Totals match the invoice."
                       :done-when ["a multi-line order's total equals the sum of its invoice lines"]})
        (add! :baseline a-baseline)                                                   ; 2
        (add! :design a-design)                                                       ; 3 — D1
        (decide-and-clear! id 3)
        (ws/add-ref! :brian id {:adapter :github :id "brian-study/brian#5"
                                :url "https://gh/5" :title "Fix rounding"}
                     {:design 3})                                                    ; :pr-opened under D1
        (add! :design (assoc a-design :summary "Round per invoice line."))           ; 7 — D2
        (with-redefs [gh/list-merged-prs (fn [_] {:status :ok
                                                  :prs [{:number 5 :url "https://gh/5"
                                                         :title "Fix rounding" :merged-at "2026-09-11T10:00:00Z"
                                                         :base "main"}]})
                      notion/keychain-token (constantly nil)]
          (poll-and-react! :brian cfg)
          (is (= {:seq 3} (:design (ws/latest-entry :brian id :merged)))
              "D1, which the PR's own :pr-opened names — not D2, the newest when the poll saw it"))))))

(deftest a-collapsed-stack-lands-under-the-design-its-shipment-was-opened-under
  ;; `/land` merges a stack's TOP PR, and the :pr-opened was filed for the
  ;; BOTTOM one — so no record names the PR that lands, and the poll must not
  ;; fall through to the newest design for it.
  (with-tmp
    (fn [_]
      (let [id   (:id (ws/create! :brian {:external-refs []}))
            add! #(ws/append-entry! :brian id {:kind %1} (pr-str %2))]
        (add! :intent {:format    :intent
                       :goal      "Totals match the invoice."
                       :done-when ["a multi-line order's total equals the sum of its invoice lines"]})
        (add! :baseline a-baseline)                                                   ; 2
        (add! :design a-design)                                                       ; 3 — D1
        (decide-and-clear! id 3)
        (ws/add-ref! :brian id {:adapter :github :id "brian-study/brian#5"
                                :url "https://gh/5" :title "[1/2] Round the total"}
                     {:design 3})                                                    ; :pr-opened under D1
        (ws/add-ref! :brian id {:adapter :github :id "brian-study/brian#6"
                                :url "https://gh/6" :title "[2/2] Round the total"})
        (add! :design (assoc a-design :summary "Round per invoice line."))           ; 7 — D2
        (with-redefs [gh/list-merged-prs (fn [_] {:status :ok
                                                  :prs [{:number 6 :url "https://gh/6"
                                                         :title "[2/2] Round the total"
                                                         :merged-at "2026-09-11T10:00:00Z"
                                                         :base "main"}]})
                      notion/keychain-token (constantly nil)]
          (poll-and-react! :brian cfg)
          (is (= {:seq 3} (:design (ws/latest-entry :brian id :merged)))
              "D1, which the shipment's :pr-opened names — not D2, the newest when the poll saw it"))))))

(deftest a-merge-nothing-cites-is-reported-rather-than-attributed-by-append-order
  ;; The publisher named no design, so `record-pr-opened!` skipped its event and
  ;; no record names the PR. D2 appended before the poll must not be handed the
  ;; landing: the workstream still closes, the :merged is withheld, and the
  ;; warning says why.
  (with-tmp
    (fn [_]
      (let [id   (:id (ws/create! :brian {:external-refs []}))
            add! #(ws/append-entry! :brian id {:kind %1} (pr-str %2))]
        (add! :intent {:format    :intent
                       :goal      "Totals match the invoice."
                       :done-when ["a multi-line order's total equals the sum of its invoice lines"]})
        (add! :baseline a-baseline)                                                   ; 2
        (add! :design a-design)                                                       ; 3 — D1
        (binding [*err* (java.io.PrintWriter. (java.io.StringWriter.))]
          (ws/add-ref! :brian id {:adapter :github :id "brian-study/brian#7"
                                  :url "https://gh/7" :title "Fix rounding"}))      ; no :pr-opened
        (add! :design (assoc a-design :summary "Round per invoice line."))           ; 5 — D2
        (let [sw (java.io.StringWriter.)]
          (with-redefs [gh/list-merged-prs (fn [_] {:status :ok
                                                    :prs [{:number 7 :url "https://gh/7"
                                                           :title "Fix rounding" :merged-at "2026-09-11T10:00:00Z"
                                                           :base "main"}]})
                        notion/keychain-token (constantly nil)]
            (binding [*err* (java.io.PrintWriter. sw true)] (poll-and-react! :brian cfg)))
          (is (= :done (:outcome (ws/closure (ws/read-ws :brian id)))) "the close does not wait on a citation")
          (is (nil? (ws/latest-entry :brian id :merged))
              "no :merged under D2, which nothing says the PR was made under")
          (is (re-find #"brian-study/brian#7 .* names no :design" (str sw))
              "the missing citation is reported, naming the PR"))))))

(deftest a-stack-lands-one-merge-event
  ;; N layer PRs merge; the first closes the workstream and the rest hit the
  ;; already-closed no-op — so the timeline reads as one shipment, not N.
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs [{:adapter :github :id "brian-study/brian#8"}
                                                  {:adapter :github :id "brian-study/brian#9"}]})]
        (with-redefs [gh/list-merged-prs (fn [_] {:status :ok
                                                  :prs [{:number 8 :url "u8" :title "layer 1" :merged-at "z" :base "main"}
                                                        {:number 9 :url "u9" :title "layer 2" :merged-at "z" :base "main"}]})
                      notion/keychain-token (constantly nil)]
          (poll-and-react! :brian cfg)
          (is (= 1 (count (filter #(= :merged (:kind %))
                                  (:entries (ws/read-ws :brian (:id w))))))))))))

(deftest ledger-failure-does-not-cost-the-close
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs [{:adapter :github :id "brian-study/brian#6"}]})]
        (with-redefs [gh/list-merged-prs (fn [_] {:status :ok
                                                  :prs [{:number 6 :url "u6" :title "t6" :merged-at "y" :base "main"}]})
                      notion/keychain-token (constantly nil)
                      ws/append-entry! (fn [& _] (throw (ex-info "disk full" {})))]
          (poll-and-react! :brian cfg)
          (is (= :done (:outcome (ws/closure (ws/read-ws :brian (:id w)))))
              "the close is the important write; a failed append must not undo it"))))))

(deftest already-closed-workstream-is-noop
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs [{:adapter :github :id "brian-study/brian#3"}]})]
        (ws/close! :brian (:id w) :done)
        (let [calls (atom 0)]
          (with-redefs [gh/list-merged-prs (fn [_] {:status :ok :prs [{:number 3 :url "u" :title "t" :merged-at "z" :base "main"}]})
                        notion/keychain-token (fn [] (swap! calls inc) "tok")]
            (poll-and-react! :brian cfg)
            (is (zero? @calls) "already-closed ⇒ no Notion work")))))))

(deftest uncorrelated-merge-is-skipped
  (with-tmp
    (fn [_]
      (with-redefs [gh/list-merged-prs (fn [_] {:status :ok :prs [{:number 9 :url "u" :title "t" :merged-at "z" :base "main"}]})]
        (is (nil? (poll-and-react! :brian cfg)) "a merge no workstream carries changes nothing")
        (is (empty? (ws/list-ids :brian)))))))

(deftest correlation-is-case-insensitive
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {;; stored ref lower-cased ...
                                  :external-refs [{:adapter :github :id "brian-study/brian#5"}]})]
        (with-redefs [gh/list-merged-prs (fn [_] {:status :ok :prs [{:number 5 :url "u" :title "t" :merged-at "z" :base "main"}]})
                      notion/keychain-token (constantly nil)]   ; no notion work needed for this assertion
          ;; ... config repo is mixed-case; correlation must still match
          (poll-and-react! :brian (assoc cfg :repo "Brian-Study/Brian"))
          (is (= :done (:outcome (ws/closure (ws/read-ws :brian (:id w)))))
              "merge correlates despite repo-slug case mismatch"))))))

;; ── the merge TARGET, not just the ref ───────────────────────────────────────
;;
;; What stranded BR-5559: layer 2 of a two-layer stack merged into layer 1's
;; branch during a restack. It is a real merged PR carrying a ref the workstream
;; stamped, and the poller closed the workstream on it — while `main` never
;; received a line of the work.

(deftest stack-internal-merge-leaves-the-workstream-open
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs [{:adapter :notion :id "BR-5559" :page-id "PAGE"}
                                                  {:adapter :github :id "brian-study/brian#4693"}]})
            nudged (atom false)]
        (with-redefs [gh/list-merged-prs (fn [_] {:status :ok
                                                  :prs [{:number 4693 :url "u" :title "[2/2] layer two"
                                                         :merged-at "2026-08-26T15:22:57Z"
                                                         :base "impl-br-5559--enable-type-dropdown"}]})
                      notion/keychain-token (fn [] (reset! nudged true) "tok")]
          (poll-and-react! :brian cfg)
          (is (nil? (ws/closure (ws/read-ws :brian (:id w))))
              "a merge into the layer beneath ships nothing; the workstream stays open")
          (is (nil? (ws/latest-entry :brian (:id w) :merged))
              "and no :merged event claims otherwise in the ledger")
          (is (false? @nudged) "no Notion nudge for a merge that did not land"))))))

(deftest merge-with-no-reported-base-leaves-the-workstream-open
  ;; The guard reads a positive signal, so absence must withhold the close —
  ;; otherwise a `gh` that stops reporting baseRefName silently re-opens the
  ;; whole defect.
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs [{:adapter :github :id "brian-study/brian#11"}]})]
        (with-redefs [gh/list-merged-prs (fn [_] {:status :ok
                                                  :prs [{:number 11 :url "u" :title "t" :merged-at "z"}]})
                      notion/keychain-token (constantly nil)]
          (poll-and-react! :brian cfg)
          (is (nil? (ws/closure (ws/read-ws :brian (:id w))))
              "no base reported ⇒ no close"))))))

(deftest landing-branch-is-configurable
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs [{:adapter :github :id "brian-study/brian#12"}]})]
        (with-redefs [gh/list-merged-prs (fn [_] {:status :ok
                                                  :prs [{:number 12 :url "u" :title "t" :merged-at "z"
                                                         :base "master"}]})
                      notion/keychain-token (constantly nil)]
          (poll-and-react! :brian (assoc cfg :base "master"))
          (is (= :done (:outcome (ws/closure (ws/read-ws :brian (:id w)))))
              "a repo whose default branch is master closes on a merge into master"))))))

;; ── resolving the ticket to nudge ────────────────────────────────────────────
;;
;; A :notion ref gets a :page-id only when the spawning event's payload carried
;; one. Older spawn paths emitted just the BR-####, so seven of brian's
;; workstreams hold a ref with a :url and nothing else — and the nudge used to
;; treat those as "no ticket" and return quietly.

(deftest notion-nudge-falls-back-to-the-ref-url
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian
                {:stage :in-progress
                 :external-refs
                 [{:adapter :notion :id "BR-5559"
                   :url "https://app.notion.com/p/Change-of-Question-Type-37afca9f403c80e4b658d113caf5fef6"}
                  {:adapter :github :id "brian-study/brian#20"}]})
            props (atom nil)]
        (with-redefs [gh/list-merged-prs (fn [_] {:status :ok
                                                  :prs [{:number 20 :url "u" :title "t" :merged-at "z"
                                                         :base "main"}]})
                      notion/keychain-token (constantly "tok")
                      notion/retrieve-page  (fn [_ _] {:properties {}})
                      notion/update-page-properties! (fn [pg p _] (reset! props {:page pg :props p}) {:ok true})]
          (poll-and-react! :brian cfg)
          (is (= "37afca9f-403c-80e4-b658-d113caf5fef6" (:page @props))
              "the page-id comes out of the ref's URL when the ref does not store one")
          (is (= {:status {:name "Code Review"}} (get-in @props [:props "Status"]))))))))

(deftest unresolvable-notion-ref-is-reported-not-swallowed
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs [{:adapter :notion :id "BR-5477"}
                                                  {:adapter :github :id "brian-study/brian#21"}]})
            sw (java.io.StringWriter.)
            pw (java.io.PrintWriter. sw)]
        (with-redefs [gh/list-merged-prs (fn [_] {:status :ok
                                                  :prs [{:number 21 :url "u" :title "t" :merged-at "z"
                                                         :base "main"}]})
                      notion/keychain-token (constantly "tok")
                      notion/update-page-properties! (fn [& _] (is false "must not write with no page-id"))]
          (binding [*err* pw]
            (poll-and-react! :brian cfg)
            (.flush pw))
          (is (= :done (:outcome (ws/closure (ws/read-ws :brian (:id w)))))
              "the merge is real; the close stands")
          (is (re-find #"no resolvable page-id" (str sw))
              "and the skipped nudge is said out loud"))))))

(deftest workstream-without-a-notion-ref-nudges-nothing-quietly
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs [{:adapter :github-issue :id "brian-study/brian#99"}
                                                  {:adapter :github :id "brian-study/brian#22"}]})
            sw (java.io.StringWriter.)
            pw (java.io.PrintWriter. sw)]
        (with-redefs [gh/list-merged-prs (fn [_] {:status :ok
                                                  :prs [{:number 22 :url "u" :title "t" :merged-at "z"
                                                         :base "main"}]})
                      notion/keychain-token (constantly "tok")]
          (binding [*err* pw]
            (poll-and-react! :brian cfg)
            (.flush pw))
          (is (= :done (:outcome (ws/closure (ws/read-ws :brian (:id w))))))
          (is (nil? (re-find #"page-id" (str sw)))
              "a GitHub-issue workstream has no ticket to nudge; that is not a gap"))))))

;; ── a page whose database has no Ball Holder ─────────────────────────────────
;; nido's own cross-project follow-up DB issues FU-# ids through the same
;; :notion adapter as a project ticket, and its pages define no Ball Holder.
;; Notion applies a property update as one request, so naming a property the
;; database does not define fails the WHOLE call — the status write included.
;; Measured live 2026-09-04: FU-4 and FU-15 both sit at Status=Open on a select
;; property, with merged PRs and closed workstreams behind them.

(deftest ball-holder-is-skipped-when-the-page-has-no-such-property
  (with-tmp
    (fn [_]
      (ws/create! :brian {:external-refs [{:adapter :notion :id "FU-4" :page-id "FUPAGE"}
                                          {:adapter :github :id "brian-study/brian#9"}]})
      (let [props (atom nil)]
        (with-redefs [gh/list-merged-prs (fn [_] {:status :ok
                                                  :prs [{:number 9 :url "u9" :title "t9" :merged-at "y" :base "main"}]})
                      notion/keychain-token (constantly "tok")
                      ;; A follow-up page: no Ball Holder anywhere in :properties.
                      notion/retrieve-page  (fn [_ _] {:properties {:Status {:type "select" :select {:name "Open"}}}})
                      notion/update-page-properties! (fn [pg p _] (reset! props {:page pg :props p}) {:ok true})]
          (poll-and-react! :brian cfg)
          (is (nil? (get-in @props [:props "Ball Holder"]))
              "a property the page's database does not define is never written")
          (is (= {:status {:name "Code Review"}} (get-in @props [:props "Status"]))
              "the status write still goes out — it is no longer dragged down with it"))))))

(deftest nothing-to-write-writes-nothing
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs [{:adapter :notion :id "FU-4" :page-id "FUPAGE"}
                                                  {:adapter :github :id "brian-study/brian#9"}]})
            called (atom false)]
        ;; :notion-status dropped (what brian's config becomes once its own
        ;; notifier owns the Review transition) plus a page with no Ball Holder
        ;; leaves an empty props map — and an empty map must not become a request.
        (with-redefs [gh/list-merged-prs (fn [_] {:status :ok
                                                  :prs [{:number 9 :url "u9" :title "t9" :merged-at "y" :base "main"}]})
                      notion/keychain-token (constantly "tok")
                      notion/retrieve-page  (fn [_ _] {:properties {:Status {:type "select"}}})
                      notion/update-page-properties! (fn [_ _ _] (reset! called true) {:ok true})]
          (poll-and-react! :brian
                              {:repo "brian-study/brian" :poll "5m"
                               :on-merge {:remove-ball-holder "jaap"}})
          ;; Asserted BEFORE the negative one: without it, a workstream that
          ;; failed to correlate would leave @called false and the test would
          ;; pass having exercised nothing.
          (is (= :done (:outcome (ws/closure (ws/read-ws :brian (:id w)))))
              "the merge did correlate and the workstream closed")
          (is (false? @called)
              "no property to write ⇒ no Notion request at all"))))))

(def ^:private a-phased-design
  (assoc a-design
         :holds  {"rounded-once" :on-completion}
         :phases [{:claim "both paths round" :habitable "h" :exit {:kind :soak :criterion "a week"}
                   :undo {:how :revert :by "r"}}
                  {:claim "the old path is removed" :habitable "h" :exit {:kind :completion :criterion "done"}
                   :undo {:how :none :why "gone"}}]))

(deftest a-phase-that-is-not-the-last-lands-between-phases-and-delivers-no-ticket
  (with-tmp
    (fn [_]
      (let [id    (:id (ws/create! :brian {:external-refs [{:adapter :notion :id "BR-9" :page-id "PAGE9"}]}))
            add!  #(ws/append-entry! :brian id {:kind %1} (pr-str %2))
            nudged (atom false)]
        (add! :intent {:format :intent :goal "g" :done-when ["d"]})
        (add! :baseline a-baseline)
        (add! :design a-phased-design)
        (decide-and-clear! id 3)
        (ws/add-ref! :brian id {:adapter :github :id "brian-study/brian#9" :url "https://gh/9" :title "p1"}
                     {:design 3})
        (with-redefs [gh/list-merged-prs (fn [_] {:status :ok
                                                  :prs [{:number 9 :url "https://gh/9" :title "p1"
                                                         :merged-at "z" :base "main"}]})
                      notion/keychain-token (constantly "tok")
                      notion/update-page-properties! (fn [& _] (reset! nudged true) {:ok true})
                      notion/retrieve-page (fn [& _] {:properties {}})]
          (poll-and-react! :brian cfg)
          (is (= :between-phases (:outcome (ws/closure (ws/read-ws :brian id)))))
          (is (ws/latest-entry :brian id :merged) "the landing is still recorded")
          (is (not @nudged) "phase 1 of 2 moves no ticket"))))))

;; Read as holding no plan, a design that could not be read would close the workstream done and
;; deliver its ticket on the landing of its first phase.
(deftest a-landing-whose-plan-could-not-be-read-closes-nothing
  (with-tmp
    (fn [_]
      (let [id     (:id (ws/create! :brian {:external-refs [{:adapter :notion :id "BR-9" :page-id "PAGE9"}]}))
            add!   #(ws/append-entry! :brian id {:kind %1} (pr-str %2))
            nudged (atom false)
            real   client/entry-contents
            merge! #(gm/on-merged! :brian cfg {:repo "brian-study/brian" :number 9 :url "https://gh/9" :title "p1"
                                               :merged-at "z" :base "main"})]
        (add! :intent {:format :intent :goal "g" :done-when ["d"]})
        (add! :baseline a-baseline)
        (add! :design a-phased-design)
        (decide-and-clear! id 3)
        (ws/add-ref! :brian id {:adapter :github :id "brian-study/brian#9" :url "https://gh/9" :title "p1"} {:design 3})
        (with-redefs [notion/keychain-token (constantly "tok")
                      notion/update-page-properties! (fn [& _] (reset! nudged true) {:ok true})
                      notion/retrieve-page (fn [& _] {:properties {}})]
          (let [before (ws/read-ws :brian id)]
            (run! (fn [c] (reset! c {})) [@#'entry/texts @#'entry/parsed-cache])
            (with-redefs [client/entry-contents (fn [k seqs] (update (real k seqs) :entries dissoc 3))]
              (is (= [:entry-unread 3 :design]
                     (try (merge!) (catch clojure.lang.ExceptionInfo e ((juxt :reason :seq :kind) (ex-data e)))))))
            (is (= before (ws/read-ws :brian id)) "nothing is recorded"))
          (merge!)
          (is (= :between-phases (:outcome (ws/closure (ws/read-ws :brian id)))) "tried again, it lands the phase")
          (is (not @nudged)))))))

(deftest a-phase-closes-under-the-plan-its-pr-was-opened-under
  ;; A design appended after the PR opened is not the plan this landing is a
  ;; phase of. Reading the newest would close :done under D2 and deliver the
  ;; ticket on what is only phase 1 of D1.
  (with-tmp
    (fn [_]
      (let [id    (:id (ws/create! :brian {:external-refs [{:adapter :notion :id "BR-9" :page-id "PAGE9"}]}))
            add!  #(ws/append-entry! :brian id {:kind %1} (pr-str %2))
            nudged (atom false)]
        (add! :intent {:format :intent :goal "g" :done-when ["d"]})
        (add! :baseline a-baseline)
        (add! :design a-phased-design)                                               ; 3 — D1, phased
        (decide-and-clear! id 3)
        (ws/add-ref! :brian id {:adapter :github :id "brian-study/brian#9" :url "https://gh/9" :title "p1"}
                     {:design 3})
        (add! :design (assoc a-design :summary "Round per invoice line."))           ; 7 — D2, unphased
        (with-redefs [gh/list-merged-prs (fn [_] {:status :ok
                                                  :prs [{:number 9 :url "https://gh/9" :title "p1"
                                                         :merged-at "z" :base "main"}]})
                      notion/keychain-token (constantly "tok")
                      notion/update-page-properties! (fn [& _] (reset! nudged true) {:ok true})
                      notion/retrieve-page (fn [& _] {:properties {}})]
          (poll-and-react! :brian cfg)
          (is (= :between-phases (:outcome (ws/closure (ws/read-ws :brian id))))
              "D1's plan, which the landing is attributed to, decides — not D2")
          (is (= {:seq 3} (:design (ws/closure (ws/read-ws :brian id))))
              "and the close names that plan, which governs until its gate opens")
          (is (not @nudged) "phase 1 of D1 moves no ticket"))))))

(deftest a-failed-merge-record-still-closes-and-is-not-retried
  ;; The close is the landing's record for a phase gate, so a lost :merged strands
  ;; nothing — and a retry written later could land behind the next phase's gate.
  (with-tmp
    (fn [_]
      (let [w   (ws/create! :brian {:external-refs [{:adapter :github :id "brian-study/brian#6"}]})
            prs (fn [_] {:status :ok
                         :prs [{:number 6 :url "u6" :title "t6" :merged-at "y" :base "main"}]})]
        (with-redefs [gh/list-merged-prs prs
                      notion/keychain-token (constantly nil)
                      ws/append-entry! (fn [& _] (throw (ex-info "disk full" {})))]
          (binding [*err* (java.io.PrintWriter. (java.io.StringWriter.))]
            (poll-and-react! :brian cfg)))
        (is (= :done (:outcome (ws/closure (ws/read-ws :brian (:id w))))) "closed regardless")
        (with-redefs [gh/list-merged-prs prs notion/keychain-token (constantly nil)]
          (poll-and-react! :brian cfg))
        (is (nil? (ws/latest-entry :brian (:id w) :merged)) "and nothing retries the record")))))

;; ── a landing's merge-queue steps ────────────────────────────────────────────

(defn- landing-steps [id]
  (->> (ws/entries-of :brian id :landing) (remove #(= :submitted (:step %))) (mapv #(dissoc % :seq :at))))

(defn- submitted! [id pr]
  (ws/append-entry! :brian id {:kind :landing} (pr-str {:format :landing :step :submitted :pr pr :via :queue})))

(defn- step [n s id at & [reason]]
  (cond-> {:kind "merge-queue-step" :project "brian" :repo "brian-study/brian"
           :pr (str "brian-study/brian#" n) :number n :step s :queue-event id :at at}
    reason (assoc :reason reason)))

(deftest a-landing-workstreams-queue-steps-are-recorded-once-each
  (with-tmp
    (fn [_]
      (let [landing (ws/create! :brian {:external-refs [{:adapter :github :id "brian-study/brian#7"}]})
            idle    (ws/create! :brian {:external-refs [{:adapter :github :id "brian-study/brian#8"}]})]
        (submitted! (:id landing) "brian-study/brian#7")
        (submitted! (:id idle) "brian-study/brian#8")
        (doseq [_ [1 2]]
          (gm/on-queue-step! :brian (step 7 "added" "A1" "t1"))
          (gm/on-queue-step! :brian (step 7 "removed" "R1" "t2" "CI failed"))
          (gm/on-queue-step! :brian (step 7 "added" "A2" "t3")))
        (is (= [{:format :landing :step :queued :pr "brian-study/brian#7" :event-id "A1" :event-at "t1"}
                {:format :landing :step :ejected :pr "brian-study/brian#7" :event-id "R1" :event-at "t2"
                 :reason "CI failed"}
                {:format :landing :step :queued :pr "brian-study/brian#7" :event-id "A2" :event-at "t3"}]
               (landing-steps (:id landing)))
            "each event once, however often it is consumed; the ejection kept beside the re-queue")
        (is (empty? (landing-steps (:id idle))))))))

(deftest a-queue-step-one-workstream-cannot-record-still-reaches-the-other
  (with-tmp
    (fn [_]
      (let [[a b] (repeatedly 2 #(:id (ws/create! :brian {:external-refs [{:adapter :github :id "brian-study/brian#7"}]})))
            told  (atom [])
            core  {:granted? (constantly true) :notice! (fn [_ id _ _] (swap! told conj id))}
            once! ws/append-entry-once!]
        (run! #(submitted! % "brian-study/brian#7") [a b])
        (doseq [bad [a b]]
          (with-redefs [ws/append-entry-once! (fn [p id & more]
                                                (if (= bad id) (throw (ex-info "could not be read" {}))
                                                    (apply once! p id more)))]
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not recorded on"
                                  (gm/on-queue-step! :brian (step 7 "removed" (str "R-" bad) "t1" "CI failed") core)))))
        (is (= [[(str "R-" b)] [(str "R-" a)]] (map #(map :event-id (landing-steps %)) [a b])))
        (is (= [b a] @told))))))

(deftest a-queue-step-is-not-consumed-while-a-landing-could-not-be-read
  (with-tmp
    (fn [_]
      (let [[a b] (repeatedly 2 #(:id (ws/create! :brian {:external-refs [{:adapter :github :id "brian-study/brian#7"}]})))
            told  (atom [])
            core  {:granted? (constantly true) :notice! (fn [_ id _ _] (swap! told conj id))}
            real  client/entry-contents
            eject #(gm/on-queue-step! :brian (step 7 "removed" "R1" "t1" "CI failed") core)
            ;; the content of `id`'s entries is not answered, and nothing read before is held
            blind (fn [id f]
                    (run! (fn [c] (reset! c {})) [@#'entry/texts @#'entry/parsed-cache])
                    (with-redefs [client/entry-contents
                                  (fn [k seqs] (if (= k (client/ws-key :brian id)) {:entries {}} (real k seqs)))]
                      (f)))
            unread (fn [id]
                     (try (blind id eject) nil
                          (catch clojure.lang.ExceptionInfo e
                            (map (comp (juxt :reason :ws-id :seq :kind) ex-data) (.getSuppressed e)))))]
        (run! #(submitted! % "brian-study/brian#7") [a b])
        (is (= [[:entry-unread a 1 :landing]] (unread a)) "the unread entry is named")
        (is (= [[] ["R1"]] (map #(map :event-id (landing-steps %)) [a b])) "the one read has its step")
        (eject)
        (is (= [["R1"] ["R1"]] (map #(map :event-id (landing-steps %)) [a b])) "tried again, once each")
        (is (= #{a b} (set @told)))
        (testing "a closed workstream's step is recorded beside an open one that could not be read"
          (ws/close! :brian b :done nil :person)
          (is (thrown? clojure.lang.ExceptionInfo
                       (blind a #(gm/on-queue-step! :brian (step 7 "added" "A2" "t2")))))
          (is (= ["R1" "A2"] (map :event-id (landing-steps b)))))))))

(deftest a-removal-that-was-the-merge-is-not-an-ejection
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs [{:adapter :github :id "brian-study/brian#9"}]})]
        (submitted! (:id w) "brian-study/brian#9")
        (gm/on-queue-step! :brian (step 9 "added" "A1" "t1"))
        (gm/on-queue-step! :brian (step 9 "removed" "R1" "t2" "CI failed"))
        (gm/on-queue-step! :brian (step 9 "removed" "R2" "t3" "MERGED"))
        (is (= [:queued :ejected] (map :step (landing-steps (:id w))))
            "a removal GitHub says was the merge is not an ejection")
        (testing "an ejection consumed after the merge closed the workstream is still recorded on it"
          (ws/close! :brian (:id w) :done nil :person)
          (gm/on-queue-step! :brian (step 9 "removed" "R3" "t4" "CI failed"))
          (is (= [:queued :ejected :ejected] (map :step (landing-steps (:id w))))))))))

(deftest only-the-current-landings-pr-is-read-and-only-while-the-core-says-it-lands
  (with-tmp
    (fn [_]
      (let [w        (ws/create! :brian {:external-refs [{:adapter :github :id "brian-study/brian#3"}
                                                         {:adapter :github :id "brian-study/brian#4"}]})
            other    (ws/create! :brian {:external-refs [{:adapter :github :id "brian-study/brian#5"}]})
            landing? (fn [_ id] (not= id (:id other)))]
        (submitted! (:id other) "brian-study/brian#5")
        (is (= [] (gm/landing-prs :brian "brian-study/brian" landing?))
            "a landing that submitted nothing has no PR to read")
        (submitted! (:id w) "brian-study/brian#3")
        (ws/append-entry! :brian (:id w) {:kind :reopened} (pr-str {:format :reopened}))
        (is (= [] (gm/landing-prs :brian "brian-study/brian" landing?))
            "a PR an earlier landing submitted is never read again")
        (submitted! (:id w) "brian-study/brian#4")
        (is (= [4] (gm/landing-prs :brian "brian-study/brian" landing?))
            "only the PR the current landing submitted, of a workstream the core says is landing")
        (is (= [] (gm/landing-prs :brian "brian-study/brian" nil)) "no landing reading reads no queue")))))

(deftest a-step-consumed-after-the-next-phase-opened-is-recorded-on-the-landing-that-submitted-it
  (with-tmp
    (fn [_]
      (let [w (ws/create! :brian {:external-refs [{:adapter :github :id "brian-study/brian#11"}]})]
        (submitted! (:id w) "brian-study/brian#11")
        (ws/append-entry! :brian (:id w) {:kind :reopened} (pr-str {:format :reopened}))
        (gm/on-queue-step! :brian (step 11 "removed" "R1" "t1" "CI failed"))
        (is (= [:ejected] (map :step (landing-steps (:id w))))
            "the PR is no longer the current landing's, and its delayed ejection still lands on it")))))
