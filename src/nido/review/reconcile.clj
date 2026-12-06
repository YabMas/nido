;; src/nido/review/reconcile.clj
(ns nido.review.reconcile
  "Settle the review runs that died on this tree, and say whether a new one may
   start.

   THE CLAIM IS THE LOCK AND THE LOCK IS THE PROCESS, so a run whose process
   dies drops the claim and leaves nothing behind saying it ever ended. Its
   report is still `running`, and it stays that way for the life of the run dir:
   `nido.review.analysis/enqueue!` fires on a terminated run, so a loop that
   died is also a loop nobody ever reads. This is the counterpart of
   `nido.coordinator.daemon.reconcile` for the review loop — force what did not
   end to a terminal state from what its run dir shows — and the moment it runs
   at is the analogue of daemon startup: the coordinator reconciles when it
   knows nothing of its own is running, and a claimant reconciles when it holds
   the claim, which is when nothing else on this tree can be alive AND
   supervised.

   THE SUBPROCESSES ARE WHAT THE LOCK NEVER COVERED. A fixer is a claude process
   the loop spawned, and `nido.platform.process` deliberately reaps only what a
   live JVM registered — kill the loop hard and its fixers keep running, keep
   writing to the run dir, and keep rewriting the branch. That is what makes
   `fix` the one phase a later claimant cannot ignore: the workstream reads as
   free while the tree is still being rewritten, and the run that takes it reads
   a stack mid-edit. Measured: a run that took the freed claim thirty seconds
   after its predecessor's last write reported three layers over thirty-two
   files where the branch had seven over eighty.

   So a claimant that finds one REFUSES, and settling the orphan is what clears
   the refusal — the next invocation finds a terminal report and proceeds. The
   one exception is an orphan one of whose AGENTS is still writing into the run
   dir, which is positive evidence of a live writer: that one is left
   non-terminal on purpose, so the refusal repeats until the writing stops.

   SETTLING IS WHERE A DEAD RUN'S INHERITANCE IS KEPT. The run dir is the only
   copy of what it ruled, repaired and parked, and nothing reads a run dir after
   the fact, so settling writes a `:review-settled` entry out of it — the next
   run inherits from that rather than from the run before. And settling does not
   wait for a claimant: the coordinator sweeps for runs nobody holds the claim
   of (`settle-abandoned!`), because a branch nobody reviews again would
   otherwise keep its orphan, and its orphan's rulings, for ever."
  (:require
   [babashka.fs :as fs]
   [nido.coordinator.agent :as agent]
   [nido.coordinator.record.activity :as activity]
   [nido.coordinator.record.records :as records]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.workstream :as ws]
   [nido.review.analysis :as analysis]
   [nido.review.frontend :as frontend]
   [nido.review.provenance :as provenance]
   [nido.review.report :as report]
   [nido.review.stages :as stages]
   [nido.review.verdict :as verdict]
   [nido.session.lifecycle :as lifecycle])
  (:import
   [java.time Instant]))

(def ^:private writer-quiet-ms
  "How recently one of a dead run's AGENTS must have written for them to count
   as still alive.

   READ IN ONE DIRECTION ONLY, and that is what makes a minute enough. Only that
   run's own agents write the entries `last-write-ms` folds, so a write inside
   the window PROVES a writer; silence proves nothing, because a fixer is quiet
   for as long as whatever tool it called takes. The inference this makes is
   `still running`, never `finished` — an orphan that has gone quiet is still
   refused, it is merely refused once instead of until it stops.

   A minute rather than an hour because the cost of the window is friction on
   the common case: Ctrl-C during a fix phase reaps the fixers and leaves them
   quiet from that moment, and a person re-running inside the window gets a
   refusal they then have to wait out."
  60000)

