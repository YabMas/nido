(ns nido.review.frontend
  "Terminal driver for the review loop. Holds the report in an atom; `emit`
   folds each engine event into it and appends it to the loop's stream in the core,
   which is the only place the report is kept. In a TTY it runs an ~8 fps render thread that owns
   stdout (spinner/elapsed animate independently of events — so a long stage
   never looks stuck). In a non-TTY it degrades to one narrated line per event.

   A loop's stream holds its report as records a reader folds back: the report
   it opened with (:report-opened), each event it emitted under the event's name
   as :kind, each change made to the report outside an event (:report-amended,
   the top-level keys it changed), how far its round has got whenever that
   moves (:progress, `round-progress`), which is all a board row reads, and, last,
   the report as it was sealed (:report-final, `sealed`), which is what a reader
   that cannot fold the stream reads whole. An imported loop holds that one record.
   `read-report` is that fold, and `follow!` paints it as it grows."
  (:require
   [babashka.process :as process]
   [cheshire.core :as json]
   [clojure.string :as str]
   [nido.coordinator.record.records :as records]
   [nido.platform.process :as nprocess]
   [nido.review.report :as report]
   [nido.review.render :as render])
  (:import
   [java.time Instant]))

(defn ^{:malli/schema [:=> [:cat] :boolean]}
  plain?
  "True when output is not an interactive terminal, or forced via env."
  []
  (or (= "1" (System/getenv "NIDO_REVIEW_PLAIN"))
      (nil? (System/console))))

(defn- ^{:malli/schema [:=> [:cat] :any]}
  sink
  "Where a loop's records go once its stream is open: records sent before then are held and
   written, in order, when `open-sink!` gives it its stream. One per loop."
  []
  (atom {:append nil :pending []}))

(defn- sink-append! [sink r]
  (when sink
    (let [[old _] (swap-vals! sink (fn [{:keys [append] :as st}]
                                     (if append st (update st :pending conj r))))]
      (when-let [a (:append old)] (a r)))))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  report-atom
  "The atom a loop holds its report in, carrying the `sink` its records go to: what `emit-fn` and
   `amend!` write through, and what a claim gives the loop's stream."
  [report]
  (atom report :meta {::sink (sink)}))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  sink-of
  "The sink `report-atom` carries, or nil for an atom that carries none."
  [ra]
  (::sink (meta ra)))

(defn ^{:malli/schema [:=> [:cat :any [:=> [:cat :map] :any] [:? [:maybe [:=> [:cat :int] :any]]]] :nil]}
  open-sink!
  "Give `sink` the `append` its records are written with from now on, after the ones it held, and
   the `flush` (fn [timeout-ms]) that waits for what was appended to be written — what a record
   sent from the shutdown hook is waited for by, since no `finally` runs after it."
  ([sink append] (open-sink! sink append nil))
  ([sink append flush]
   (let [[old _] (swap-vals! sink assoc :append append :flush flush :pending [])]
     (run! #(append %) (:pending old))
     nil)))

(def ^:private interrupt-flush-ms
  "How long the shutdown hook waits for an interrupted run's records to reach its stream: bounded,
   because the JVM halts once its hooks return and a core that does not answer must not hold it."
  10000)

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  event->record
  "Emitted `event` as the record its loop's stream keeps: its :event as :kind."
  [event]
  (-> event (dissoc :event) (assoc :kind (:event event))))

(defn- ^{:malli/schema [:=> [:cat :map] :map]}
  record->event
  "A loop stream's record as the event it was emitted as: the inverse of `event->record`, dropping
   only the :seq the stream gave it."
  [r]
  (-> r (dissoc :kind :seq) (assoc :event (:kind r))))

