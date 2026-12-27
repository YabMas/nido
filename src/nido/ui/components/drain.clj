(ns nido.ui.components.drain
  "A drain as the person operates it: the index of open drains, the start of a drain, and a
   drain's page — its header and one tab — each rendered over the value
   `nido.coordinator.view.drains` reads.

   HIDES how a drain is laid out. The index is one row per open drain, each linking to the
   drain's own page. A drain's page opens with its header — what the drain is for, its phase
   steps and who owes its next move — then its tabs, each named by the URL, so the poll
   re-renders the tab it is on and never another. Every fold, filter, selection, confirm and
   typed reason inside a tab lives in a page signal `signals` declares, which the page seeds
   outside the polled element, only when missing, so the poll's morph never shuts or erases what
   the person has open. Everything here is read from the one drain value and stored nowhere.

   Every link and request it draws is its caller's router's, given an action and its params: the
   URL of a link — `:drain-page` {:project :ws-id :tab?} and `:workstream` {:project :ws-id} —
   and the whole Datastar request of an act — `:drain-act` {:project :ws-id :tab :act :arg?} and
   `:drain-start` {:scope} — so no request is spelled here, the catalog renders it posting
   nowhere and the dashboard renders it posting to its routes. What a form
   of it posts is declared in `nido.ui.forms`, where its controls take their names from."
  (:require [clojure.string :as str]
            [nido.coordinator.report :as report]
            [nido.coordinator.view.runs :as runs-view]
            [nido.coordinator.view.workstreams :as wsv]
            [nido.ui.components.control :as c]
            [nido.ui.components.state :as state]
            [nido.ui.forms :as forms]))

(defn- ago [iso]
  (if (str/blank? (str iso)) "" (runs-view/format-age iso)))

(def ^:private drain-tabs
  "A drain page's tabs, in order, each with its words."
  [[:overview "Overview"] [:coverage "Coverage"] [:recipe "Recipe"] [:activity "Activity"]])

(defn- routed
  "Drain `d` carrying `router`, which every URL drawn for it is asked for."
  [d router]
  (assoc d ::router router))

(defn- drain-href
  "Drain `d`'s page, on `tab` when one is named."
  [{:keys [project ws-id] ::keys [router]} tab]
  (router :drain-page (cond-> {:project project :ws-id ws-id} tab (assoc :tab (name tab)))))

(defn- drain-act
  "The request an act on drain `d` makes from tab `tab`, as the router spells it: answered with
   that tab's fragment."
  [{:keys [project ws-id] ::keys [router]} tab act & [arg]]
  (router :drain-act (cond-> {:project project :ws-id ws-id :tab (name tab) :act act}
                       arg (assoc :arg (str arg)))))

(defn- ws-href
  "Workstream `ws-id`'s own page, in drain `d`'s project."
  [{:keys [project] ::keys [router]} ws-id]
  (router :workstream {:project project :ws-id ws-id}))