(defn- last-write-ms
  "When one of `run-dir`'s own AGENTS last wrote, in epoch millis — nil when
   none of them ever has.

   One level deep, which is where everything a live agent touches is: agent.log,
   the per-target logs and the answer files. `artifacts/` is the only
   subdirectory and the loop writes nothing into it.

   The loop itself writes nothing here — what it did is its loop stream's — so
   every entry is an agent's, and the fold answers the question `writer-quiet-ms`
   asks of it.

   nil rather than 0 for a run whose agents never wrote, so that each caller has
   to say what it makes of that: no agent write is no evidence of a live writer,
   and it is not a timestamp either."
  [run-dir]
  (let [ms (->> (fs/list-dir run-dir)
                (map #(.toMillis (fs/last-modified-time %))))]
    (when (seq ms) (reduce max ms))))

(defn ^{:malli/schema [:=> [:cat :map] :boolean]}
  fixing?
  "Whether this orphan stopped in the phase that rewrites the tree.

   The whole of what a claimant decides on: every other phase reads the branch,
   so a run that died in one left the tree exactly as its reviewers found it and
   there is nothing for the next run to be told. `report/interrupted` refuses to
   close a run stopped here for that reason — this refusal is what it is leaving
   the report open for."
  [orphan]
  (= report/rewriting-phase (:phase (:in-flight orphan))))

(defn- unsettled?
  "Whether a report belongs to a run nobody has settled: still `running`, or
   `interrupted` by its own shutdown hook — which seals the report and writes
   nothing else, so what the run was holding is still only in its run dir."
  [r]
  (or (= "running" (:status r))
      (and (= report/interrupted-status (:status r)) (nil? (:settled r)))))

(defn- dead-loops
  "Every loop stream the core holds unended whose run no unexpired review claim names, by core
   key, each its summary — `own-run-id`, the caller's own run, excluded.

   Dead because of the order a live loop keeps: it holds its workstream's claim from before its
   stream opens until after it ends, renewing the lease while it runs. A stream unended under no
   unexpired claim was left by a process that is gone, and one still named by a claim is a live
   loop's however long it has been quiet. Throws when the core cannot be reached."
  [own-run-id]
  ;; The streams before the claims: a loop that takes its claim and opens its stream between the
  ;; two reads is then seen under its claim, where read the other way round its stream would be
  ;; seen without it, and ended as dead while it runs.
  (let [loops (records/all-loops)
        live  (activity/live-run-ids)]
    (into {}
          (filter (fn [[_ sm]]
                    (let [id (get-in sm [:loop :run-id])]
                      (and (not (:closed? sm)) (not (live id)) (not= own-run-id id)))))
          loops)))

(defn- unsettled-reviews
  "Every diff-review loop the core holds unended whose run no unexpired claim names
   (`dead-loops`) and whose report is `unsettled?`, whatever tree it read, oldest write first —
   `own-run-id`, the caller's own run, excluded. Each carries its report as its stream folds it.

   Whether such a run is dead is what the claim says, not this fn: see `orphans` and
   `settle-abandoned!`."
  [own-run-id]
  (->> (dead-loops own-run-id)
       (keep (fn [[k sm]]
               (when (= :diff-review (get-in sm [:loop :kind]))
                 (let [run-id (get-in sm [:loop :run-id])
                       dir    (cstate/run-dir run-id)
                       r      (frontend/read-report k)]
                   (when (and r (unsettled? r) (some? (get-in r [:target :base])))
                     {:run-id     run-id
                      :loop-key   k
                      ;; The workstream the loop recorded when it opened its stream, as
                      ;; [project ws-id]: what it is settled on, whatever its session or its
                      ;; workstream's state is now.
                      :ws         (when-let [[_ p w] (re-find #"^([^/]+)/(.+)$"
                                                              (str (get-in sm [:loop :ws])))]
                                        [(keyword p) w])
                      :run-dir    (str dir)
                      :report     r
                      :in-flight  (report/in-flight r)
                      :last-write (when (fs/directory? dir) (last-write-ms dir))})))))
       (sort-by #(or (:last-write %) 0))
       vec))

(defn ^{:malli/schema [:=> [:cat :Path [:maybe :string]] [:sequential :map]]}
  orphans
  "Every review run that was reading `cwd` and never wrote a terminal status —
   or was stopped by a person and never settled — oldest write first.
   `own-run-id` is the caller's own run, excluded.

   Sound only because the caller holds the claim: two live runs on one tree are
   exactly what the claim excludes, so a loop still unended under a held claim
   belongs to a process that is gone. A claimless review — one
   outside a nido session — must not call this, having excluded nothing.

   Diff reviews alone, told by their `:base`: a record round names none, judges
   a ledger entry rather than the tree, and is analysed by nothing.

   Only the loops the core holds unended are folded, and an ended loop is never
   one: a loop that ended on its own, or was settled, is out of the scan for
   good."
  [cwd own-run-id]
  (filterv #(= cwd (get-in % [:report :target :cwd])) (unsettled-reviews own-run-id)))

(defn- reviewed-names
  "Who the dead runs on `cwd` were reviewing for, in names — never a path into
   the tree. See `nido.review.analysis`'s namespace docstring for why the
   analysis is told names and nothing else.

   `ws`, when given, is the workstream the runs recorded on their streams, as
   [project ws-id], and names who they reviewed for whatever the session or the
   workstream's state is now: a closed workstream, or a removed session, is
   still the one they judged. Without it the cwd's live session says, which is
   a claimant's own. The session is a name only and may be gone.

   Every orphan here shares the cwd by construction, so this is asked once for
   the scan rather than once per run."
  ([cwd] (reviewed-names cwd nil))
  ([cwd [project ws-id]]
   (let [live (try (lifecycle/session-from-cwd cwd) (catch Throwable _ nil))]
     (if project
       (cond-> {:reviewed-project (name project) :reviewed-ws-id ws-id}
         (:session live) (assoc :reviewed-session (:session live)))
       (try
         (when-let [{:keys [project session]} live]
           {:reviewed-project project
            :reviewed-session session
            :reviewed-ws-id   (ws/of-session (keyword project) session)})
         (catch Throwable _ nil))))))

(defn- analysis-run
  "What a settled run can tell the analysis about itself: what its report
   states, and the counts its `:review-settled` entry derived from it.

   The counts are the entry's rather than zeros. Defaulted, a run killed mid-fix
   holding a P1 was published as `0 still open`, which is the opposite of what a
   reader needed to hear; the entry derives them from the rounds the report
   folded, as a finished run's own entry does. A count it could not derive is
   passed as nil and published as unknown — see `analysis/payload`.

   `:dry-run?` is read off the report's `:launch`, where a dry run records it, so a settled
   dry run is refused here as the analysis backfill refuses it reading the same report.

   `:in-flight` answers two questions with one value. It tells `worth-analysing?`
   the one orphan it must never refuse — the one that died in `fix`, which left
   the branch mid-repair whatever its count of targets read — and `payload`
   publishes its phase, so the analysis is told which kind of orphan it holds
   rather than left to infer it from a run dir that is normally gone by then."
  [{:keys [run-id report in-flight entry recorded]} reviewed]
  (let [cover (report/coverage report)]
    (merge {:run-id             run-id
            :status             (:status report)
            :dry-run?           (boolean (get-in report [:launch :dry-run?]))
            :base               (get-in report [:target :base])
            :rounds             (or (get-in report [:summary :rounds]) 0)
            :fix-attempts       (:fix-attempts entry)
            :defects-settled    (:defects-settled entry)
            :defects-introduced (or (:defects-introduced entry) 0)
            :findings-remaining (:findings-remaining entry)
            :findings-kept      (or (:findings-kept entry) 0)
            :remaining-handed   (:remaining-handed entry)
            :remaining-parked   (:remaining-parked entry)
            :standing           (:standing entry)
            :review-entry       recorded
            :in-flight          in-flight
            :targets-reviewed   (:reviewed cover)
            :targets-skipped    (:skipped cover)
            :machinery          (:machinery report)}
           reviewed)))

(defn- ruled-ids
  "Every id and handle the run ruled on, in any round — what answers a row the
   last run left, as `stages/unanswered-of` reads it."
  [final]
  (conj (mapv :findings (:history final)) (vec (:findings final))))

(defn- stopped
  "Where the run stopped, as the entry's `:stopped`: the round and phase, when a
   person stopped it, the process that died when nobody did, the fixer it had
   launched and not settled, and the repairs that round landed that no reviewer
   read. Off the report as it was left, or off the `:reason` the shutdown hook
   sealed one with. nil for a run that stopped between rounds with nothing in
   flight."
  [pre final]
  (when-let [{:keys [round phase fixing]} (or (report/in-flight pre)
                                              (get-in pre [:reason :interrupted])
                                              (get-in pre [:reason :orphaned]))]
    (let [stopped-at (or (:interrupted-at pre)
                         (when (= report/interrupted-status (:status pre)) (:ended-at pre)))
          landed (mapv (fn [{:keys [layer commit handed]}]
                         (cond-> {:handed (mapv str handed)}
                           layer  (assoc :layer (str layer))
                           commit (assoc :commit (str commit))))
                       (when (= report/rewriting-phase phase) (:fixes final)))]
      (cond-> {:round round}
        phase                    (assoc :phase phase)
        stopped-at               (assoc :at stopped-at)
        (and (not stopped-at) (:host pre)) (assoc :host (:host pre))
        fixing                   (assoc :fixing
                                        (cond-> {:handed (mapv str (:handed fixing))}
                                          (:layer fixing) (assoc :layer (str (:layer fixing)))
                                          (:op fixing)    (assoc :op (str (:op fixing)))))
        (seq landed)             (assoc :landed landed)))))

(defn ^{:malli/schema [:=> [:cat :map :map [:sequential :map] [:maybe :string]] :map]}
  settled-entry
  "Pure: the `:review-settled` entry for a run that never finished, out of its
   report as it was left (`pre`) and as settling closed it (`post`). `prior` is
   what the last entry on the workstream left owed — `stages/prior-open` — which
   the run was handed and may not have finished asking about.

   Every count is the derivation a finished run's `:review` makes, over the
   rounds the report folded (`report/as-final`), so the two kinds of entry
   cannot disagree about what a remainder is. The one that can be unknown is
   `:fix-attempts`, for a fix phase that kept no account — see
   `report/account-lost?`.

   The last run's rows are carried AS THEY WERE, less those this run ruled on —
   not marked inherited, as a finished run marks them. Inheriting spends a
   row's one hop of attention, and a run that stopped did not finish paying it:
   a row it never put in front of a warden would otherwise drop at the next run
   having been read by nobody."
  [pre post prior run-id]
  (let [final   (report/as-final pre)
        own     (verdict/owed-rows final)
        seen    (into #{} (comp (mapcat (juxt :id :handle)) (remove nil?))
                      (concat own (verdict/open-across-run final)))
        carried (into [] (comp (remove #(contains? seen (:id %)))
                               (map #(select-keys % verdict/ledger-row-keys)))
                      (stages/unanswered-of prior (ruled-ids final)))
        open    (into own carried)
        kept    (verdict/ledger-findings #{} (verdict/kept-across-run final))
        made    (verdict/settled-the-loop-made final)
        handed  (count (filter :handed open))
        parked  (count (filter #(= :park (:disposition %)) open))
        cover   (report/coverage post)
        standing (some->> (:rounds pre)
                          (keep #(let [w (last (filter (fn [ph] (= "warden" (:phase ph)))
                                                       (:phases %)))]
                                   (when (= "ok" (:status w)) w)))
                          last :standing
                          (mapv #(select-keys % [:what :why-no-finding])))
        design  (report/judged-design-seq pre)
        where   (stopped pre final)]
    (cond-> {:format             :review-report
             :status             (keyword (:status post))
             :base               (str (get-in pre [:target :base]))
             :base-rev           (get-in pre [:target :base-rev])
             :rounds             (count (:rounds pre))
             :fix-attempts       (when-not (report/account-lost? pre)
                                   (get-in post [:summary :fix-attempts]))
             :defects-settled    (count (verdict/settled-by-fixing final))
             :findings-remaining (count open)
             :run-id             (str run-id)}
      (seq open)       (assoc :open open)
      (seq kept)       (assoc :kept kept :findings-kept (count kept))
      (seq made)       (assoc :defects-introduced (count made))
      (pos? handed)    (assoc :remaining-handed handed)
      (pos? parked)    (assoc :remaining-parked parked)
      (pos? (+ (:reviewed cover) (:skipped cover)))
      (assoc :targets-reviewed (:reviewed cover) :targets-skipped (:skipped cover))
      (seq standing)   (assoc :standing standing)
      where            (assoc :stopped where)
      design           (assoc :design {:seq design}))))

(defn- own-review
  "The `:review` run `run-id` recorded on `ws-id` itself, as it finished — nil when it wrote none.
   A run can write that record and stop before its loop stream ends; it is then settled like any
   dead run, but what it recorded is its ending."
  [project ws-id run-id]
  (when (and project ws-id run-id)
    (try (->> (ws/entries-of project ws-id :review)
              (filter #(= (str run-id) (str (:run-id %))))
              last)
         (catch Exception _ nil))))

(defn- newer-review?
  "Whether `ws-id` already holds a review record another run wrote after run `run-id` started.

   Then this run is not the last word on the workstream and must not become it:
   `stages/prior-open` reads the newest entry, so appending a run that died
   before its successor finished would hand the next run the dead one's rows in
   place of the live one's. What the successor did not inherit is lost either
   way; the newer record is the truer of the two."
  [project ws-id started-at run-id]
  (boolean
   (when-let [{last-at :at :as last} (stages/last-review project ws-id)]
     (when (and last-at (not= (str run-id) (str (:run-id last))))
       (try (.isAfter (java.time.Instant/parse last-at) (java.time.Instant/parse started-at))
            (catch Exception _ true))))))

(def ^:private design-seq-stamped-from
  "When a review phase started carrying the :design-seq its reviewers judged against. A report of a
   run started before then names no design whatever it judged under, so its absence there is not
   evidence that the run captured none."
  (Instant/parse "2026-09-29T20:14:15Z"))

(defn- design-before
  "The :seq of the newest :design entry on `ws-id` written before `started-at` — the design a run
   started then read at its first round — or nil when there is none or a date cannot be read."
  [project ws-id started-at]
  (try
    (let [start (Instant/parse (str started-at))]
      (some->> (ws/entries-of project ws-id :design)
               (filter #(some-> (:at %) str Instant/parse (.isBefore start)))
               (keep :seq) seq (apply max)))
    (catch Exception _ nil)))

(defn- unstamped-design
  "The design a run from before `design-seq-stamped-from` judged under, for an `entry` that names
   none: `design-before` its start. nil for a later run, whose silence means it captured none."
  [entry project ws-id started-at]
  (when (and (nil? (:design entry)) project ws-id)
    (when-let [start (try (Instant/parse (str started-at)) (catch Exception _ nil))]
      (when (.isBefore start design-seq-stamped-from)
        (design-before project ws-id started-at)))))

(defn- generation-opened-since?
  "Whether a generation of `ws-id` was opened after `started-at`: the run then reviewed under a
   generation that is no longer current, and what it settled is no record of the new one —
   whatever the new generation's own reviews say, which `newer-review?` reads alone. A date that
   cannot be read is not known to be before the opening, so it counts as one."
  [project ws-id started-at]
  (boolean
   (when-let [w (ws/read-ws project ws-id)]
     (let [start (try (Instant/parse (str started-at)) (catch Exception _ nil))]
       (some #(and (= :generation (:kind %))
                   (or (nil? start)
                       (try (not (.isBefore (Instant/parse (str (:at %))) start))
                            (catch Exception _ true))))
             (:entries w))))))

(defn- append-settled!
  "Offer the settled run's entry to the workstream it reviewed, and say what
   happened, in `report/with-review-entry`'s shape. Nothing here throws.

   `:superseded` is the one answer peculiar to a settled run — see
   `newer-review?` and `generation-opened-since?`. An entry naming no design from a run older than the stamp
   cites the design it started under (`unstamped-design`) rather than being
   refused as :no-design: it judged under one, and could not say so."
  [entry {:keys [reviewed-project reviewed-ws-id]} started-at]
  (let [project (some-> reviewed-project keyword)
        entry   (if-let [d (unstamped-design entry project reviewed-ws-id started-at)]
                  (assoc entry :design {:seq d})
                  entry)]
    (if-not (and project reviewed-ws-id)
      {:ledger :no-workstream}
      (try
        (cond
          (newer-review? project reviewed-ws-id started-at (:run-id entry))
          {:ledger :superseded :ws-id reviewed-ws-id
           :because "the workstream holds a review record written after this run started"}

          (generation-opened-since? project reviewed-ws-id started-at)
          {:ledger :superseded :ws-id reviewed-ws-id
           :because "a new generation of the workstream was opened after this run started"}

          (and (nil? (:design entry)) (ws/holds-design? (ws/read-ws project reviewed-ws-id)))
          {:ledger :no-design :ws-id reviewed-ws-id
           :because (str "the run's report names no design, and the workstream holds one,"
                         " so there is no design its rulings were made under")}

          :else
          (do (ws/append-entry! project reviewed-ws-id {:kind :review-settled}
                                (pr-str (verdict/cut-row-claims
                                         entry
                                         (ws/design-claim-ids (ws/read-ws project reviewed-ws-id)
                                                              (get-in entry [:design :seq])))))
              {:ledger :appended :ws-id reviewed-ws-id}))
        (catch Exception e
          {:ledger :refused :ws-id reviewed-ws-id :because (ex-message e)})))))

(defn- instant-ms
  "`s`, an instant string, in epoch millis — nil for nil or anything unparseable."
  [s]
  (try (some-> s str Instant/parse .toEpochMilli) (catch Exception _ nil)))

(defn- report-progress-ms
  "The newest moment `report` itself records, in epoch millis: its start, and
   every round's and phase's start and end. nil when it records none.

   The loop's own stages — the design check, the warden's bookkeeping — move the
   report forward without any agent writing to the run dir, so this is the half
   of `observed-ms` that `last-write-ms` cannot see."
  [report]
  (let [ms (keep instant-ms
                 (concat [(:started-at report)]
                         (mapcat (fn [round]
                                   (concat [(:started-at round) (:ended-at round)]
                                           (mapcat (juxt :started-at :ended-at) (:phases round))))
                                 (:rounds report))))]
    (when (seq ms) (reduce max ms))))

(defn- observed-ms
  "`observed-at`, in epoch millis."
  [{:keys [last-write report]}]
  (or (some->> [last-write (report-progress-ms report)] (remove nil?) seq (reduce max))
      (System/currentTimeMillis)))

(defn- observed-at
  "When this orphan was last seen alive, as the instant string `report/orphaned`
   stamps as its `:ended-at`.

   The later of its agents' newest write and the newest time its report records.
   Either alone dates the run too early: the agents go quiet while the loop runs
   a stage of its own, and the report moves only at a phase's edges while an
   agent works inside it. Never before a phase the report says had started, so a
   settled phase never ends before it began.

   `last-write-ms` is the agents' half only because the writer-quiet test needs
   exactly that; here it is one witness of two."
  [orphan]
  (str (Instant/ofEpochMilli (observed-ms orphan))))

(defn- fixer-wrote?
  "Whether the fixer a run stopped under had written to the tree — read off its own transcript,
   as its adapter reads it (`agent/read-log`), the only record of what it did before the stop:
   true for a tool call that writes, `:unknown` for a shell command, which may have (a heredoc
   rewriting a source file is a shell call like any read), false when it made neither. nil when
   there is no transcript to read, which says nothing either way."
  [run-id {:keys [layer]} round]
  (let [log (stages/fixer-log run-id layer round ".log")]
    (when (fs/exists? log)
      (let [ops (set (map :op (:tool-calls (agent/read-log nil log))))]
        (cond
          (some ops [:write :edit :write-unknown]) true
          (ops :shell)                             :unknown
          :else                                    false)))))

(defn- end-dead!
  "End dead loop stream `k` with `report` as what it was sealed with: a :report-final record of
   it, then the stream ended :abandoned — a loop that died reached no end of its own, whatever
   its report was stamped with after the fact. Throws when the record could not be committed, so
   the stream is never ended without it."
  [k report]
  (when-not (records/append-loop! k [{:kind :report-final :report (frontend/sealed report)}])
    (throw (ex-info (str "could not seal the stream of " k) {:loop k})))
  (records/end-loop! k :abandoned (str (Instant/now)) (count (:rounds report))))

(defn- settle-one!
  "Force one orphan terminal, keep what it was holding on the workstream it
   reviewed, and OFFER it to the analysis.

   `:interrupted` when the run's own shutdown hook stamped the stop, `:orphaned`
   otherwise — see `report/settled` — unless the run recorded its own `:review` before its
   stream ended (`own-review`): that record is its ending and its entry, and nothing is appended. A report the hook already sealed keeps the
   status it has, and is not offered to the analysis: settling it adds only the
   entry, which is all a person's stop outside `fix` ever lacked. The report is stamped with who settled it
   and when, under `:settled`, because it is sealed here by code that is not
   the code that ran it, and an analysis reading it weeks later has to be able
   to say which.

   The `:review-settled` entry is written before the analysis is offered, so the
   analysis finds it; what became of it is on the report under `:review-entry`,
   as it is for a finished run.

   Offer, not enqueue: `analysis/worth-analysing?` is what decides, on the same
   list a finished run is judged against, and `:analysis` is nil for an orphan
   it refuses. `analyse?` false skips the offer outright — see
   `settle-abandoned!`.

   Its loop stream is then ended (`end-dead!`), which is what takes it out of
   every later scan.

   Best-effort, and the failure direction is the safe one: a stream that could
   not be ended stays unended, so the next claimant finds it again and refuses
   again rather than walking past a tree nobody vouched for."
  ([orphan reviewed] (settle-one! orphan reviewed true))
  ([{:keys [run-id loop-key report in-flight] :as orphan} reviewed analyse?]
   (try
     (let [open?    (= "running" (:status report))
           {:keys [reviewed-project reviewed-ws-id]} reviewed
           own      (own-review (some-> reviewed-project keyword) reviewed-ws-id run-id)
           post     (-> (cond
                          own   (report/recorded-ending report own)
                          open? (report/settled report (observed-at orphan))
                          :else report)
                        (assoc :settled {:at        (str (Instant/now))
                                         :machinery (provenance/loaded-from)}))
           prior    (or (some-> (get-in report [:target :cwd]) stages/prior-open) [])
           entry    (or own (settled-entry report post prior run-id))
           recorded (if own
                      {:ledger :appended :ws-id reviewed-ws-id}
                      (append-settled! entry reviewed (:started-at report)))
           post     (report/with-review-entry post recorded)
           o        (assoc orphan :report post :entry entry :recorded recorded
                           :wrote? (when-let [f (:fixing in-flight)]
                                     (fixer-wrote? run-id f (:round in-flight))))]
       (end-dead! loop-key post)
       (cond-> o
         (and analyse? open?) (assoc :analysis (analysis/enqueue! (analysis-run o reviewed)))))
     (catch Exception e
       (assoc orphan :error (ex-message e))))))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  settle!
  "Reconcile the dead runs on this tree and say whether the caller may review
   it. Call it holding the claim and before anything reads the branch.

   Returns `{:settled [..] :writing [..] :proceed? bool}`. `:settled` are the
   runs forced terminal and queued for analysis; `:writing` are the ones left
   alone because one of their agents is still writing. `:proceed?` is false when
   any orphan of either kind stopped in its fix phase — the tree was left
   mid-repair, and that is the caller's to be told rather than to discover.

   The asymmetry between the two lists is the whole mechanism. A settled orphan
   is gone from the next scan, so its refusal fires once and the invocation
   after it reviews the branch as it now stands. One still being written to is
   not settled, so its refusal repeats for as long as its agents keep going.

   Settles nothing, and proceeds, for a tree that resolves to no workstream —
   the same condition `tasks.nido-review/claiming` takes no claim on. Such a run
   has excluded nobody, so every other report saying `running` may belong to a
   process that is very much alive.

   `ws`, the [project ws-id] the caller holds the claim of — the claim bound as
   `stages/*claimed-ws*` when not given, never a fresh resolution of `cwd` —
   settles only the orphans that recorded it on their streams, and names them as
   that workstream's however it resolves from `cwd` now (`reviewed-names`).

   `now` is an injection seam for the clock; `analyse?` is `settle-one!`'s, and
   `settle?` leaves alone, unsettled and unreported, any orphan it refuses."
  [{:keys [cwd ws run-id now analyse? settle?]
    :or   {now #(System/currentTimeMillis) analyse? (constantly true) settle? (constantly true)}}]
  (let [ws       (or ws stages/*claimed-ws*)
        reviewed (reviewed-names cwd ws)
        t        (now)
        writing? (fn [o] (boolean (when-let [ms (:last-write o)]
                                    (and (fixing? o)
                                         (< (- t (long ms)) writer-quiet-ms)))))
        found    (if (:reviewed-ws-id reviewed)
                   (filterv #(and (settle? %) (or (nil? ws) (= ws (:ws %)))) (orphans cwd run-id))
                   [])
        {holding true settling false} (group-by writing? found)
        settled  (mapv #(settle-one! % reviewed (boolean (analyse? %))) settling)]
    {:settled  settled
     :writing  (vec holding)
     :proceed? (not (or (seq holding) (some fixing? settled)))}))

(def ^:private analyse-within-ms
  "How recently a run the sweep settles must have died for it to be offered to
   the analysis.

   The analysis grades the machinery the run ran on, and a run dead for weeks
   ran on machinery main has long since moved past — its findings would be
   re-filed defects already fixed. The sweep's first pass also meets every run
   that ever died without a claimant, dozens of them, and an analysis session
   each is an hour of budget apiece to learn nothing current. Still settled,
   and still kept on the ledger: only the analysis is skipped."
  (* 3 24 60 60 1000))

(def ^:private fix-grace-ms
  "How long the sweep leaves a run stopped mid-repair for a claimant to find.

   A claimant settling one is REFUSED, and the refusal is the one place the
   person who stopped it is told what the branch is now: which repairs landed
   unread, which fixer was cut off and the `jj op restore` that undoes it. The
   sweep settling it first would take that notice away from somebody coming
   back to the branch within the day, and waiting costs nothing — a claimant
   settles on its way in whatever the sweep did."
  (* 12 60 60 1000))

(defn ^{:malli/schema [:=> [:cat :map] [:sequential :map]]}
  settle-abandoned!
  "Settle every review run whose report still says `running` and whose claim
   nobody holds — the coordinator's half of `settle!`, so a dead run's
   inheritance reaches its workstream when the run dies rather than when
   somebody next reviews that branch, which may be never.

   Per tree, under that workstream's claim, taken exactly as a claimant takes it:
   holding it is what proves every `running` report on the tree dead. The
   workstream is the one each run recorded on its stream, so a run whose
   session is gone or whose workstream has closed is settled all the same. A
   tree whose claim is held is left to its holder, which settles on its way in.

   An orphan whose agents are still writing is left for the next sweep, as
   `settle!` leaves it for the next claimant, and so is one stopped mid-repair
   for `fix-grace-ms`. The claim held here is released the moment settling
   ends; no review runs under it.

   Returns one `settle!` result per tree it settled, each carrying `:cwd`.
   `now` is an injection seam for the clock."
  [{:keys [now] :or {now #(System/currentTimeMillis)}}]
  (let [t (now)]
    (into []
          (keep (fn [[[project ws-id :as ws] cwd]]
                  (when (and project ws-id cwd)
                    (let [res (activity/with-claim
                               project ws-id
                               {:kind :diff-review :target {:settling true}
                                :run-id (str "settle-" (random-uuid))}
                               ;; Under that workstream's claim, so whatever the settling resolves
                               ;; from the tree (`stages/prior-open`) is that workstream's too.
                               #(binding [stages/*claimed-ws* ws]
                                  (settle! {:cwd cwd :ws ws :run-id nil :now (constantly t)
                                            :settle?  (fn [o] (or (not (fixing? o))
                                                                  (<= fix-grace-ms (- t (long (observed-ms o))))))
                                            :analyse? (fn [o] (< (- t (long (observed-ms o))) analyse-within-ms))})))]
                      (when-not (activity/refused? res)
                        (when (or (seq (:settled res)) (seq (:writing res)))
                          (assoc res :cwd cwd)))))))
          ;; Each tree under the workstream its runs recorded, which is the claim that proves them
          ;; dead — never re-resolved from the tree, whose session may be gone and whose
          ;; workstream may have closed since.
          (distinct (map (juxt :ws #(get-in % [:report :target :cwd]))
                         (try (unsettled-reviews nil) (catch Exception _ [])))))))

(defn ^{:malli/schema [:=> [:cat] [:vector :string]]}
  end-dead-loops!
  "End every loop stream a dead loop left unended (`dead-loops`) that holds nothing to settle — a
   record round, or a diff review whose report reached a terminal status before its process
   went — with the report its stream folds to, answering the run ids ended. A diff review whose
   report is `unsettled?` is left to `settle-abandoned!`, which keeps its inheritance first.
   Nothing is ended while the core cannot say which claims hold: [] then. Each loop that could not
   be ended is printed with its exception, and the sweep goes on to the next: the loop stays
   unended, so the next sweep tries it again, and the print is the only place its cause shows."
  []
  (let [dead (try (dead-loops nil)
                  (catch Exception e
                    (println "nido intake: ended no dead loop — the core could not say which claims hold:" (str e))
                    {}))]
    (into []
          (keep (fn [[k sm]]
                  (try (let [r (frontend/read-report k)]
                         (when-not (and (= :diff-review (get-in sm [:loop :kind]))
                                        r (unsettled? r) (some? (get-in r [:target :base])))
                           (end-dead! k (or r {}))
                           (get-in sm [:loop :run-id])))
                       (catch Exception e
                         (println "nido intake: could not end dead loop" k "—" (str e))
                         nil))))
          dead)))