(defn ^{:malli/schema [:=> [:cat :any [:=> [:cat :any] :any] [:* :any]] :any]}
  amend!
  "Change `ra` by `(apply f report args)` outside any event, and record the top-level keys that
   changed in the loop's stream through the sink `ra` carries, so the report its stream folds to
   is the report this process holds. Answers the new report."
  [ra f & args]
  (let [[old new] (swap-vals! ra #(apply f % args))
        changes   (into {} (filter (fn [[k v]] (not= v (get old k)))) new)]
    (when (seq changes) (sink-append! (sink-of ra) {:kind :report-amended :changes changes}))
    new))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] [:maybe :map]]}
  sealed
  "`report` as a reader of it outside this process holds it: through JSON —
   keywords read back as strings, keys as keywords — so a :report-final record and
   an imported report.json read alike."
  [report]
  (some-> report json/generate-string (json/parse-string true)))

(defn ^{:malli/schema [:=> [:cat :any :int] :boolean]}
  seal!
  "Write the report `ra` holds, as it stands, to its loop's stream as the report it was sealed
   with (:report-final), and wait up to `timeout-ms` for everything the loop emitted to be
   committed — what a loop does before it hands itself to a reader of its stream, which folds
   what is committed and reads the newest :report-final. Answers whether all of it was: false
   when the stream did not take it in time. An atom whose stream is not open has nothing to wait
   for, and answers true."
  [ra timeout-ms]
  (let [sink (sink-of ra)]
    (sink-append! sink {:kind :report-final :report (sealed @ra)})
    (if-let [flush (some-> sink deref :flush)]
      (boolean (flush timeout-ms))
      true)))