(defn- sig
  "A page signal's name for `parts`: letters, digits and underscores only."
  [& parts]
  (str/replace (str/join "_" (map str parts)) #"[^A-Za-z0-9_]" "_"))

(defn- js-str
  "`s` as a single-quoted JavaScript string literal, for a data-* expression."
  [s]
  (str "'" (str/replace (str s) #"['\\\\]" "") "'"))

(defn- established-by [d {:keys [ws-id commit]}]
  (cond
    ws-id  (list "workstream " [:a.mono {:href (ws-href d ws-id)} ws-id])
    commit (list "commit " [:span.mono commit])
    :else  "nothing recorded"))

(defn- exempt-words
  "The exempt figure: the count, or the words saying the reading reported none — never zero."
  [x]
  (if (= :not-reported x) "exemptions not reported" (str x)))

;; ── the index ──────────────────────────────────────────────────────────────

(defn- index-row [{:keys [charter progress readings version slices needs] :as d}]
  (let [current (filterv #(= version (:recipe %)) readings)
        flying  (count (remove #(#{:landed :closed} (:column %)) slices))]
    [:tr.drain-row
     [:td [:a {:href (drain-href d nil)} (or (:exit charter) (:ws-id d))]
      [:div.meta (str (:project d) (when (:exit charter) (str " · " (:ws-id d))))]]
     [:td (if progress
            (list (c/meter {:value (if (pos? (:start progress)) (/ (:drained progress) (:start progress)) 1)
                            :aria-label "drained of the start"})
                  [:div.meta (str (:drained progress) " of " (:start progress) " drained · "
                                  (:remaining progress) " remaining")])
            [:span.meta "no census under its recipe"])]
     [:td (c/sparkline {:values (mapv :remaining current) :label "census under the current recipe"})]
     [:td (str flying) [:div.meta "in flight"]]
     [:td (let [x (:exempt progress)] (if (int? x) (str x) "not reported"))]
     [:td (when (seq needs) (list (state/owner-tag :person) " " (str (count needs))))
      (when (:rose? progress)
        [:div.meta.meta-failed (str "rose " (:since-previous progress) " since the last reading")])]]))

(defn ^{:malli/schema [:=> [:cat [:vector :map] fn? [:maybe :string]] :any]}
  index
  "The drains index: one row per open drain — its exit criterion, its progress as a meter of
   drained out of its start, its census as a sparkline, its slices in flight, its exempt figure
   and how many decisions it owes the person — each linking to the drain's own page; a project
   whose drains could not be read, with why; and `notice`, what an act was refused for."
  [drains router notice]
  (let [{bad true ok false} (group-by #(contains? % :unreadable) drains)]
    (list
     (when notice [:p.meta.meta-failed notice])
     (for [{:keys [project unreadable]} bad]
       [:p.meta.meta-failed (str project "'s drains could not be read: " unreadable)])
     (cond
       (seq ok)
       [:table.drain-index
        [:thead [:tr [:th "drain"] [:th "progress"] [:th "census"] [:th "slices"] [:th "exempt"] [:th "needs you"]]]
        [:tbody (map #(index-row (routed % router)) ok)]]

       ;; a project that could not be read may have drains open
       (empty? bad)
       [:p.ops-empty "No drain is open. Start one below once a pattern is established."]))))

(defn ^{:malli/schema [:=> [:cat fn? :map :boolean [:sequential :map]] :any]}
  start-form
  "The person's start of a drain: the project (fixed by the scope when it names one), the exit
   criterion, and what established the pattern — one choice between a workstream, chosen among
   the Establish workstreams in `established` that concluded their pattern established, and a
   landed commit, with the field for the chosen one. Posts to the router's `:drain-start` for
   `scope`. Folded below the drains while any is open, open when none is."
  [router {:keys [scope projects]} open? established]
  (let [scoped? (and scope (not= "all" scope))
        start   (forms/form :drain-start)]
    [:details.drain-start (when open? {:open true})
     [:summary "Start a drain"]
     (c/form-section
      "What the drain rolls out"
      (if scoped?
        [:p.meta (str "in " scope)]
        (c/labelled "Project"
                    (c/select {"data-bind" (forms/bound start :project)} (cons ["" "project…"] projects))))
      (c/labelled "Exit criterion"
                  (c/text-input {"data-bind" (forms/bound start :exit)
                                 :placeholder "what is true when the drain is done"}))
      (c/labelled "Established by"
                  (c/select {"data-bind" (forms/bound start :source)}
                            [["ws" "a workstream"] ["commit" "a landed commit"]]))
      [:div {"data-show" (str "$" (forms/bound start :source) " !== 'commit'")}
       (if (seq established)
         (c/labelled "Established by the Establish workstream"
                     (c/select {"data-bind" (forms/bound start :ws)}
                               (cons ["" "workstream…"]
                                     (for [{:keys [ws-id candidate]} established]
                                       [ws-id (str candidate " — " ws-id)]))))
         [:p.meta "No Establish workstream of this project concluded its pattern established yet."])]
      [:div {"data-show" (str "$" (forms/bound start :source) " === 'commit'")}
       (c/labelled "Landed commit"
                   (c/text-input {"data-bind" (forms/bound start :commit) :placeholder "rev"}))]
      [:div (c/button {"data-on:click" (router :drain-start {:scope scope})}
                      "Start the drain")])]))


;; ── a recipe diff ───────────────────────────────────────────────────────────

(def ^:private recipe-field-label
  {:steps "steps" :ready-gates "ready gates" :standing-orders "standing orders"
   :plan-template "plan template" :counter "census counter"})

(def ^:private diff-mark
  {:add ["rd-add" "+" "added"] :del ["rd-del" "−" "removed"] :same ["rd-same" " " "unchanged"]})

(defn- diff-block
  "A recipe diff as view-drains reads it — [field lines] — line by line, each line marked. The
   census counter's lines are a command, set as one; every other field's are sentences."
  [diff]
  [:div.recipe-diff
   (for [[k lines] diff]
     [:div.rd-field
      [:div.rd-field-h (get recipe-field-label k (name k))]
      (if (empty? lines)
        [:p.meta "empty in both"]
        [:ol.rd-lines {:class (when (= :counter k) "rd-command")}
         (for [[mark line] lines
               :let [[cls sign words] (diff-mark mark)]]
           [:li {:class cls :title words} [:span.rd-sign sign] line])])])])

(defn- diff-counts-line [counts]
  (str/join " · " (for [[k {:keys [add del]}] counts :when (pos? (+ add del))]
                    (str (get recipe-field-label k (name k)) " +" add " −" del))))

;; ── the header ─────────────────────────────────────────────────────────────

(defn- slice-doing
  "What runs on a slice or the drain, from what the work plane handed the view."
  [o]
  (when o
    (list (state/state-mark (select-keys o [:live :stuck]) (:doing o))
          (when-let [w (wsv/doing-label (:doing o))] (list " " [:span.meta w])))))

(defn- drain-header [{:keys [charter version] :as d} tab]
  [:header.drain-head
   [:h1 (or (:exit charter) (:ws-id d))]
   [:p.meta
    (str (:project d) (when (:exit charter) (str " · " (:ws-id d)))) " · established by " (established-by d (:established-by charter))
    (when (:at charter) (str " · chartered " (ago (:at charter))))
    " · " (if version
            [:a {:href (drain-href d :recipe)} (str "recipe v" version)]
            "no recipe yet")]
   (c/tabs {:class "drain-tabs"}
           (for [[k words] drain-tabs] {:label words :href (drain-href d k) :current? (= k tab)}))])

;; ── Overview: needs you ────────────────────────────────────────────────────

(defn- reject-controls
  "Reject with a reason: the reason is typed into a signal held outside the polled fragment."
  [d tab n]
  (let [s (forms/bound (forms/form :drain-reject n) :reason)]
    [:div.drain-reject
     (c/textarea {"data-bind" s :rows "2" :placeholder "why you reject it"})
     (c/button {"data-on:click" (drain-act d tab "reject" n)
                "data-attr:disabled" (str "!$" s " || !$" s ".trim()")}
               "Reject with this reason")]))

(defn- drain-proposal-card [d tab {n :seq :keys [reason at counts diff]}]
  (let [open (sig "drDiff" n)]
    [:div.drain-need
     [:h3.drain-section-h (str "Recipe proposal #" n)]
     [:p reason]
     [:p.meta (str "proposed " (ago at)) (when (seq counts) (str " · " (diff-counts-line counts)))]
     (c/quiet-button {"data-on:click" (str "$" open " = !$" open) "data-attr:aria-pressed" (str "$" open)}
                     "Full diff")
     [:div {"data-show" (str "$" open)} (diff-block diff)]
     [:div.drain-acts
      (c/button {:emphasis :primary "data-on:click" (drain-act d tab "approve" n)} "Approve")]
     (reject-controls d tab n)]))

(defn- review-words [{:keys [status findings-remaining remaining-parked passed?]}]
  (if status
    (str (name status) (if passed? " — passed" " — not passed") " · "
         findings-remaining " finding" (when (not= 1 findings-remaining) "s") " remaining · "
         remaining-parked " parked")
    "none yet"))

(defn- checks-block
  "The three checks land! makes, and the ready gates as one list under the review's one verdict —
   no pass or fail shown per gate."
  [{:keys [rests-landed? review cleared? gates]}]
  [:div.drain-checks
   [:ul.drain-list
    [:li (str "every plan it rests on landed: " (if rests-landed? "yes" "no"))]
    [:li (str "the newest review of its batch: " (review-words review))]
    [:li (str "the coordinator's clearance: " (if cleared? "given" "not given"))]]
   (when (seq gates)
     (list [:div.meta (str "Ready gates, judged together by that review — "
                           (if (:passed? review) "passed" "not passed") ":")]
           [:ul.drain-list (for [g gates] [:li g])]))])

(defn- pr-line [pr]
  (if pr [:a {:href pr} pr] [:span.meta "no PR recorded"]))

(defn- moved-words
  "Where a move sent an instance: a plan, the closing batch, or out of every batch — still due only
   where `due?` says it is, since one moved out can have drained."
  [to due?]
  (cond
    (map? to)     (str "moved to plan #" (:plan to))
    (= :closing to) "moved to the closing batch"
    (= :out to)   (str "moved out of every batch" (when due? " — still due"))
    :else         "in no batch"))

(defn- land-card [d tab {:keys [ws-id checks instances pr moved-off]}]
  [:div.drain-need
   [:h3.drain-section-h "Land " [:a.mono {:href (ws-href d ws-id)} ws-id]]
   (checks-block checks)
   [:p "Batch: " (str/join ", " instances)]
   [:p "PR: " (pr-line pr)]
   (when (seq moved-off)
     [:div [:div.meta "Moved off its batch by the coordinator — not this slice's, still due:"]
      [:ul.drain-list (for [i moved-off] [:li [:span.mono i]])]])
   [:div.drain-acts
    (c/button {:emphasis :primary "data-on:click" (drain-act d tab "land" ws-id)} "Land")]])

(defn- escalation-card [d {:keys [ws-id questions]}]
  [:div.drain-need
   [:h3.drain-section-h "Escalation on " [:a.mono {:href (ws-href d ws-id)} ws-id]]
   (for [{:keys [question context recommendation options]} questions]
     (list
      (for [c context] [:p.meta c])
      [:p question]
      (when recommendation [:p.meta (str "Recommended: " recommendation)])
      (when (seq options)
        [:ul.drain-list
         (for [o options]
           [:li (:label o) (when (:recommended? o) " (recommended)")
            (when (:summary o) [:span (str " — " (:summary o))])
            (when (:consequence o) [:span.meta (str " — " (:consequence o))])])])))
   [:div.drain-acts (c/link-button {:emphasis :primary :href (ws-href d ws-id)} "Answer")]])

(defn- close-card [d tab {:keys [census]}]
  [:div.drain-need
   [:h3.drain-section-h "Close the drain"]
   [:p (str "The census reads " (:remaining census) " (reading #" (:seq census) ", " (ago (:at census)) ").")]
   [:p.meta "Every instance of the drain's claim is live on main, or exempt."]
   [:div.drain-acts
    (c/button {:emphasis :primary "data-on:click" (drain-act d tab "close")} "Close the drain")]])

(defn- autonomy-card [d tab {:keys [lapsed-from claim]}]
  [:div.drain-need
   [:h3.drain-section-h "Run autonomously again?"]
   [:p (str "You trusted the drain's claim (#" lapsed-from ") to land its slices and close the drain. "
            (if claim
              (str "A new claim (#" claim ") was approved since")
              "Its claim has not been approved since claims came first")
            ", so the drain is supervised until you trust it too.")]
   [:div.drain-acts
    (c/button {:emphasis :primary "data-on:click" (drain-act d tab "mode" "autonomous")}
              "Run autonomously")
    (c/button {"data-on:click" (drain-act d tab "mode" "supervised")} "Stay supervised")]])

(defn- claim-card
  "The drain's waiting claim: its own words and the reason for it, with Approve while the design nido
   holds or one commit on main states it — approving that commit, whose words these are. Otherwise why it
   cannot be approved here, over the change's summary, labelled as such."
  [d tab {n :seq :keys [at summary standing generics commits]}]
  (let [approvable? (contains? #{:held :landed} standing)]
    [:div.drain-need
     [:h3.drain-section-h (str "Claim to approve #" n)]
     (if (seq generics)
       (list (for [{:keys [says held-by]} generics]
               (list [:p [:strong says]] [:p.meta (str "held by " held-by)]))
             [:p summary])
       (list [:p.meta "Summary of the change, not the claim's own words:"] [:p summary]))
     [:p.meta (str "proposed " (ago at))]
     [:p (case standing
           (:held :landed)
           (str "Approving makes it part of the project's design. The coordinator then proposes a recipe, "
                "which comes to you as well; no code changes before you approve that.")
           :several
           (str "You cannot approve this here: main holds " (count commits) " commits that could be this claim, "
                (str/join " and " (map #(subs % 0 12) commits)) ", and nido cannot tell which one is meant. "
                "Name the right one on the command line, with nido drain:claim and :commit.")
           :missing
           (str "You cannot approve this yet: the claim is not on main. It lands there as a commit of its own "
                "(in a project without a canvas, its design has to state it instead), "
                "and then its words and the Approve button appear here.")
           "You cannot approve this yet: nido could not read main, where the claim lands.")]
     [:div.drain-acts
      (when approvable?
        (list (c/button {:emphasis :primary
                         "data-on:click" (drain-act d tab "approve-claim"
                                                    (str n (when (= :landed standing) (str "@" (first commits)))))}
                        "Approve claim")
              " "))
      (c/link-button {:href (ws-href d (:ws-id d))} "Ask for changes")]]))

(defn- next-line
  "The drain's next move in one line, where no decision is listed: whose it is, and why. That nothing
   waits on the person is said only while the move is another's; a closed drain has none, and says so."
  [{:keys [owner why]}]
  [:p.meta (if (= :nobody owner)
             "The drain is closed."
             (list (when (not= :person owner) "Nothing waits on you. ") (state/owner-tag owner) " " why))])

(defn- drain-needs-section [d tab]
  ;; a claim main does not hold yet is owed by nobody here, and shown all the same
  (let [claim (:claim d)
        needs (cond->> (:needs d)
                (and claim (not-any? #(= :claim (:kind %)) (:needs d))) (cons claim))]
    (if (seq needs)
      [:section.drain-section
       [:h2 "Needs you"]
       (for [n needs]
         (case (:kind n)
           :claim      (claim-card d tab n)
           :escalation (escalation-card d n)
           :proposal   (drain-proposal-card d tab n)
           :land       (land-card d tab n)
           :close      (close-card d tab n)
           :autonomy   (autonomy-card d tab n)))]
      [:section.drain-section
       (next-line (:next d))])))

;; ── Overview: progress ─────────────────────────────────────────────────────

(defn- epoch [iso] (try (.toEpochMilli (java.time.Instant/parse iso)) (catch Exception _ nil)))

(defn- burndown [{:keys [readings marks]}]
  (let [rs     (filter #(epoch (:at %)) readings)
        series (for [xs (partition-by :recipe rs)]
                 {:label (str "recipe v" (:recipe (first xs)))
                  :points (mapv (fn [r] [(epoch (:at r)) (:remaining r)]) xs)})
        timed  (filter #(epoch (:at %)) marks)]
    (c/chart {:class "drain-burndown"
              :label "census readings, remaining per recipe version, with exempt instances"
              :series (vec series)
              :marks (mapv (fn [m] {:x (epoch (:at m))
                                    :label (if (= :landing (:kind m))
                                             (str (:ws-id m) " landed")
                                             (str "recipe v" (:seq m) " approved"))})
                           timed)
              :second {:label "exempt instances"
                       :points (mapv (fn [r] [(epoch (:at r)) (:exempt r)]) rs)}})))

(defn- poll-words [{:keys [at outcome]}]
  (when at
    (str "last checked " (ago at) " — "
         (cond (:census outcome)    "a new reading"
               (:unchanged outcome) "unchanged"
               (:skipped outcome)   "nothing to read: the drain's claim is not approved"
               (:failed outcome)    (str "failed (" (name (:failed outcome)) ")"
                                         (when-let [x (:detail outcome)] (str ": " x)))
               :else                "no outcome"))))

(defn- take-words [{:keys [running? started-at outcome at]}]
  (cond
    running? (str "taking the census now — started " (ago started-at))
    outcome  (str "your take " (ago at) ": "
                  (cond (:census outcome)    (str "a new reading, #" (:census outcome))
                        (:unchanged outcome) "unchanged"
                        (:skipped outcome)   "nothing to read: the drain's claim is not approved"
                        :else                (str "failed (" (some-> (:failed outcome) name) ")"
                                                  (when-let [x (:detail outcome)] (str ": " x)))))))

(defn- laws-block
  "The fabric laws the newest census read main's model breaking, or could not decide — for a design
   nido holds, the only law check there is. A reading, never a figure the drain's exit reads."
  [{:keys [laws]}]
  (when-let [{:keys [broken undecided rows]} laws]
    (list
     [:p.meta (str "Main's model breaks " broken " fabric law" (when (not= 1 broken) "s")
                   (when (pos? (or undecided 0)) (str ", and " undecided " could not be decided"))
                   " — a reading the census keeps, not a figure the drain's exit reads.")]
     [:ul.drain-list
      (for [{:keys [structure law key offenders] how :undecided} rows]
        [:li (str structure " — " law (when key (str " [" key "]")) ": "
                  (if how (str "undecided (" (name how) ")") (str offenders " offending")))])])))

(defn- progress-section [{:keys [progress start census poll take] :as d} tab]
  [:section.drain-section
   [:h2 "Progress"]
   (if-not progress
     [:p.meta "No census under the current recipe yet."]
     (list
      [:div.drain-stats
       (c/stat {:value (:remaining progress) :label "remaining"
                :changes [{:delta (:since-previous progress) :label "since the last reading"}
                          {:delta (:since-start progress) :label "since the start"}]})
       (c/stat {:value (:drained progress) :label "drained" :good :up})
       (c/stat {:value (:in-flight progress) :label "in flight"})
       (c/stat {:value (:untouched progress) :label "untouched"})
       (c/stat {:value (exempt-words (:exempt progress)) :label "exempt"})]
      (when (:rose? progress)
        [:p.meta.meta-failed (str "The count rose " (:since-previous progress)
                                  " since the reading before, under the same recipe.")])
      [:p.meta (str "Measured from reading #" (:seq start) ", " (:remaining start) " remaining, taken "
                    (ago (:at start)) ". Reads " (:remaining census) " since " (ago (:at census)) ".")]
      (laws-block census)))
   [:p.meta (or (poll-words poll) "the source has not polled this drain yet")]
   [:div.drain-acts
    (c/button {"data-on:click" (drain-act d tab "census")
               "data-attr:disabled" (str (boolean (:running? take)))}
              "Take census now")
    (when take [:span.meta (str " " (take-words take))])]
   (when (seq (:readings d)) (burndown d))])

;; ── Overview: the slices board ─────────────────────────────────────────────

(def ^:private board-columns
  [:building :in-review :ready-to-clear :awaiting-land :landing :landed :closed])

(defn- override-menu
  "Land on a slice not cleared that slice-unlandable admits: an override inside a menu, behind a
   confirm naming the coordinator's clearance as the check not passed."
  [d tab ws-id]
  (let [m (sig "drMenu" ws-id) k (sig "drConfirm" ws-id)]
    [:div.drain-override
     (c/quiet-button {"data-on:click" (str "$" m " = !$" m) "data-attr:aria-pressed" (str "$" m)} "More ▾")
     [:div {"data-show" (str "$" m " && !$" k)}
      (c/quiet-button {"data-on:click" (str "$" k " = true")} "Land without the coordinator's clearance…")]
     [:div.drain-confirm {"data-show" (str "$" k)}
      [:p (str "The coordinator's clearance has not passed for " ws-id ". Land it anyway, as your override?")]
      (c/button {:emphasis :danger "data-on:click" (str "$" k " = false; $" m " = false; "
                                                        (drain-act d tab "land" ws-id))}
                "Land anyway")
      " "
      (c/button {"data-on:click" (str "$" k " = false")} "Cancel")]]))

(defn- land-control
  "What the board offers on slice `s` for its landing: nothing once it is landed, closed or
   landing; the reason slice-unlandable refuses it; nothing while the pipeline places it elsewhere
   than the person's to land (:lands); else Land — primary when cleared, the override
   menu otherwise — with the checks land! makes beside it."
  [d tab {:keys [ws-id column unlandable lands cleared? checks]}]
  (cond
    (#{:landed :closed :landing} column) nil
    unlandable                           [:span.meta (:message unlandable)]
    (not= :person lands)                 nil
    :else
    (list (checks-block checks)
          (if cleared?
            (c/button {:emphasis :primary "data-on:click" (drain-act d tab "land" ws-id)} "Land")
            (override-menu d tab ws-id)))))

(defn- slices-board [d tab]
  (let [by (group-by :column (:slices d))
        planned (filter #(= :open (:state %)) (:plans d))]
    [:section.drain-section
     [:h2 "Slices"]
     (if (and (empty? (:slices d)) (empty? planned))
       [:p.meta "No slice planned or started yet."]
       [:table.drain-board
        [:thead [:tr [:th "slice"] [:th "column"] [:th "batch"] [:th "doing"] [:th "PR"] [:th ""]]]
        [:tbody
         (for [p planned]
           [:tr [:td.mono (str "plan #" (:seq p))] [:td [:span.meta "planned"]]
            [:td (str/join ", " (:instances p))]
            [:td (when (= (:seq p) (get-in d [:next-start :seq])) [:span.meta "nido starts it next"])]
            [:td] [:td]])
         (for [col board-columns, s (get by col)]
           [:tr
            [:td.mono [:a {:href (ws-href d (:ws-id s))} (:ws-id s)]
             [:div.meta (str "plan #" (:plan s) (when (pos? (:misfits s)) (str " · " (:misfits s) " open misfit"
                                                                              (when (< 1 (:misfits s)) "s"))))]]
            [:td (state/slice-state-tag (:column s) (:waits s))]
            [:td (str/join ", " (:instances s))]
            [:td (slice-doing (:doing s))]
            [:td (when-not (#{:closed} (:column s)) (pr-line (:pr s)))]
            [:td (land-control d tab s)]])]])]))

(defn- misfits-and-residue [{:keys [misfits residue]}]
  (when (or (seq misfits) (seq residue))
    [:section.drain-section
     [:h2 "Misfits and residue"]
     [:table.drain-mr
      [:thead [:tr [:th "instance"] [:th "slice"] [:th "what"] [:th "note"] [:th "answer or move"] [:th "open"]]]
      [:tbody
       (for [m misfits]
         [:tr [:td.mono (or (:instance m) (:site m))] [:td.mono (:slice m)] [:td "misfit"] [:td (:note m)]
          [:td (if-let [a (:answer m)]
                 (str (name (:as a)) (when-let [x (or (:design a) (:rebuttal a) (:move a) (:asks a) (:site a) (:proposal a))]
                                       (str " — " x)))
                 "not yet answered")]
          [:td (if (:answer m) "no" "yes")]])
       (for [r residue]
         [:tr [:td.mono (:instance r)] [:td ""] [:td "residue"] [:td ""]
          [:td (moved-words (:moved r) true)]
          [:td "yes — due, in no started batch"]])]]]))

(defn- overview-tab [d tab]
  (list (drain-needs-section d tab) (progress-section d tab) (slices-board d tab) (misfits-and-residue d)))

;; ── Coverage ───────────────────────────────────────────────────────────────

(def ^:private instance-statuses [:unbatched :planned :in-slice :live :exempt])

(defn- instance-visible
  "The expression an instance of `status` named `id` is shown under: the status filter and the text."
  [status id]
  (str "($drFilter === '' || $drFilter === '" (name status) "') && "
       "($drText === '' || " (js-str (str/lower-case id)) ".includes($drText.toLowerCase()))"))

(defn- instance-detail [d {:keys [instance status why by element moved]}]
  [:div.drain-site-detail {"data-show" (str "$drSel === " (js-str instance))}
   [:h3.drain-section-h instance " " (state/site-state-tag status)]
   (when element [:p.meta (str "element " element)])
   (when why [:p (str "Exempt: " why)])
   (when moved [:p (moved-words moved (not (#{:live :exempt} status)))])
   (when (seq (:plans by)) [:p "Batches naming it: " (str/join ", " (map #(str "plan #" %) (:plans by)))])
   (when (seq (:slices by))
     [:p "Slices holding it: " (interpose ", " (for [s (:slices by)] [:a.mono {:href (ws-href d s)} s]))])])

(defn- coverage-tab
  "Instances by generic. A generic shows while any of its instances passes the filters, and opens
   while a filter is set, so a filter shows the instances it matches without a click per generic."
  [d]
  (let [{:keys [tally instances]} d
        groups (sort-by key (group-by :generic instances))]
    [:section.drain-section
     [:h2 "Coverage"]
     [:p.drain-tally
      (for [st instance-statuses]
        (list (state/site-state-tag st) " " (str (get tally st 0)) "  "))
      [:span.meta (str " · " (:total tally) " instances")]]
     [:div.drain-filters
      (c/labelled "Status" (c/select {"data-bind" "drFilter"}
                                     (cons ["" "every status"] (for [st instance-statuses] [(name st) (name st)]))))
      (c/labelled "Instance" (c/text-input {"data-bind" "drText" :placeholder "filter by name"}))]
     (if (empty? instances)
       [:p.meta "No instance known yet: no reading or batch names one."]
       [:div.drain-areas
        (for [[g xs] groups
              :let [f (sig "drArea" g) counts (frequencies (map :status xs))]]
          [:div.drain-area {"data-show" (str/join " || " (for [{:keys [instance status]} xs]
                                                           (str "(" (instance-visible status instance) ")")))}
           (c/quiet-button {"data-on:click" (str "$" f " = !$" f) "data-attr:aria-pressed" (str "$" f)}
                           [:span.mono g] " "
                           (for [st instance-statuses :when (counts st)]
                             (list (state/site-state-tag st) " " (str (counts st)) " ")))
           [:ul.drain-sites {"data-show" (str "$" f " || $drFilter !== '' || $drText !== ''")}
            (for [{:keys [instance status] :as x} (sort-by :instance xs)]
              [:li {"data-show" (instance-visible status instance)}
               (c/quiet-button {"data-on:click" (str "$drSel = " (js-str instance))} [:span.mono instance])
               " " (state/site-state-tag status)
               (when (= :exempt status) [:span.meta (str " — " (:why x))])])]])])
     (for [x instances] (instance-detail d x))]))

;; ── Recipe ─────────────────────────────────────────────────────────────────

(defn- recipe-document [{:keys [recipe version]}]
  (if-not recipe
    [:p.meta "No recipe is approved yet."]
    [:div.drain-recipe
     [:h3.drain-section-h (str "Recipe v" version)]
     [:div.meta "Steps"]
     [:ol (for [s (:steps recipe)] [:li s])]
     [:div.meta "Ready gates"]
     [:ul.drain-gates (for [g (:ready-gates recipe)] [:li (str "☐ " g)])]
     [:div.meta "Standing orders"]
     (if (seq (:standing-orders recipe))
       [:ul.drain-list (for [o (:standing-orders recipe)] [:li o])]
       [:p.meta "none"])
     (c/quiet-button {"data-on:click" "$drCounter = !$drCounter" "data-attr:aria-pressed" "$drCounter"}
                     "Census counter")
     [:pre.drain-counter {"data-show" "$drCounter"} (get-in recipe [:counter :command])]]))

(defn- recipe-tab [d tab]
  (let [{pending :pending rejected :rejected over :passed-over} (group-by :standing (:proposals d))]
    [:section.drain-section
     [:h2 "Recipe"]
     (recipe-document d)
     (when (seq pending)
       (list [:h3 "Pending"]
             (for [n (filter #(= :proposal (:kind %)) (:needs d))] (drain-proposal-card d tab n))))
     [:h3 "Versions"]
     (if (empty? (:recipes d))
       [:p.meta "none yet"]
       (for [r (reverse (:recipes d))]
         [:div.drain-version
          [:p [:strong (str "v" (:seq r))] (str " — approved " (ago (:at r)) " from proposal #" (:proposal r))]
          [:p (:reason r)]
          (diff-block (:diff r))]))
     (when (seq rejected)
       (list [:h3 "Rejected"]
             (for [p rejected]
               [:p (str "#" (:seq p) " — " (:reason p)) [:div.meta (str "rejected: " (:rejection p))]])))
     (when (seq over)
       (list [:h3 "Passed over"]
             (for [p over] [:p.meta (str "#" (:seq p) " — " (:reason p))])))]))

;; ── Activity ───────────────────────────────────────────────────────────────

(defn- by-words
  "Who wrote a ledger entry: a Writer in report's words, or the name of the role that stamped it."
  [by]
  (if (map? by) (report/writer->text by) (some-> by name)))

(defn- activity-tab [{:keys [entries]}]
  [:section.drain-section
   [:h2 "Activity"]
   [:table.drain-activity
    [:thead [:tr [:th "#"] [:th "when"] [:th "by"] [:th "what"] [:th ""]]]
    [:tbody
     (for [{n :seq :keys [at by kind summary]} entries]
       [:tr [:td.mono (str n)] [:td (ago at) [:div.meta at]] [:td (by-words by)]
        [:td (str/replace (name kind) "-" " ")] [:td summary]])]]])

;; ── the page ───────────────────────────────────────────────────────────────

(defn- tab-of [tab] (if (some #(= tab (first %)) drain-tabs) tab :overview))

(defn ^{:malli/schema [:=> [:cat :map :keyword fn? [:maybe :string]] :any]}
  tab
  "One tab of one drain's page: its header (on every tab), then Overview (needs you, progress,
   the slices board, misfits and residue), Coverage (sites by area), Recipe (the recipe as a
   document, its versions and proposals) or Activity (its ledger in time order) — an unknown tab
   is Overview — and `notice`, what an act was refused for.
   Every act it renders posts to the router's `:drain-act` for this drain and tab, and every
   link is the router's `:drain-page` or `:workstream`. Its folds, filter, selection, confirms
   and typed reasons are page signals `signals` declares, which the page seeds outside the element
   the poll patches."
  [drain tab router notice]
  (let [tab   (tab-of tab)
        drain (routed drain router)]
    (list
     (drain-header drain tab)
     (when notice [:p.meta.meta-failed notice])
     (case tab
       :overview (overview-tab drain tab)
       :coverage (coverage-tab drain)
       :recipe   (recipe-tab drain tab)
       :activity (activity-tab drain)))))

(defn ^{:malli/schema [:=> [:cat :map] :string]}
  signals
  "The page signals the fragment's folds, filter, selection, confirms and typed reasons live in,
   as a JSON object: declared on the chrome outside the polled fragment, and sent beside every
   fragment the poll or an act answers, each time seeded only when missing — so a control a later
   poll brings has its signal, and no fold, confirm or typed reason is overwritten."
  [d]
  (let [kv (fn [k v] (str "\"" k "\": " v))]
    (str "{"
         (str/join ", "
                   (concat [(kv "drFilter" "\"\"") (kv "drText" "\"\"") (kv "drSel" "\"\"") (kv "drCounter" "false")]
                           (for [g (distinct (map :generic (:instances d)))] (kv (sig "drArea" g) "false"))
                           (for [p (:proposals d) :when (= :pending (:standing p))
                                 x [(kv (sig "drDiff" (:seq p)) "false") (kv (forms/bound (forms/form :drain-reject (:seq p)) :reason) "\"\"")]]
                             x)
                           (for [s (:slices d)
                                 x [(kv (sig "drMenu" (:ws-id s)) "false") (kv (sig "drConfirm" (:ws-id s)) "false")]]
                             x)))
         "}")))

