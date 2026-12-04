;; test/nido/review/loop_test.clj
(ns nido.review.loop-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is]]
   [nido.coordinator.agent]
   [nido.coordinator.record.activity]
   [nido.coordinator.record.records :as records]
   [nido.review.launch :as launch]
   [nido.review.loop :as rloop]))

(defn- stage [name f] {:name name :run f})

(defn- capturing []
  (let [events (atom [])]
    [events (fn [e] (swap! events conj e))]))

(defn- run-loop
  "`rloop/run-loop` told its findings apart by the whole finding, which is what
   these pipelines' findings are: each is one value, repeated or not. A test
   about identity passes its own :finding-key, which wins."
  [config]
  (rloop/run-loop (merge {:finding-key identity} config)))

(deftest stops-when-warden-says-stop
  (let [calls (atom [])
        [_ emit] (capturing)
        pipe [(stage :review (fn [c] (swap! calls conj :review)
                               (assoc c :findings [{:title "x"}])))
              (stage :warden  (fn [c] (swap! calls conj :warden)
                               (assoc c :control :stop)))
              (stage :fix    (fn [c] (swap! calls conj :fix) c))]
        out (run-loop {:run-id "r1" :max-iters 5 :pipeline pipe :emit emit})]
    (is (= :converged (:status out)))
    (is (not (some #{:fix} @calls)))))

(deftest escalate-is-terminal
  (let [[_ emit] (capturing)
        pipe [(stage :review (fn [c] (assoc c :findings [{:title "x"}])))
              (stage :warden  (fn [c] (assoc c :control :escalate
                                            :warden {:reason "redesign"})))
              (stage :fix    (fn [c] c))]
        out (run-loop {:run-id "r1" :max-iters 5 :pipeline pipe :emit emit})]
    (is (= :escalated (:status out)))))

(deftest caps-at-max-iters
  (let [[_ emit] (capturing)
        pipe [(stage :review (fn [c] (assoc c :findings [{:title (str (:iter c))}])))
              (stage :warden  (fn [c] (assoc c :control :continue :warden {:fix-findings nil})))
              (stage :fix    (fn [c] (update c :history (fnil conj []) {:iter (:iter c)})))]
        out (run-loop {:run-id "r1" :max-iters 3 :pipeline pipe :emit emit})]
    (is (= :max-iters (:status out)))
    (is (= 3 (count (:history out))))))

(deftest a-cap-reached-owing-a-repair-on-a-spent-subject-ends-unfixable
  ;; Seven capped runs on one workstream each ended :max-iters on a claim refuted for the fourth,
  ;; seventh, eleventh time, and each was amended by hand and run again. :max-iters reads as "your
  ;; bound came back"; what a reader needs is that this subject is not going to be reworded true.
  (let [pipe  [(stage :judge (fn [c] (assoc c :findings [{:title "x"}] :spent-ids ["writers-order"])))
               (stage :amend (fn [c] c))]
        out   (run-loop {:run-id "r1" :max-iters 1 :pipeline pipe :judged-after :judge
                         :spent :spent-ids})
        plain (run-loop {:run-id "r1" :max-iters 1 :pipeline pipe :judged-after :judge})]
    (is (= :unfixable (:status out)) "a cap over a spent subject must not read as an ordinary cap")
    (is (= ["writers-order"] (:unfixable out)) "the run names what it gave up on")
    (is (= :max-iters (:status plain)) "a pipeline that reads nothing as spent keeps the cap's status")))

(deftest uncapped-when-max-iters-absent
  ;; No :max-iters => no iteration ceiling at all. Each round yields a fresh
  ;; finding, so `no-progress?` never fires and the run only ends when the
  ;; pipeline itself says stop — well past the 5 rounds that used to be the
  ;; hardcoded default.
  (let [[_ emit] (capturing)
        pipe [(stage :review (fn [c] (assoc c :findings [{:title (str (:iter c))}])))
              (stage :warden (fn [c] (cond-> (assoc c :warden {:fix-findings nil})
                                        (>= (:iter c) 9) (assoc :control :stop)
                                        (< (:iter c) 9)  (assoc :control :continue))))
              (stage :fix (fn [c] (update c :history (fnil conj []) {:iter (:iter c)})))]
        out (run-loop {:run-id "r1" :pipeline pipe :emit emit})]
    (is (= :converged (:status out)))
    (is (= 9 (:iter out)))))

(deftest stops-on-no-progress
  (let [[_ emit] (capturing)
        pipe [(stage :review (fn [c] (assoc c :findings [{:title "same"}])))
              (stage :warden  (fn [c] (assoc c :control :continue :warden {:fix-findings nil})))
              (stage :fix    (fn [c] (update c :history (fnil conj []) {:iter (:iter c)})))]
        out (run-loop {:run-id "r1" :max-iters 10 :pipeline pipe :emit emit})]
    (is (= :no-progress (:status out)))))

(deftest review-clean-terminates
  (let [[_ emit] (capturing)
        pipe [(stage :review (fn [c] (assoc c :findings [] :control :stop :status :clean)))
              (stage :warden  (fn [c] c))
              (stage :fix    (fn [c] c))]
        out (run-loop {:run-id "r1" :max-iters 5 :pipeline pipe :emit emit})]
    (is (= :clean (:status out)))))

(deftest review-failed-is-terminal
  (let [[_ emit] (capturing)
        pipe [(stage :review (fn [_] (throw (ex-info "codex review failed" {:reason :review-failed}))))
              (stage :warden (fn [c] c))
              (stage :fix (fn [c] c))]
        out (run-loop {:run-id "r1" :max-iters 3 :pipeline pipe :emit emit})]
    (is (= :review-failed (:status out)))))

(deftest an-unavailable-reviewer-is-its-own-terminal-and-keeps-what-it-was-told
  ;; A quota exhaustion is not the review failing; it is the review never
  ;; happening, and the two ask opposite things of a reader. The classification
  ;; rides across opaque — the engine transports what stopped the run without
  ;; reading it, which is what keeps it shared with pipelines that have no
  ;; reviewer at all.
  (let [[_ emit] (capturing)
        u    {:signal :usage-limit :message "You've hit your usage limit."
              :retry-at "Sep 7th, 2026 9:42 AM"}
        pipe [(stage :review (fn [_] (throw (ex-info (:message u)
                                                     {:reason :reviewer-unavailable
                                                      :unavailable u}))))]
        out  (run-loop {:run-id "r1" :max-iters 3 :pipeline pipe :emit emit})]
    (is (= :reviewer-unavailable (:status out)))
    (is (= u (:unavailable out))
        "the sentence and the reset hour reach the ledger from here — the run
         dir they were read out of is routinely gone by the time anyone looks")
    (is (= (:message u) (:error out)))))

(deftest emit-narrates-the-lifecycle
  (let [[events emit] (capturing)
        pipe [(stage :review (fn [c] (assoc c :findings [{:title "x"}])))
              (stage :warden  (fn [c] (assoc c :control :stop :warden {:decision :stop})))
              (stage :fix    (fn [c] c))]
        _ (run-loop {:run-id "r1" :max-iters 5 :pipeline pipe :emit emit
                           :cwd "/w" :base "main"})
        kinds (map :event @events)]
    (is (= :run-started (first kinds)))
    (is (= :run-finalized (last kinds)))
    (is (= [:phase-started :phase-finished]
           (->> @events (filter #(= :review (:phase %))) (map :event))))
    ;; fix never runs on :stop, so no fix phase events
    (is (not-any? #(= :fix (:phase %)) @events))))

(deftest emit-narrates-phase-error
  (let [[events emit] (capturing)
        pipe [(stage :review (fn [_] (throw (ex-info "boom" {:reason :review-failed}))))]
        _ (run-loop {:run-id "r1" :max-iters 2 :pipeline pipe :emit emit
                           :cwd "/w" :base "main"})]
    (is (some #(= :phase-errored (:event %)) @events))
    (is (= :review-failed (:status (last (filter #(= :run-finalized (:event %)) @events)))))))

;; ── A round that throws ────────────────────────────────────────────────────

(defn- ruled-round
  "A review and a warden that both ran: two findings, one ruled fix, and a
   standing note — everything a round has before its fix stage starts."
  []
  [(stage :review (fn [c] (assoc c :findings [{:handle "h1" :title "a"}
                                               {:handle "h2" :title "b"}])))
   (stage :warden (fn [c] (-> c
                              (update :findings #(mapv (fn [f] (assoc f :disposition :fix)) %))
                              (assoc :control :continue
                                     :warden {:decision :continue
                                              :standing [{:what "outside the change"}]}))))])

(deftest a-round-that-throws-ends-on-the-round-it-was-in
  ;; review-1e4b6342: the fix stage threw after three fixers had each reported
  ;; success, and the run was finalized on the round as it stood before its
  ;; review — no findings, no rulings, no standing, no repairs. Everything the
  ;; report, the ledger entry and the analysis then published was read off that.
  (let [[events emit] (capturing)
        left {:fixes [{:layer "lower" :commit "c1" :handed ["h1"]}]
              :unattempted [{:layer "upper" :handed ["h2"]}]}
        pipe (conj (ruled-round)
                   (stage :fix (fn [c]
                                 (throw (ex-info "could not return the working copy to the top"
                                                 {:reason :stack-unmovable
                                                  :ctx (merge c left)})))))
        out  (run-loop {:run-id "r1" :pipeline pipe :emit emit
                        :terminal-reasons #{:stack-unmovable}})]
    (is (= :stack-unmovable (:status out))
        "a status of its own: the review this round ran is not one that failed")
    (is (= ["h1" "h2"] (mapv :handle (:findings out)))
        "the round's findings, with the rulings the warden put on them")
    (is (= [{:what "outside the change"}] (get-in out [:warden :standing]))
        "and the warden's standing note, which no other channel carries")
    (is (= (:fixes left) (:fixes out)) "what the stage landed before it threw")
    (is (= (:unattempted left) (:unattempted out)) "and what it never reached")
    (is (= "could not return the working copy to the top" (:error out)))
    (let [errored (first (filter #(= :phase-errored (:event %)) @events))]
      (is (= (:fixes left) (get-in errored [:ctx :fixes]))
          "the phase event carries the stage's own account, so the report's fix
           phase says what it did as well as that it failed"))))

(deftest an-errored-phase-carries-what-the-refusing-command-said
  ;; A round-2 merge-base failure kept only the stage's message, `cwd is not a
  ;; reviewable workspace`; jj's own stderr, which said the copy was stale, was
  ;; on the ex-data and reached nothing the run dir keeps.
  (let [[events emit] (capturing)
        err  "Error: The working copy is stale (not updated since operation 77aa00)."
        pipe [(stage :review (fn [_] (throw (ex-info "jj could not resolve a merge base"
                                                     {:reason :review-failed :exit 1 :base "main"
                                                      :err err :cwd "/w"}))))]
        out  (run-loop {:run-id "r1" :pipeline pipe :emit emit})]
    (is (= :review-failed (:status out)))
    (is (= {:exit 1 :err err :base "main"}
           (:failure (first (filter #(= :phase-errored (:event %)) @events))))
        "the command's exit, its stderr and the base it was asked about — not the rest of the ex-data")))

(deftest a-stage-with-no-account-of-its-own-ends-on-what-it-was-handed
  ;; The stages before it ran and what they did is the round's; a throw that
  ;; carries nothing must not take that with it.
  (let [[events emit] (capturing)
        pipe (conj (ruled-round)
                   (stage :fix (fn [_] (throw (ex-info "refused" {:reason :stack-unmovable})))))
        out  (run-loop {:run-id "r1" :pipeline pipe :emit emit
                        :terminal-reasons #{:stack-unmovable}})]
    (is (= :stack-unmovable (:status out)))
    (is (= [:fix :fix] (mapv :disposition (:findings out)))
        "the warden's rulings survive a fix stage that said nothing")
    (is (not (contains? (first (filter #(= :phase-errored (:event %)) @events)) :ctx))
        "and the phase event carries no ctx: what the stage was HANDED is not an
         account of what it did, and folded as one it would overwrite the rows
         the phase already holds")))

(deftest a-throw-no-stage-classified-still-crashes-the-loop
  ;; Only a `:reason` the engine knows ends a run. Anything else is a defect,
  ;; and finalizing on it would publish a verdict nobody reached.
  (let [pipe (conj (ruled-round)
                   (stage :fix (fn [c] (throw (ex-info "bug" {:reason :something-else
                                                               :ctx c})))))]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"bug"
                          (run-loop {:run-id "r1" :pipeline pipe})))))

;; ── The injected finding identity ──────────────────────────────────────────

(deftest injected-finding-key-detects-a-stall-the-default-cannot
  ;; Record findings carry no :file, :line-start or :title, so every one of them
  ;; keys to [nil nil nil] under the default — which makes the SAME finding and a
  ;; DIFFERENT one indistinguishable. This is the case the seam exists for: two
  ;; distinct findings must not read as a stall, and the same one must.
  (let [[_ emit] (capturing)
        findings [{:cites ["a"] :claim "one"}]
        pipe [(stage :judge (fn [c] (assoc c :findings findings)))
              (stage :amend (fn [c] (assoc c :control :continue)))]
        out (run-loop {:run-id "r1" :max-iters 10 :pipeline pipe :emit emit
                             :finding-key (juxt :cites :claim)})]
    (is (= :no-progress (:status out))
        "the same record finding twice is a stall")))

(deftest injected-finding-key-lets-a-changing-record-round-continue
  (let [[_ emit] (capturing)
        pipe [(stage :judge (fn [c] (assoc c :findings [{:cites ["a"]
                                                         :claim (str "round " (:iter c))}])))
              (stage :amend (fn [c] (assoc c :control :continue)))]
        out (run-loop {:run-id "r1" :max-iters 4 :pipeline pipe :emit emit
                             :finding-key (juxt :cites :claim)})]
    (is (= :max-iters (:status out))
        "a different finding each round is progress, so only the cap ends it")))

(deftest a-stop-holding-an-open-finding-is-not-a-convergence
  ;; The status a run ends on is what a reader trusts. A run that stops with
  ;; something nobody acted on must not be able to report what a run that
  ;; finished everything reports.
  (let [[_ emit] (capturing)
        pipe [(stage :review (fn [c] (assoc c :findings [{:title "x" :done? false}])))
              (stage :warden (fn [c] (assoc c :control :stop)))]
        out (run-loop {:run-id "r1" :max-iters 5 :pipeline pipe :emit emit
                             :owed #(remove :done? (:findings %))})]
    (is (= :unresolved (:status out)))))

(deftest a-stop-holding-nothing-open-still-converges
  (let [[_ emit] (capturing)
        pipe [(stage :review (fn [c] (assoc c :findings [{:title "x" :done? true}])))
              (stage :warden (fn [c] (assoc c :control :stop)))]
        out (run-loop {:run-id "r1" :max-iters 5 :pipeline pipe :emit emit
                             :owed #(remove :done? (:findings %))})]
    (is (= :converged (:status out)))))

(deftest a-pipeline-that-does-not-answer-open-keeps-converging
  ;; The record loops have no notion of an unactioned finding, so the default
  ;; reading must leave them exactly as they were.
  (let [[_ emit] (capturing)
        pipe [(stage :review (fn [c] (assoc c :findings [{:title "x"}])))
              (stage :warden (fn [c] (assoc c :control :stop)))]
        out (run-loop {:run-id "r1" :max-iters 5 :pipeline pipe :emit emit})]
    (is (= :converged (:status out)))))

;; ── A finding nothing can fix ───────────────────────────────────────────────

(deftest a-finding-raised-three-rounds-running-ends-the-run
  ;; Watched live: a baseline got to two findings, resolved one each round and
  ;; re-raised the other under the same key. The SET differed every round, so
  ;; no-progress? never fired, while the one finding that mattered went round
  ;; and round.
  (let [[_ emit] (capturing)
        stuck {:id "cannot-fix"}
        pipe [(stage :judge (fn [c] (assoc c :findings [stuck {:id (str "fresh-" (:iter c))}])))
              (stage :amend (fn [c] (update c :history (fnil conj [])
                                            {:iter (:iter c) :findings (:findings c)})))]
        out (run-loop {:run-id "r" :pipeline pipe :emit emit :finding-key :id})]
    (is (= :unfixable (:status out)))
    (is (= ["cannot-fix"] (:unfixable out))
        "and it names the finding, not the round")))

(deftest a-quiet-round-neither-breaks-nor-extends-a-run-of-attempts
  ;; A record round that read again what the round before read once enters the history as :quiet,
  ;; so the decision's account can name it. It repaired nothing, so it is no attempt either way:
  ;; counted, the stuck finding between two quiet rounds would never be called unfixable.
  (let [[_ emit] (capturing)
        stuck {:id "cannot-fix"}
        pipe [(stage :judge (fn [c] (if (even? (:iter c))
                                      (-> (assoc c :findings [] :control :next-round)
                                          (update :history (fnil conj [])
                                                  {:iter (:iter c) :findings [] :quiet true}))
                                      (assoc c :findings [stuck {:id (str "fresh-" (:iter c))}]))))
              (stage :amend (fn [c] (update c :history (fnil conj [])
                                            {:iter (:iter c) :findings (:findings c)})))]
        out (run-loop {:run-id "r" :pipeline pipe :emit emit :finding-key :id :max-iters 12})]
    (is (= :unfixable (:status out)))
    (is (= 7 (:iter out)) "the fourth round that raised it, with three quiet rounds between")))

(deftest a-run-that-keeps-resolving-findings-is-not-called-unfixable
  (let [[_ emit] (capturing)
        pipe [(stage :judge (fn [c] (assoc c :findings [{:id (str "new-" (:iter c))}])))
              (stage :amend (fn [c] (cond-> (update c :history (fnil conj [])
                                                    {:iter (:iter c) :findings (:findings c)})
                                      (>= (:iter c) 6) (assoc :control :stop))))]
        out (run-loop {:run-id "r" :pipeline pipe :emit emit :finding-key :id})]
    (is (= :converged (:status out)) "every finding was different, so nothing is stuck")))

(deftest two-rounds-of-the-same-finding-is-not-yet-unfixable
  ;; One re-raise is an amendment that missed; three is a wall. Ending on the
  ;; first repeat would stop loops that were about to succeed.
  (let [[_ emit] (capturing)
        pipe [(stage :judge (fn [c] (assoc c :findings [{:id "same"} {:id (str "x" (:iter c))}])))
              (stage :amend (fn [c] (cond-> (update c :history (fnil conj [])
                                                    {:iter (:iter c) :findings (:findings c)})
                                      (>= (:iter c) 2) (assoc :control :stop))))]
        out (run-loop {:run-id "r" :pipeline pipe :emit emit :finding-key :id})]
    (is (= :converged (:status out)))))

(deftest a-finding-in-two-rounds-does-not-end-the-run
  ;; The off-by-one this pins: the amend stage appends THIS round to history
  ;; before the check runs, so counting the current round as one of its own prior
  ;; appearances made three out of two — and a live run that had resolved
  ;; everything it could in two rounds ended a round early declaring the rest
  ;; unfixable.
  (let [[_ emit] (capturing)
        rounds (atom 0)
        pipe [(stage :judge (fn [c] (assoc c :findings [{:id "same"}])))
              (stage :amend (fn [c] (swap! rounds inc)
                              (cond-> (update c :history (fnil conj [])
                                              {:iter (:iter c) :findings (:findings c)})
                                (>= (:iter c) 2) (assoc :control :stop))))]
        out (run-loop {:run-id "r" :pipeline pipe :emit emit :finding-key :id})]
    (is (= :converged (:status out)) "two rounds of the same finding is not a wall")
    (is (= 2 @rounds))))

(deftest the-same-finding-is-named-once-however-often-it-was-raised
  (let [[_ emit] (capturing)
        pipe [(stage :judge (fn [c] (assoc c :findings [{:id "stuck"} {:id "stuck"}
                                                        {:id (str "fresh-" (:iter c))}])))
              (stage :amend (fn [c] (update c :history (fnil conj [])
                                            {:iter (:iter c) :findings (:findings c)})))]
        out (run-loop {:run-id "r" :pipeline pipe :emit emit :finding-key :id})]
    (is (= :unfixable (:status out)))
    (is (= ["stuck"] (:unfixable out)) "one entry, not one per raising")))

(deftest a-stuck-finding-is-named-rather-than-the-round-being-called-stalled
  ;; Both are true when a run ends holding the same findings, and only one says
  ;; which. Watched: a baseline converged 8 → 1 → 1 with eleven of twelve items
  ;; confirmed, and reported :no-progress — sending a reader to look at
  ;; everything when the answer was a single claim.
  (let [[_ emit] (capturing)
        pipe [(stage :judge (fn [c] (assoc c :findings [{:id "immovable"}])))
              (stage :amend (fn [c] (update c :history (fnil conj [])
                                            {:iter (:iter c) :findings (:findings c)})))]
        out (run-loop {:run-id "r" :pipeline pipe :emit emit :finding-key :id})]
    (is (= :no-progress (:status out))
        "an identical set trips the stall check at round two, before three rounds pass")
    (is (= ["immovable"] (:unfixable out))
        "and it is named — a run that stops holding findings says which")))

(deftest a-round-hands-the-next-one-what-it-put-in-carry
  ;; The record pipelines' whole "repair the record you were pointed at" rule
  ;; rides on this: without it every judge falls back to re-reading the ledger.
  (let [seen (atom [])
        pipe [(stage :judge (fn [c]
                              (swap! seen conj (:under-repair (:carry c)))
                              (assoc c :findings [{:title (str "f" (:iter c))}])))
              (stage :amend (fn [c]
                              (assoc-in c [:carry :under-repair]
                                        (str "record-" (:iter c)))))]
        out (run-loop {:run-id "carry" :max-iters 3 :pipeline pipe
                             :finding-key :title})]
    (is (= [nil "record-1" "record-2"] @seen))
    ;; and it is still there for whoever reads the terminal ctx
    (is (= "record-3" (:under-repair (:carry out))))))

(deftest carry-survives-onto-a-ctx-that-stopped-in-the-first-stage
  ;; The success path of a nested baseline loop is exactly this shape: the judge
  ;; declares the record sufficient and the amend stage never runs, so a caller
  ;; reading the corrected record off the result reads it from an earlier round.
  (let [pipe [(stage :judge (fn [c]
                              (if (= 2 (:iter c))
                                (assoc c :control :stop)
                                (assoc c :findings [{:title "x"}]))))
              (stage :amend (fn [c]
                              (assoc-in c [:carry :under-repair]
                                        (str "record-" (:iter c)))))]
        out (run-loop {:run-id "carry2" :max-iters 4 :pipeline pipe
                             :finding-key :title})]
    (is (= :converged (:status out)))
    (is (= "record-1" (:under-repair (:carry out))))))

;; ── Ending on a judgement ───────────────────────────────────────────────────

(defn- judged-run
  "A record-shaped pipeline: a judge reporting whatever `stuck?` says for the
   round PLUS a finding unique to that round, and an amend that appends to
   history the way the real one does.

   The per-round finding is what makes this the case `unfixable` exists for: a
   set that repeats trips `no-progress?` at round two and the per-finding check
   never gets to run. Returns [result judge-calls amend-calls]."
  [stuck? & {:as extra}]
  (let [judges (atom 0) amends (atom 0)
        pipe [(stage :judge (fn [c]
                              (swap! judges inc)
                              (assoc c :findings
                                     (cond-> [{:title (str "round-" (:iter c))}]
                                       (stuck? (:iter c)) (conj {:title "x"})))))
              (stage :amend (fn [c]
                              (swap! amends inc)
                              (update c :history (fnil conj [])
                                      {:iter (:iter c) :findings (:findings c)
                                       :amended? true})))]
        out (run-loop (merge {:run-id "j" :max-iters 12 :pipeline pipe
                                    :judged-after :judge :finding-key :title}
                                   extra))]
    [out @judges @amends]))

(deftest a-finding-is-given-three-repairs-and-every-one-is-judged
  ;; It was two, and the third — untested — was reported as having failed.
  ;; Twice in one day that third attempt was the one that worked.
  (let [[out judges amends] (judged-run (constantly true))]
    (is (= :unfixable (:status out)))
    (is (= ["x"] (:unfixable out)))
    (is (= 4 judges) "raised in four rounds")
    (is (= 3 amends) "and every repair between them was judged by the next round")))

(deftest a-run-that-ends-on-a-judgement-does-not-repair-what-it-is-about-to-report
  ;; The amend that would answer the final judgement never runs: its result
  ;; would be reported as a failure without anything having tested it.
  (let [[_ judges amends] (judged-run (constantly true))]
    (is (= (dec judges) amends))))

(deftest a-third-repair-that-works-is-not-called-unfixable
  ;; The exact shape that was misreported: raised three rounds running, fixed on
  ;; the third repair, clean on the fourth judgement.
  (let [[out judges amends] (judged-run #(< % 4) :max-iters 4)]
    (is (not= :unfixable (:status out)))
    (is (= 4 judges))
    (is (= 3 amends))))

(deftest a-pipeline-that-names-no-judged-stage-still-ends-after-its-last-stage
  ;; The diff loop passes none: its last stage does work rather than reporting,
  ;; and nothing has shown the same cost there.
  (let [fixes (atom 0)
        pipe [(stage :review (fn [c] (assoc c :findings
                                            [{:title (str "round-" (:iter c))}
                                             {:title "x"}])))
              (stage :fix (fn [c] (swap! fixes inc)
                            (update c :history (fnil conj [])
                                    {:iter (:iter c) :findings (:findings c)})))]
        out (run-loop {:run-id "nj" :max-iters 12 :pipeline pipe
                             :finding-key :title})]
    (is (= :unfixable (:status out)))
    (is (= 4 @fixes) "every round ran its last stage, as before")))

(deftest a-re-routed-finding-gets-a-fresh-attempt-count
  ;; Three rounds aimed at the wrong layer are not three failed repairs of the
  ;; defect where it actually lives. Counting bare appearances gave up on the
  ;; round that first routed it correctly.
  ;;
  ;; Each round also carries a finding unique to it, so the whole-set stall
  ;; check cannot fire — which is the situation `unfixable` exists for: a loop
  ;; still fixing things while one defect refuses to move.
  (let [fk    (fn [f] (:handle f))
        at    (fn [f] [(fk f) (:owner-layer f)])
        run   (fn [layers]
                (let [[_ emit] (capturing)
                      pipe [(stage :judge
                                   (fn [c]
                                     (assoc c :findings
                                            [{:handle "sticky"
                                              :owner-layer (nth layers (dec (:iter c)) "core")}
                                             {:handle (str "moves-" (:iter c))}])))
                            (stage :amend
                                   (fn [c] (cond-> (update c :history (fnil conj [])
                                                           {:iter (:iter c)
                                                            :findings (:findings c)})
                                             (>= (:iter c) 8) (assoc :control :stop))))]]
                  (run-loop {:run-id "r" :pipeline pipe :emit emit
                                   :finding-key fk :attempt-key at})))
        stuck (run ["core" "core" "core" "core"])
        moved (run ["core" "core" "core" "wiring"])]
    (is (= :unfixable (:status stuck))
        "four rounds on one layer: three repairs attempted and failed")
    (is (= ["sticky"] (:unfixable stuck))
        "reported by the defect's identity, not by the attempt it was counted on")
    (is (= 4 (:iter stuck)))
    (is (< 4 (:iter moved))
        "the fourth round re-routed it, so that round is a first attempt")))

(deftest a-round-that-attempted-nothing-is-not-a-failed-repair
  ;; Watched: a defect was repaired in round 1 and parked in the three rounds
  ;; after it. The counter read three decisions to try nothing as three failed
  ;; repairs and ended the run at round 4 — a round ahead of the rule that
  ;; governs a standing park, and discarding on the way out a first-appearance
  ;; P1 that same round had ordered fixed.
  ;;
  ;; Each round also carries a finding unique to it, so the whole-set stall
  ;; check cannot fire and the per-finding counter is what decides.
  (let [attempted? #(not= :park (:disposition %))
        run (fn [rulings & {:as extra}]
              (let [[_ emit] (capturing)
                    pipe [(stage :judge
                                 (fn [c]
                                   (assoc c :findings
                                          [{:handle "sticky"
                                            :disposition (nth rulings (dec (:iter c)) :park)}
                                           {:handle (str "moves-" (:iter c))}])))
                          (stage :amend
                                 (fn [c] (cond-> (update c :history (fnil conj [])
                                                         {:iter (:iter c)
                                                          :findings (:findings c)})
                                           (>= (:iter c) 8) (assoc :control :stop))))]]
                (run-loop (merge {:run-id "r" :pipeline pipe :emit emit
                                        :finding-key :handle}
                                       extra))))
        tried  (run [:fix :fix :fix :fix] :attempted? attempted?)
        parked (run [:fix :park :park :park] :attempted? attempted?)
        silent (run [:fix :park :park :park])]
    (is (= :unfixable (:status tried))
        "four rounds of repair is still three attempts, and all of them failed")
    (is (= 4 (:iter tried)))
    (is (not= :unfixable (:status parked))
        "one repair was attempted; the rounds after it tried nothing")
    (is (< 4 (:iter parked)))
    (is (= :unfixable (:status silent))
        "a pipeline that answers no such question keeps the old reading — every
         appearance is an attempt")))

;; ── A stall, or a class still being narrowed ────────────────────────────────

(defn- narrowing-run
  "A pipeline that reports the SAME finding set every round while `changed?`
   says the code is still moving — the shape of a defect class being swept, in
   which every instance keeps the handle the class was first given.

   Judged after the review stage, as the diff pipeline is, so the check runs
   before the round's repairs rather than after them."
  [& {:as extra}]
  (let [[_ emit] (capturing)
        pipe [(stage :review (fn [c] (assoc c :findings [{:handle "class"}])))
              (stage :fix (fn [c] (update c :history (fnil conj [])
                                          {:iter (:iter c) :findings (:findings c)})))]]
    (run-loop (merge {:run-id "r" :max-iters 6 :pipeline pipe :emit emit
                            :finding-key :handle :judged-after :review}
                           extra))))

(deftest a-round-that-moved-the-code-is-not-a-stall
  ;; Watched: a run ended :no-progress on the round after one that landed two
  ;; repairs and moved every layer's patch hash, discarding a ruling that named
  ;; two untried remedies. Set equality over handles cannot see the difference,
  ;; because a narrowing class keeps its handle the whole way down.
  (let [out (narrowing-run :changed? (constantly true))]
    (is (not= :no-progress (:status out))
        "the loop is still repairing; the identical handle is the class, not a wall")
    (is (= :unfixable (:status out))
        "and the veto is bounded — the finding that never moves is named at four
         rounds by the counter that exists for it")))

(deftest a-round-that-moved-nothing-is-still-a-stall
  (is (= :no-progress (:status (narrowing-run :changed? (constantly false))))))

(deftest a-pipeline-that-cannot-tell-keeps-the-old-reading
  ;; The record loops answer no such question: they have no patch to hash and no
  ;; fixes to count, so the default must leave the set equality standing alone.
  (is (= :no-progress (:status (narrowing-run)))))

(deftest the-engine-tells-findings-apart-only-by-what-its-caller-passes
  ;; No default: a default identity is some program's, and the engine is every program's.
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"needs a :finding-key"
                        (rloop/run-loop {:run-id "r1" :emit (fn [_])
                                         :pipeline [(stage :review identity)]}))))

(deftest a-programs-refusal-ends-the-run-only-when-its-caller-names-it
  ;; The engine's own terminal reasons are about the judge. A refusal of one
  ;; program's own — the diff review's stack — is that program's to name.
  (let [pipe [(stage :fix (fn [_] (throw (ex-info "refused" {:reason :stack-unmovable}))))]]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"refused"
                          (run-loop {:run-id "r1" :pipeline pipe}))
        "unnamed, it is a defect, and finalizing on it would publish a verdict nobody reached")
    (is (= :stack-unmovable
           (:status (run-loop {:run-id "r1" :pipeline pipe
                               :terminal-reasons #{:stack-unmovable}}))))
    (is (= :reviewer-unavailable
           (:status (run-loop {:run-id "r1"
                               :pipeline [(stage :review
                                                 (fn [_] (throw (ex-info "quota"
                                                                         {:reason :reviewer-unavailable}))))]})))
        "while the judge's own end a run whichever program runs")))

(deftest the-engine-names-no-program-of-its-own
  ;; It runs what its caller passes; a caller that passes nothing is told so rather than handed
  ;; the diff loop's stages.
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"needs a :pipeline"
                        (rloop/run-loop {:run-id "r1" :emit (fn [_])}))))

(deftest next-round-ends-the-round-and-not-the-run
  ;; The only control that is neither terminal nor a hand-on to the next stage.
  ;; A quiet round with nothing to rule on and nothing to repair still has a
  ;; second reading to take, and it is the stages BELOW the one that said so
  ;; which must not run — a fix stage handed an empty plan ends the run
  ;; :fix-unrouted, which is the round after this one never happening.
  (let [calls (atom [])
        [_ emit] (capturing)
        pipe [(stage :review (fn [c] (swap! calls conj [:review (:iter c)])
                               (cond-> (assoc c :findings [])
                                 (= 1 (:iter c)) (assoc :control :next-round))))
              (stage :warden (fn [c] (swap! calls conj [:warden (:iter c)]) c))
              (stage :fix    (fn [c] (swap! calls conj [:fix (:iter c)])
                               (assoc c :control :stop)))]
        out (run-loop {:run-id "r1" :max-iters 5 :pipeline pipe :emit emit})]
    (is (= :converged (:status out)))
    (is (= [[:review 1] [:review 2] [:warden 2] [:fix 2]] @calls)
        "round 1 ends at the stage that asked for another reading, and round 2
         runs the pipeline out")))

(deftest a-repeat-the-round-settled-is-not-a-stall
  ;; review-fdf99a3f: round 2 raised round 1's finding again and the warden ruled
  ;; it a deviation — settled — then stopped, and the read-once hold made the
  ;; stop a :next-round. The stall check read every finding, saw the same handle
  ;; over a round that moved nothing, and ended :no-progress naming a finding
  ;; the remainder said was not open.
  (let [pipe [(stage :review (fn [c] (assoc c :findings (case (:iter c)
                                                          1 [{:k "a" :done? false}]
                                                          2 [{:k "a" :done? true}]
                                                          []))))
              (stage :warden (fn [c] (assoc c :control (case (:iter c)
                                                         1 :continue
                                                         2 :next-round
                                                         :stop))))
              (stage :fix (fn [c] (update c :history (fnil conj []) {:iter (:iter c)})))]
        out  (run-loop {:run-id "r" :pipeline pipe :judged-after :warden :finding-key :k
                        :owed #(remove :done? (:findings %))})]
    (is (= :converged (:status out))
        "a round that owes nothing cannot be a stall, so the held reading runs and the run converges")
    (is (= 3 (:iter out)))))

(deftest a-repeat-of-what-is-still-owed-is-still-a-stall
  ;; The stall checks read the owed findings at both ends, so a settled finding
  ;; riding beside an owed one in both rounds does not hide the repeat.
  (let [pipe [(stage :review (fn [c] (assoc c :findings [{:k "a"} {:k "b" :done? true}])))
              (stage :warden (fn [c] (assoc c :control :continue)))
              (stage :fix (fn [c] (update c :history (fnil conj []) {:iter (:iter c)})))]
        out  (run-loop {:run-id "r" :max-iters 10 :pipeline pipe :judged-after :warden
                        :finding-key :k :owed #(remove :done? (:findings %))})]
    (is (= :no-progress (:status out)))
    (is (= ["a"] (:unfixable out)) "it names what is owed, not what was settled")))

(deftest a-round-that-enters-its-own-history-is-not-its-own-prior
  ;; A judged stage that ends the round with :next-round enters the round in the
  ;; history itself, ahead of the terminal check. Counted as its own prior, the
  ;; give-up counter reached four rounds on the third.
  (let [pipe [(stage :warden (fn [c] (-> c
                                         (assoc :findings [{:k "a"}] :control :next-round)
                                         (update :history (fnil conj [])
                                                 {:iter (:iter c) :findings [{:k "a"}]}))))]
        out  (run-loop {:run-id "r" :pipeline pipe :judged-after :warden :finding-key :k
                        :changed? (constantly true)})]
    (is (= :unfixable (:status out)))
    (is (= 4 (:iter out)) "three tested repairs before the fourth raising gives up, as unfixable-after says")))

(deftest a-run-at-its-cap-ends-however-much-a-stage-wants-another-round
  ;; A control that could outrank the terminal check would be an uncapped loop
  ;; with one more way in: a stage that asks for another reading every round
  ;; would never be told no.
  (let [[_ emit] (capturing)
        pipe [(stage :review (fn [c] (assoc c :findings [] :control :next-round)))
              (stage :warden (fn [c] c))]
        out (run-loop {:run-id "r1" :max-iters 3 :pipeline pipe :emit emit})]
    (is (= :max-iters (:status out)))))

(deftest a-round-that-ends-early-still-hands-its-carry-on
  ;; The carry is the only channel between rounds, and the round asking for a
  ;; second reading is the one whose carry says which patches it has read.
  (let [[_ emit] (capturing)
        pipe [(stage :review (fn [c]
                               (if (= 1 (:iter c))
                                 (assoc c :findings [] :control :next-round
                                        :carry {:quiet-reads #{"h"}})
                                 (assoc c :findings [] :control :stop))))
              (stage :fix (fn [c] c))]
        out (run-loop {:run-id "r1" :max-iters 5 :pipeline pipe :emit emit})]
    (is (= #{"h"} (get-in out [:carry :quiet-reads])))))

(defn- owes-on-next-round [c] (when (= :next-round (:control c)) (:owes c)))

(deftest a-second-reading-does-not-count-against-the-cap
  ;; Callers capped record loops at 1, 2 and 3, and every cap that landed on a sufficient verdict
  ;; read once ended there: the confirming reading was cut, and the next run refuted what the
  ;; capped one had let stand. The reading a round owes is not a repair the cap is bounding.
  (let [judged (atom 0)
        pipe   [(stage :judge (fn [c]
                                (swap! judged inc)
                                (if (= 1 (:iter c))
                                  (assoc c :findings [] :control :next-round :owes {:read-once ["a"]})
                                  (assoc c :findings [] :control :stop :status :sufficient))))
                (stage :amend (fn [c] c))]
        out    (run-loop {:run-id "r" :max-iters 1 :pipeline pipe :judged-after :judge
                          :owes-reading owes-on-next-round})]
    (is (= :sufficient (:status out)) "a cap of 1 still reaches the second reading its round owes")
    (is (= 2 @judged))
    (reset! judged 0)
    (is (= :max-iters (:status (run-loop {:run-id "r" :max-iters 1 :pipeline pipe :judged-after :judge})))
        "a pipeline that names no owed reading keeps counting every round")))

(deftest a-second-reading-that-owes-another-ends-on-its-own-status
  ;; Uncounted once, not forever: a judge that rules a subject differently every reading would
  ;; otherwise run past any cap. Where that ends it, :max-iters would send a reader to amend; what
  ;; is owed is a reading, and the status says so and names it.
  (let [judged (atom 0)
        pipe   [(stage :judge (fn [c] (swap! judged inc)
                                (assoc c :findings [] :control :next-round :owes {:read-once ["a" "b"]})))]
        out    (run-loop {:run-id "r" :max-iters 1 :pipeline pipe :judged-after :judge
                          :owes-reading owes-on-next-round})]
    (is (= :owed-second-reading (:status out)))
    (is (= {:read-once ["a" "b"]} (:owed-reading out)) "the run names what it still owes a reading of")
    (is (= 2 @judged) "one uncounted round per counted one bounds the run")))

(deftest a-capped-round-holding-findings-is-repaired-before-the-run-ends
  ;; The cap fell between a judgement and its amender, so the last refutation reached no amender
  ;; and the record was restated by hand 36 s after the run ended, without the amender's rules.
  (let [amended (atom 0)
        pipe    [(stage :judge (fn [c] (assoc c :findings [{:title "x"}])))
                 (stage :amend (fn [c] (swap! amended inc) (assoc c :amended? true)))]
        out     (run-loop {:run-id "r" :max-iters 1 :pipeline pipe :judged-after :judge
                           :repair-at-cap? true})]
    (is (= :max-iters (:status out)))
    (is (= 1 @amended) "the capped round's findings reach its amend stage")
    (is (:amended? out))
    (reset! amended 0)
    (run-loop {:run-id "r" :max-iters 1 :pipeline pipe :judged-after :judge})
    (is (zero? @amended) "without the opt-in the cap still ends the run on its judgement")
    (reset! amended 0)
    (is (= :unfixable (:status (run-loop {:run-id "r" :max-iters 1 :pipeline pipe :judged-after :judge
                                          :repair-at-cap? true :spent (constantly ["s"])}))))
    (is (zero? @amended) "a spent subject is not reworded once more because the cap allows a repair")))

(deftest a-capped-round-repairs-what-is-not-spent-before-ending-unfixable
  ;; One spent subject at the cap ended the run at its judgement, and the repairs owed for every
  ;; other finding of that judgement were reapplied by hand between runs, without the amender's
  ;; rules — the very loop the spent check exists to stop.
  (let [handed  (atom nil)
        pipe    [(stage :judge (fn [c] (assoc c :findings [{:title "spent"} {:title "fresh"}])))
                 (stage :amend (fn [c] (reset! handed (:findings c)) (assoc c :amended? true)))]
        unspent (fn [c] (update c :findings #(filterv (comp #{"fresh"} :title) %)))
        out     (run-loop {:run-id "r" :max-iters 1 :pipeline pipe :judged-after :judge
                           :repair-at-cap? true :spent (constantly ["s"]) :unspent unspent})]
    (is (= :unfixable (:status out)) "the spent subject still ends the run, not the cap")
    (is (= ["s"] (:unfixable out)) "and the run names it, as a person's decision")
    (is (= [{:title "fresh"}] @handed) "the amender is handed only what rewording may still settle")
    (is (:amended? out))
    (reset! handed nil)
    (is (= :unfixable (:status (run-loop {:run-id "r" :max-iters 1 :pipeline pipe :judged-after :judge
                                          :repair-at-cap? true :spent (constantly ["s"])
                                          :unspent #(assoc % :findings [])}))))
    (is (nil? @handed) "a judgement holding nothing but spent subjects ends at the judgement")))

(deftest an-escalation-runs-the-repairs-it-ruled-beside-it-first
  ;; A warden escalated a design contradiction and, in the same answer, ruled an unrelated test
  ;; defect `fix` — "a real test failure … and should be fixed". The run ended on the judgement,
  ;; and the defect reached the person merged into the question as one more thing still open.
  (let [calls (atom [])
        pipe  [(stage :review (fn [c] (assoc c :findings [{:title "x"}])))
               (stage :warden (fn [c] (assoc c :control :escalate)))
               (stage :fix    (fn [c] (swap! calls conj (:control c)) (assoc c :fixed? true)))]
        out   (run-loop {:run-id "r" :pipeline pipe :judged-after :warden
                         :repair-before-escalate? (constantly true)})]
    (is (= :escalated (:status out)) "the run still ends on the question")
    (is (= [:escalate] @calls) "the repair ran, and knew it was running under an escalation")
    (is (:fixed? out))
    (is (not (contains? out ::rloop/escalating)) "the engine's own marker does not leak")
    (reset! calls [])
    (run-loop {:run-id "r" :pipeline pipe :judged-after :warden})
    (is (empty? @calls) "a pipeline that names no such repairs ends on the judgement, as before")))

(deftest an-escalation-with-repairs-outranks-the-cap-and-the-stall-checks
  ;; The escalation pre-empted every terminal check while it ended the run on its judgement.
  ;; Running its repairs must not hand the run to the cap or a stall instead, which would bury
  ;; the design question under a status that sends a reader to amend.
  (let [pipe [(stage :review (fn [c] (assoc c :findings [{:title "x"}])))
              (stage :warden (fn [c] (if (= 1 (:iter c)) c (assoc c :control :escalate))))
              (stage :fix    (fn [c] (update c :history (fnil conj []) {:iter (:iter c) :findings (:findings c)})))]
        out  (run-loop {:run-id "r" :max-iters 2 :pipeline pipe :judged-after :warden
                        :repair-before-escalate? (constantly true)})]
    (is (= :escalated (:status out)) "not :max-iters, and not :no-progress over the repeated set")))

(deftest a-repair-stage-under-an-escalation-may-still-end-the-run-on-its-own-status
  (let [pipe [(stage :review (fn [c] (assoc c :findings [{:title "x"}])))
              (stage :warden (fn [c] (assoc c :control :escalate)))
              (stage :fix    (fn [c] (assoc c :control :stop :status :fix-conflicted)))]
        out  (run-loop {:run-id "r" :pipeline pipe :judged-after :warden
                        :repair-before-escalate? (constantly true)})]
    (is (= :fix-conflicted (:status out))
        "a branch holding markers is the pipeline's to put first, and the engine does not overrule it")))

(deftest alternating-quiet-rounds-that-leave-the-same-things-open-end-stalled
  ;; design-loop-7d596499: two judges alternated over one unchanged design for 25 rounds. One
  ;; confirmed every subject on a first reading, the other left the same two :unruled; no round
  ;; held a finding, so no-progress?, the give-up counter and (absent) cap were all out of reach.
  (let [rounds (atom 0)
        pipe   [(stage :judge (fn [c]
                                (swap! rounds inc)
                                (assoc c :findings [] :control :next-round
                                       :open (if (odd? (:iter c))
                                               {:seq 337 :unruled #{"a" "b"}}
                                               {:seq 337 :read-once #{"a" "b" "c"}}))))]
        out    (run-loop {:run-id "r1" :pipeline pipe :judged-after :judge :open :open})]
    (is (= :stalled (:status out)))
    (is (= 6 @rounds) "two rounds to establish the cycle, four to see it repeat")
    (is (= {:seq 337 :read-once #{"a" "b" "c"}} (:stalled-on out)) "the run says what it left open")))

(deftest quiet-rounds-that-settle-something-are-not-a-stall
  ;; Second readings pairing confirmations a few at a time are quiet AND progress: what is left
  ;; open shrinks, so no round looks like the one two before it.
  (let [pipe [(stage :judge (fn [c]
                              (if (< (:iter c) 8)
                                (assoc c :findings [] :control :next-round
                                       :open {:seq 1 :read-once (set (range (- 8 (:iter c))))})
                                (assoc c :findings [] :control :stop))))]
        out  (run-loop {:run-id "r1" :pipeline pipe :judged-after :judge :open :open})]
    (is (= :converged (:status out)))))

(deftest a-round-holding-findings-breaks-a-stall
  (let [pipe [(stage :judge (fn [c]
                              (cond
                                (= 10 (:iter c)) (assoc c :findings [] :control :stop)
                                (zero? (mod (:iter c) 3)) (assoc c :findings [{:title (str (:iter c))}])
                                :else (assoc c :findings [] :control :next-round :open {:seq 1}))))
              (stage :amend (fn [c] c))]
        out  (run-loop {:run-id "r1" :pipeline pipe :judged-after :judge :open :open})]
    (is (= :converged (:status out)))))

(deftest a-pipeline-that-cannot-say-what-is-open-never-stalls
  (let [pipe [(stage :judge (fn [c]
                              (if (< (:iter c) 12)
                                (assoc c :findings [] :control :next-round)
                                (assoc c :findings [] :control :stop))))]
        out  (run-loop {:run-id "r1" :pipeline pipe :judged-after :judge})]
    (is (= :converged (:status out)))))

;; ── wall clock ─────────────────────────────────────────────────────────────

(deftest a-run-past-its-wall-clock-starts-no-further-round
  (let [rounds (atom 0)
        [events emit] (capturing)
        pipe [(stage :review (fn [c] (swap! rounds inc) (Thread/sleep 60)
                               (assoc c :findings [{:title (str "x" @rounds)}])))]
        out (run-loop {:run-id "r1" :pipeline pipe :emit emit :wall-clock-ms 50})]
    (is (= :timed-out (:status out)))
    (is (= 1 @rounds) "the round in flight finishes; none starts after the clock")
    (is (= :timed-out (:status (last @events))))))

(deftest a-run-starts-no-round-it-has-less-time-left-for-than-its-shortest-round-took
  (let [rounds (atom 0)
        [events emit] (capturing)
        pipe [(stage :review (fn [c] (swap! rounds inc) (Thread/sleep 300)
                               (assoc c :findings [{:title (str "x" @rounds)}])))]
        out (run-loop {:run-id "r1" :pipeline pipe :emit emit :wall-clock-ms 500})]
    (is (= :timed-out (:status out)))
    (is (= 1 @rounds) "200ms left after a 300ms round: the second would be killed mid-step")
    (is (re-find #"shortest round" (:error out)))
    (is (= :timed-out (:status (last @events))))))

(deftest a-run-starts-no-first-round-its-clock-leaves-less-than-a-round-needs
  (let [rounds (atom 0)
        [events emit] (capturing)
        pipe [(stage :review (fn [c] (swap! rounds inc) (assoc c :findings [{:title "x"}])))]
        out (run-loop {:run-id "r1" :pipeline pipe :emit emit :wall-clock-ms 500
                       :round-need-ms 60000})]
    (is (= :timed-out (:status out)))
    (is (zero? @rounds) "no judge is launched into a clock that cannot let it finish")
    (is (re-find #"a round needs" (:stopped out)))
    (is (= :timed-out (:status (last @events))))))

(deftest a-run-measures-its-own-rounds-once-round-one-has-finished
  (let [seen (atom [])
        pipe [(stage :review (fn [c] (swap! seen conj (:shortest-round-ms c))
                               (assoc c :findings [{:title (str "x" (count @seen))}])))]
        _    (run-loop {:run-id "r1" :pipeline pipe :wall-clock-ms 60000 :round-need-ms 30000
                        :max-iters 2})]
    (is (= 30000 (first @seen)) "round 1 is told the need it was admitted on")
    (is (< (second @seen) 30000)
        "a run's own round replaces the stand-in, so a fast run is not held to a slow one's need")))

(deftest a-run-stopped-between-rounds-names-its-clock-as-what-stopped-it
  (let [pipe [(stage :review (fn [c] (Thread/sleep 300) (assoc c :findings [{:title "x"}])))]
        own  (run-loop {:run-id "r1" :pipeline pipe :wall-clock-ms 500})
        cut  (run-loop {:run-id "r1" :pipeline pipe :wall-clock-ms 500
                        :wall-clock-source :turn-deadline})]
    (is (= (:error own) (:stopped own)) "the stop sentence is the loop's own, kept apart from a throw's")
    (is (not (str/includes? (:stopped own) "core turn")))
    (is (str/includes? (:stopped cut) "cut to its core turn's deadline")
        "a clock the turn's deadline cut says so, since more :wall-clock would not lengthen it")))

(deftest a-run-that-ends-inside-a-round-carries-no-stop-of-the-loop-s
  (let [out (run-loop {:run-id "r1" :wall-clock-ms 60000
                       :pipeline [(stage :review (fn [c] (assoc c :control :stop)))]})]
    (is (nil? (:stopped out)))))

(deftest every-launch-in-a-round-sees-what-set-the-run-s-deadline
  (let [seen (atom nil)
        pipe [(stage :review (fn [c] (reset! seen nido.coordinator.agent/*deadline-source*)
                               (assoc c :control :stop)))]]
    (run-loop {:run-id "r1" :pipeline pipe :wall-clock-ms 60000 :wall-clock-source :turn-deadline})
    (is (= :turn-deadline @seen))
    (run-loop {:run-id "r1" :pipeline pipe :wall-clock-ms 60000})
    (is (= :own @seen) "a clock nobody cut is the run's own")))

(deftest a-run-with-no-time-left-starts-no-round-at-all
  (let [rounds (atom 0)
        pipe [(stage :review (fn [c] (swap! rounds inc) (assoc c :control :stop)))]
        out (run-loop {:run-id "r1" :pipeline pipe :wall-clock-ms 0})]
    (is (= :timed-out (:status out)))
    (is (zero? @rounds))))

(deftest a-run-whose-claim-lapsed-starts-no-further-round-and-says-why
  (let [rounds (atom 0)
        lapsed (atom false)
        why    "the core refused its renewal as no longer held"
        pipe   [(stage :review (fn [c] (swap! rounds inc) (reset! lapsed true)
                                 (assoc c :findings [{:title (str "x" @rounds)}])))]
        out    (with-bindings {#'nido.coordinator.record.activity/*claim*
                               {:lapsed lapsed :deadline (atom Long/MAX_VALUE) :on-lapse (atom {})
                                :unanswered-since (atom nil) :cause (atom why)}}
                 (run-loop {:run-id "r1" :pipeline pipe}))]
    (is (= :claim-lapsed (:status out)) "ended by the lapse, not by a wall clock it never had")
    (is (str/includes? (:error out) why) "the stop names the lapse's cause, not a fixed guess")
    (is (= 1 @rounds) "the round in flight finishes; none starts once the claim lapsed")))

(deftest every-launch-in-a-round-sees-the-run-s-deadline
  (let [seen (atom nil)
        pipe [(stage :review (fn [c] (reset! seen nido.coordinator.agent/*deadline-ms*)
                               (assoc c :control :stop)))]]
    (run-loop {:run-id "r1" :pipeline pipe :wall-clock-ms 60000})
    (is (some? @seen))
    (is (<= (- @seen (System/currentTimeMillis)) 60000))
    (reset! seen :unset)
    (run-loop {:run-id "r1" :pipeline pipe})
    (is (nil? @seen) "no wall clock binds no deadline")))

(deftest every-stage-of-a-run-waits-out-a-core-restart
  ;; A concurrent landing restarts the core under a running loop; a stage's read in that gap
  ;; must pause, not throw the run out from under its round.
  (let [awaiting (atom false)
        seen (atom [])
        pipe [(stage :review (fn [ctx]
                               (swap! seen conj @awaiting)
                               (assoc ctx :control :stop)))]]
    (with-redefs [records/awaiting-core-restart (fn [f]
                                                  (reset! awaiting true)
                                                  (try (f) (finally (reset! awaiting false))))]
      (is (= :converged (:status (run-loop {:run-id "r1" :pipeline pipe}))))
      (is (= [true] @seen)))))

(deftest every-stage-launches-as-the-loop-s-at-its-stage-and-round
  (let [seen     (atom [])
        [_ emit] (capturing)
        pipe     [(stage :review (fn [c] (swap! seen conj launch/*loop-launch*)
                                   (assoc c :findings [{:title (str "x" (:iter c))}])))
                  (stage :warden (fn [c] (swap! seen conj launch/*loop-launch*)
                                   (cond-> c (= 2 (:iter c)) (assoc :control :stop))))]]
    (binding [launch/*loop-launch* {:project :nido :loop "r1"}]
      (run-loop {:run-id "r1" :max-iters 5 :pipeline pipe :emit emit}))
    (is (= [[:review 1] [:warden 1] [:review 2] [:warden 2]]
           (map (juxt :stage :round) @seen)))
    (is (every? #(= {:project :nido :loop "r1"} (select-keys % [:project :loop])) @seen))
    (is (nil? (do (reset! seen [])
                  (run-loop {:run-id "r2" :max-iters 1 :pipeline [(first pipe)] :emit emit})
                  (first @seen)))
        "a loop with no stream of its own hands no launch a loop launch")))