(defn- ^{:malli/schema [:=> [:cat :any [:sequential :map]] :any]}
  fold-records
  "The report `rs` — a loop stream's records, oldest first — fold to over `report`: nil when
   neither holds a report yet."
  [report rs]
  (reduce (fn [r rec]
            (case (:kind rec)
              :report-opened  (:report rec)
              :report-final   (:report rec)
              :report-amended (merge r (:changes rec))
              :progress       r
              ;; A loop run inside this one — a baseline re-survey inside a design review — keeps
              ;; its events here, and its rounds are not this loop's rounds (`within-emit-fn`).
              :within-run     r
              (report/apply-event r (record->event rec) nil)))
          report rs))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :map]]}
  opened-report
  "The report loop stream `k` opened with — its target and identity, before any round — or nil
   when it holds none. Reads one record. Throws when the core cannot be reached."
  [k]
  (let [r (first (records/loop-records k {:from 1 :to 1}))]
    (when (#{:report-opened :report-final} (:kind r)) (:report r))))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :map]]}
  read-report
  "The report loop stream `k` folds to, or nil when it holds none. Throws when the core cannot be
   reached."
  [k]
  (fold-records nil (records/loop-records k)))

(defn ^{:malli/schema [:=> [:cat :any :map] [:maybe :map]]}
  run-report
  "The report review run `ref` (`{:run-id :within-run}`, as a ledger entry names its run) of
   `project` folds to in the core, or nil when the core holds none. A run nested in another — a
   baseline re-survey inside a design review, `:within-run` naming that review — has no stream of
   its own: its report is its own `:within-run` records on the enclosing run's stream, folded
   alone. Every reader of what a run did by the run a ledger entry names goes through here, so a
   nested run reads as one. Throws when the core cannot be reached."
  [project {:keys [run-id within-run]}]
  (if within-run
    (fold-records nil (->> (records/loop-records (records/loop-key project (str within-run)))
                           (filter #(and (= :within-run (:kind %)) (= (str run-id) (str (:run-id %)))))
                           (map :record)))
    (read-report (records/loop-key project (str run-id)))))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :map]]}
  nested-report
  "Run `run-id` when it ran inside another review loop (`records/within-run`), as `{:within-run
   <the enclosing run's id> :report <its own events folded alone>}` — what `run-report` reads by a
   ledger entry's `{:run-id :within-run}`, found by the run's id alone — or nil when no loop holds
   it. Throws when the core cannot be reached."
  [run-id]
  (when-let [[k events] (records/within-run run-id)]
    {:within-run (or (get-in (records/loop-of k) [:loop :run-id]) k)
     :report     (fold-records nil events)}))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] [:maybe :map]]}
  round-progress
  "How far a running round has got, read off the report it keeps as it goes:
   {:round n :phase <keyword or nil> :findings n}, or nil for a report with no
   round yet.

   The loop computes it as it folds each event and writes it to its stream as a :progress record
   whenever it moves, which is what a board row reads. Both loops share the report's outline — rounds, each a sequence of phases — so one reading serves both.
   `:findings` counts what the CURRENT round's judging phase raised (`review`
   for a diff review, per layer; `judge` for a record round), which is what the
   rest of that round is working through. `:phase` is the one still running, nil
   between phases. While a diff review's judging is still running, `:judged` of
   `:of` layers have been read, so a count of nothing so far is not mistaken for
   a clean round."
  [report]
  (when-let [r (last (:rounds report))]
    (let [phases (:phases r)
          judged (filter #(#{"review" "judge"} (:phase %)) phases)
          open   (first (filter #(and (= "running" (:status %)) (seq (:layers %))) judged))]
      (cond->
       {:round    (:round r)
        :phase    (some #(when (= "running" (:status %)) (keyword (:phase %))) phases)
        :findings (+ (reduce + (for [p judged
                                     l (:layers p)
                                     :let [n (:findings l)]
                                     :when (number? n)]
                                 n))
                     (reduce + (for [p judged
                                     :let [f (:findings p)]
                                     :when (sequential? f)]
                                 (count f))))}
        open (assoc :judged (count (filter #(number? (:findings %)) (:layers open)))
                    :of     (count (:layers open)))))))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  within-emit-fn
  "Build the emit fn of a loop run inside `report-atom`'s loop — a baseline re-survey inside a
   design review, which is part of that review's run and opens no stream of its own: answers
   (fn [nested-run-id event]) appending each event to this loop's stream as a `:within-run` record
   naming the nested run that emitted it. This loop's report does not fold them, since folding
   them in would renumber both runs' rounds."
  [report-atom]
  (let [sink (sink-of report-atom)]
    (fn [nested-id event]
      (sink-append! sink {:kind :within-run :run-id (str nested-id) :record (event->record event)}))))

(defn ^{:malli/schema [:=> [:cat :any :any :boolean [:? :any]] :any]}
  emit-fn
  "Build the emit fn: fold event → atom, append it to the loop's stream, and in plain mode print
   a narration line.

   Serialized, because emit is not called only from the engine's thread: the
   review stage fans out and each target reports as it finishes, and the
   shutdown hook emits the interrupt from a thread of its own. The lock keeps the
   stream's records in the order the events were folded, and plain-mode
   narration from tearing across lines.

   Folds the value `swap!` returned rather than re-dereferencing: the atom may
   already hold a newer report, and an event's own line should describe the
   report that event produced."
  ([report-atom clock plain?]
   (emit-fn report-atom clock plain? (sink-of report-atom)))
  ([report-atom clock plain? sink]
   (let [lock (Object.)
         seen (volatile! nil)]
     (fn [event]
       (locking lock
         (let [r (swap! report-atom report/apply-event event clock)
               p (round-progress r)]
           (sink-append! sink (event->record event))
           (when (and p (not= p @seen))
             (vreset! seen p)
             (sink-append! sink {:kind :progress :progress p}))
           ;; Sent from the shutdown hook, after which nothing runs that would wait for it: the
           ;; record is waited for here, or the stream is left reading as a crash.
           (when (= :run-interrupted (:event event))
             (when-let [flush (some-> sink deref :flush)]
               (flush interrupt-flush-ms)))
           (when plain?
             (when-let [line (render/plain-line r event)]
               (println line)))))))))

(defn ^{:malli/schema [:function [:=> [:cat :any :any [:=> [:cat] :any]] :any]
                         [:=> [:cat :any :any [:maybe [:=> [:cat] [:maybe :map]]] [:=> [:cat] :any]] :any]]}
  recording-interruption
  "Run `f` with this run recorded as `interrupted` if the JVM is stopped while it
   is still going.

   SIGINT runs shutdown hooks and a review loop already installs one to reap the
   agents it launched, so the commonest way a person stops a loop is a moment
   nido's own code is running. That is the only moment the report can still be
   written from, and writing it is what tells a stopped run apart from a crashed
   one: a report left saying `running` is the shape a crash leaves, so the next
   claimant settles it as an orphan and queues an analysis session to read a run
   that has nothing to say.

   Emitted rather than written directly, so the hook's write is serialized with
   the engine's own events and reaches the stream the same way — see
   `emit-fn`. The event is a no-op for a run that already ended, and only
   stamps one stopped mid-repair — see `report/stamp-interrupt` — so the
   bracket does not have to be tight.

   `emit` and `clock` are this run's; `f` is the run. `note`, when given, is
   called on the hook's thread and returns keys merged into the event — what the
   stopped run left outside the report, read while the process can still read
   it. A note that throws is dropped, never the interrupt."
  ([emit clock f] (recording-interruption emit clock nil f))
  ([emit clock note f]
   (nprocess/with-exit-note
    #(emit (merge (when note (try (note) (catch Exception _ nil)))
                  {:event :run-interrupted :at (str (clock))}))
    f)))

;; Terminal geometry -------------------------------------------------------
;;
;; The live block is repainted by moving the cursor UP over the rows the last
;; frame occupied, so the frontend has to know how many rows that was — which
;; means knowing how wide and how tall the terminal is. Every fact about the
;; viewport lives in this section; `render` stays a pure projection to text and
;; knows nothing about the window it lands in.

(defn ^{:malli/schema [:=> [:cat] :map]}
  tty-size
  "The terminal's `{:cols n :rows n}`, or nil when there is no tty to ask.

   `stty` rather than JLine, which babashka does bundle: building a JLine system
   terminal writes its own capability probes (`ESC[6n` and friends) to the very
   stdout the live block owns, and they surface as garbage mid-frame. `stty`
   reads the kernel's window size and writes nothing.

   Reads `/dev/tty` rather than stdin, so a piped stdin still measures the
   terminal the block is being painted on."
  []
  (try
    (let [{:keys [exit out]} (process/shell {:out :string :err :string :continue true}
                                            "sh" "-c" "stty size < /dev/tty")]
      (when (zero? exit)
        (let [[rows cols] (keep parse-long (str/split (str/trim out) #"\s+"))]
          (when (and rows cols (pos? rows) (pos? cols))
            {:cols cols :rows rows}))))
    (catch Exception _ nil)))

(defn- truncate
  "`line` cut to fit a `cols`-wide terminal, marked where it was cut.

   Stops one column short of the edge on purpose. A line that fills the last
   column leaves the cursor there with a wrap pending rather than on the next
   row, and terminals differ on whether the newline that follows consumes that
   pending wrap or spends a fresh row. A column of clearance makes one printed
   line exactly one terminal row everywhere, which is the equality this whole
   section exists to hold."
  [line cols]
  (let [width (max 1 (dec cols))]
    (if (<= (count line) width)
      line
      (str (subs line 0 (max 0 (dec width))) "…"))))

(defn ^{:malli/schema [:=> [:cat :string :map] :string]}
  fit
  "`s` bounded to a `cols` x `rows` viewport, so that its line count is exactly
   the number of terminal rows it will occupy.

   That equality is the contract `repaint!` rests on, and nothing else enforces
   it: the repaint moves the cursor up by the line count of the frame it painted
   last, so a frame with a line that WRAPPED leaves a row it cannot reach, and a
   frame TALLER than the window leaves rows the cursor cannot climb back to at
   all (`ESC[nA` stops at the top of the screen). Either way the cursor lands
   inside the old block, the clear below it spares that block's head, and the
   next frame prints under its own remains — eight times a second, for the rest
   of the run.

   What survives a frame that is too tall: the first line, because it names the
   run, and the newest lines, because they are the ones still moving. What goes
   is the middle. The cut prefers a blank line, so a round is dropped whole
   rather than beheaded, and `unit` names what was dropped when it lands on one.

   Tabs are spent as spaces before anything is measured — a phase renders its
   error verbatim, tool output carries tabs, and a tab is one character of a
   count and up to eight columns of a row.

   `cols`/`rows` absent — no tty to measure — returns `s` untouched: with no
   viewport there is no bound to apply, and the unbounded frame is what this
   printed before."
  [s {:keys [cols rows unit] :or {unit "line"}}]
  (if-not (and cols rows)
    s
    (let [lines  (mapv #(truncate % cols)
                       (str/split-lines (str/replace s "\t" "    ")))
          ;; The block AND the row its trailing newline leaves the cursor on
          ;; both have to be on screen, or the next cursor-up starts from a row
          ;; that has already scrolled away.
          budget (max 1 (dec rows))]
      (cond
        (<= (count lines) budget)
        (str/join "\n" lines)

        ;; Too small to hold a head, a marker and anything worth reading: the
        ;; newest rows alone say more than a header over an elision notice.
        (< budget 4)
        (str/join "\n" (take-last budget lines))

        :else
        (let [floor   (- (count lines) (- budget 2))
              ;; The first blank line at or after the floor, so the kept tail
              ;; starts on a block boundary. None there means an unbroken run of
              ;; lines, and the floor stands.
              cut     (or (first (filter #(str/blank? (nth lines (dec %)))
                                         (range floor (count lines))))
                          floor)
              dropped (subvec lines 1 cut)
              blocks  (count (filter str/blank? dropped))
              [n u]   (if (pos? blocks) [blocks unit] [(count dropped) "line"])]
          (str/join "\n" (into [(first lines)
                                (truncate (str "  … " n " earlier " u
                                               (when (not= 1 n) "s"))
                                          cols)]
                               (subvec lines cut))))))))

;; ANSI helpers ------------------------------------------------------------
(def ^:private esc "")
(def ^:private hide-cursor (str esc "[?25l"))
(def ^:private show-cursor (str esc "[?25h"))
(defn- cursor-up [n] (str esc "[" n "A"))
(def ^:private clear-down (str esc "[0J"))

(defn- repaint!
  "Reprint the live block in place: move the cursor up the lines printed last
   frame, clear downward, print the new frame. Returns the new line count.

   The line count is a count of ROWS only because `fit` has already bounded `s`
   to the viewport. Print an unfitted frame through here and every line that
   wraps is a row this undercounts."
  [s last-lines]
  (let [lines (inc (count (re-seq #"\n" s)))]
    (print (str (when (pos? last-lines) (cursor-up last-lines))
                clear-down s "\n"))
    (flush)
    lines))

(def ^:private geom-poll-ms
  "The floor under `watch-resizes!` — how long a resize can go unnoticed if the
   signal never arrives. Slow, because SIGWINCH is what normally catches one and
   this only has to stop a missed signal from lasting the whole run."
  2000)

(defn- watch-resizes!
  "Set `flag` whenever the terminal is resized. Returns a fn that puts the
   previous handler back.

   Worth a signal rather than a poll alone: every frame painted at a width the
   terminal no longer has is a frame whose lines wrap and whose repaint
   therefore misses, so a poll interval is not a delay in noticing a resize, it
   is a run of broken frames — and dragging a window edge produces a resize
   every few milliseconds. SIGWINCH costs one measurement per actual resize and
   makes the window at most one frame wide.

   Not every platform delivers it and nothing here is load-bearing, so a failure
   to install is silent and the caller's poll stands as the floor."
  [flag]
  (try
    (let [sig  (sun.misc.Signal. "WINCH")
          prev (sun.misc.Signal/handle
                sig (reify sun.misc.SignalHandler
                      (handle [_ _] (reset! flag true))))]
      #(try (sun.misc.Signal/handle sig prev) (catch Throwable _ nil)))
    (catch Throwable _ (fn []))))

(defn- animate!
  "Spin until `running?` is false, repainting `(frame-fn now)` at ~8 fps.
   Returns the final line count so the caller can erase what it left on screen.

   Takes a frame FN rather than a report, because what is being watched is not
   always a review: the spinner and the elapsed clock have to keep moving while
   one stage blocks for minutes, and that is true of any pipeline. The frame is
   the only part that knows which one.

   Re-measures the terminal when `resized` says so and periodically regardless,
   because the window can be resized under a run that lasts an hour. A new
   geometry also RETIRES the row count: those rows were laid out at the old
   width and the terminal has reflowed them since, so no number reaches the old
   block's top any more. The frame therefore starts a new block below the old
   one — one stale copy per resize, which is the price of not writing over rows
   that can no longer be located."
  [frame-fn running? clock geom-fn unit resized]
  (loop [last-lines 0 geom nil measured-at 0]
    (let [now    (System/currentTimeMillis)
          due?   (or (compare-and-set! resized true false)
                     (>= (- now measured-at) geom-poll-ms))
          geom'  (if due? (geom-fn) geom)
          moved? (and (some? geom) (not= geom' geom))
          n      (repaint! (fit (frame-fn (clock)) (assoc geom' :unit unit))
                           (if moved? 0 last-lines))]
      (if @running?
        (do (Thread/sleep 120)
            (recur n geom' (if due? now measured-at)))
        n))))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  with-live-frame
  "Animate `frame-fn` while `(f)` runs, then erase the live block and give the
   cursor back. Returns whatever `(f)` returned.

   The erase is why this owns the ANSI rather than leaving it to callers: the
   last painted frame is still on screen when the loop stops, and every caller
   wants to print something over it. Doing that means knowing how many rows the
   last frame occupied, which only the render loop knows.

   Plain mode animates nothing and erases nothing — there is no cursor to move
   and no frame to erase — so `(f)` simply runs. Pass :plain? to force a mode;
   omit it to auto-detect.

   `:elided-unit` names what one blank-line-separated block of the frame is, for
   the notice `fit` leaves when the frame outgrows the window. `:geom-fn` is the
   seam over `tty-size`, injected the way `:clock` is so a test can pin a
   viewport."
  [{:keys [frame-fn clock geom-fn elided-unit] :as opts
    :or   {clock #(Instant/now) geom-fn tty-size elided-unit "line"}} f]
  (let [plain (if (contains? opts :plain?) (:plain? opts) (plain?))]
    (if plain
      (f)
      (let [running? (atom true)
            resized  (atom false)
            unwatch  (watch-resizes! resized)
            thread   (future (animate! frame-fn running? clock geom-fn
                                       elided-unit resized))]
        (print hide-cursor) (flush)
        (try
          (f)
          (finally
            (reset! running? false)
            ;; The handler is process-global, so it goes back before anything
            ;; else — nothing after this run should still be hearing about
            ;; resizes on our behalf.
            (unwatch)
            (let [last-lines (try @thread (catch Exception _ 0))]
              (print (str (when (pos? (long last-lines)) (cursor-up last-lines))
                          clear-down show-cursor))
              (flush))))))))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  follow!
  "Paint someone else's run until its loop stream ends, then return the status it ended with.

   The whole of joining a live review, and it costs almost nothing because two
   things were already true: the holder appends every event to its loop stream
   (`:loop-key`), and `render` is a pure projection of a report. So a follower is
   the same animator over a different frame source — this process folds the
   stream the holder is writing and paints the holder's own frame.

   WHICH frame comes from the caller as `:render-fn` (report → now → string),
   because the projection is not one function. A record loop paints itself with
   `render/record-frame` and its report carries no diff-review target, so
   following one through the default frame heads it `base nil` and puts its
   judge and amend phases through a renderer that says nothing about a verdict
   or an amendment: the holder's report in somebody else's frame, which is the
   one thing following was for.

   It WRITES NOTHING. Not the report, not the ledger, not the claim. A follower
   that touched any of them could damage a run it does not own, and the run is
   the thing a follower came to protect.

   STOPS WHEN THE STREAM ENDS, and on nothing a caller says while it is open: a
   holder that dies leaves its stream unended, and the status a joiner answers
   is the one it ends with once `reconcile` settles it — `:abandoned` among them
   — so no claim lapsing, no process going, ends the following. `stop?` is asked
   only while the core holds no stream of that key at all: a holder that took its
   claim and died before opening one leaves nothing to follow, and `stop?` says
   whether it is gone — answering `:detached` only when the stream, read again after it
   said so, is still absent. While the core cannot be read the
   follower keeps waiting. Asked on a timer, since an open stream has no event
   for its end. Interrupting the follower unwinds through the animator's own
   `finally`, so the screen is restored and the holder never learns it was
   watched."
  [{:keys [loop-key stop? clock poll-ms geom-fn render-fn] :as opts
    :or   {clock #(Instant/now) poll-ms 400 render-fn render/frame}}]
  (let [;; A loop stream is read as it grows: only the records past the last one folded.
        folded   (atom {:report nil :seq 0})
        read!    (fn []
                   (try (let [{report :report n :seq} @folded
                              rs (records/loop-records loop-key {:from (inc n)})]
                          (when (seq rs)
                            (reset! folded {:report (fold-records report rs) :seq (:seq (peek rs))}))
                          (:report @folded))
                        (catch Exception _ (:report @folded))))
        frame-fn (fn [now]
                   (if-let [r (read!)]
                     (render-fn r now)
                     "  waiting for the run to report …"))]
    (with-live-frame
      (cond-> {:frame-fn frame-fn :clock clock}
        geom-fn                  (assoc :geom-fn geom-fn)
        ;; Passed through rather than re-detected, the seam :geom-fn already is
        ;; and for the same reason: a test pins the animated path, and live it
        ;; auto-detects exactly as every other frame here does.
        (contains? opts :plain?) (assoc :plain? (:plain? opts)))
      (fn []
        ;; Every answer is read off the stream, :detached included: it is answered only by a read
        ;; made AFTER `stop?` said the holder is gone, since between a read finding no stream and
        ;; `stop?` the holder can open its stream, end it and let go of its claim.
        (loop [gone? false]
          (let [lp (try (records/loop-of loop-key) (catch Exception _ ::unread))]
            (cond
              (and (map? lp) (:closed? lp)) (keyword (name (:status lp)))
              (and (nil? lp) gone?)         :detached
              (and (nil? lp) stop? (stop?)) (recur true)
              :else (do (Thread/sleep (long poll-ms)) (recur false)))))))))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  with-live-display
  "Run (f emit) under the review report's live frame, then print the final
   summary over it. Pass :plain? to force a mode; omit it to auto-detect via the
   `plain?` fn. (Local is named `plain` so it never shadows the `plain?`
   namespace fn.)

   `final` re-renders the live frame as its own static head, which is exactly
   why with-live-frame erases the live one first — otherwise the round block
   prints twice.

   The summary prints from a `finally`, so a run that throws still leaves the
   report on screen: what a review found before it died is the most useful thing
   there is at that moment. A run that is STOPPED unwinds through no `finally`
   at all, so what it leaves behind is the report — see `recording-interruption`.

   `final` is printed WHOLE, never fitted. It is printed once over an erased
   screen and never repainted, so nothing depends on its height, and a review
   that ran fourteen rounds must still be able to report all fourteen.

   `:geom-fn` is passed through for tests; live it defaults to `tty-size`."
  [{:keys [report-atom clock geom-fn sink] :as opts
    :or   {clock #(Instant/now) geom-fn tty-size}} f]
  (let [plain (if (contains? opts :plain?) (:plain? opts) (plain?))
        emit  (emit-fn report-atom clock plain (or sink (sink-of report-atom)))]
    (try
      (with-live-frame {:frame-fn    #(render/frame @report-atom %)
                        :clock       clock
                        :plain?      plain
                        :geom-fn     geom-fn
                        ;; The review frame separates rounds with a blank line,
                        ;; so a dropped block is a dropped round.
                        :elided-unit "round"}
        #(recording-interruption emit clock (fn [] (f emit))))
      (finally
        (println (render/final @report-atom))))))
