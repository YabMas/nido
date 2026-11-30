(ns tasks.nido-ticket
  "bb task entry points for the per-ticket triage record (the skill's interface)."
  (:require
   [clojure.pprint :as pprint]
   [nido.coordinator.lane.facets :as facets]
   [nido.coordinator.report :as report]
   [nido.coordinator.record.tickets :as tickets]
   [nido.coordinator.view.tickets :as tickets-view]
   [nido.coordinator.record.workstream :as workstream]
   [nido.review.tree :as tree]
   [nido.platform.task-args :as task-args]
   [nido.coordinator.work :as work]))

(defn- project-kw [opts] (keyword (or (:project opts) "brian")))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  exit!
  "Redefable wrapper around System/exit (matches the exit-test convention used
   elsewhere in tasks.* — see tasks.nido-transcribe / tasks.nido-notion-preprocess-cmd)
   so tests can capture the exit code without killing the test JVM."
  [code]
  (System/exit code))

(def ^:private raw-string-keys
  "Kwarg keys whose values must be passed through verbatim — URLs and titles
   may contain EDN-significant characters (e.g. `[Login] crash` parses as a
   vector without this guard)."
  #{:url :title})

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  open-cmd
  "bb nido:ticket:open :project <p> :br BR-#### :page <id> :url <u> :title <t> :opened-by <kw>"
  [& args]
  (let [[_ o] (task-args/split-args args raw-string-keys)]
    (tickets/open! (project-kw o) (str (:br o))
                   {:notion-page-id (str (:page o))
                    :url (str (:url o))
                    :title (str (:title o))
                    :opened-by (some-> (:opened-by o) keyword)
                    :notion-last-edited-at (some-> (:edited o) str)})
    (println "opened" (:br o))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  complete-cmd
  "bb nido:ticket:complete :project <p> :br BR-#### — accept the ticket's newest verdict, or the
   ticket as reported when it has none. A :status or :disposition passed by an older caller is
   ignored: what the person decided is the acceptance. (Off-radar tickets use
   nido:ticket:dismiss.)
   Refreshes the workstream's classification facets from Notion right after the
   verdict lands — triage is where a ticket gets its right Type / App Domain."
  [& args]
  (let [[_ o] (task-args/split-args args)
        project (project-kw o)
        br      (str (:br o))]
    ;; A verdict a person took in the session is accepted as surely as one taken at the gate:
    ;; complete! records the acceptance on the ticket's ledger.
    (tickets/complete! project br)
    (facets/refresh-for-ticket! project br)
    (println "completed" br (:status o))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  dismiss-cmd
  "bb nido:ticket:dismiss :project <p> :br BR-#### (or positional BR-####)
   Take a ticket off the triage radar (status :dismissed). Skipped by
   auto-re-triage; creates the record if the ticket was never triaged."
  [& args]
  (let [[pos o] (task-args/split-args args)
        br      (str (or (:br o) (first pos)))]
    (tickets/dismiss! (project-kw o) br)
    (println "dismissed" br)))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  append-cmd
  "bb nido:ticket:append :project <p> :br BR-#### :kind <kw> :session <s> :run-id <r> :file <path>
   Reads entry body from :file. A :triage body must be valid TriageReport EDN —
   a malformed report is rejected (non-zero exit + explain) so the skill retries.
   Writes land on the workstream's ledger (the one canonical store), found-or-
   created by the BR-#### ref. A :baseline is stamped with the revision it surveys
   (`nido.review.tree/stamp-survey`), and rejected when none can be read."
  [& args]
  (let [[_ o] (task-args/split-args args)]
    (try
      (let [project (project-kw o)
            kind    (keyword (:kind o))
            entry   {:kind kind :session (str (:session o)) :run-id (str (:run-id o))}
            body    (slurp (str (:file o)))
            path    (if (= :baseline kind)
                      ;; A survey names the revision it describes, read where it was written.
                      (let [ws-id (:id (workstream/find-or-mint-by-ref! project (str (:br o))))]
                        (workstream/append-entry! project ws-id entry
                                                  (tree/stamp-survey project ws-id (System/getProperty "user.dir") body)))
                      (workstream/append-to-ref! project (str (:br o)) entry body))]
        (println "appended at seq" path))
      (catch Exception e
        (binding [*out* *err*]
          (println "append rejected:" (ex-message e))
          (when-let [ex (:explain (ex-data e))] (println (pr-str ex))))
        (System/exit 1)))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  report-cmd
  "bb nido:ticket:report :project <p> :br <key> — print the latest triage report as
   markdown (the skill prints this into chat and reads :notion-writes from it)."
  [& args]
  (let [[_ o] (task-args/split-args args)]
    (println (report/report->markdown
              (tickets/latest-triage-report (project-kw o) (str (:br o)))))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  show-cmd
  "bb nido:ticket:show :project <p> :br BR-#### — pretty-print meta.edn."
  [& args]
  (let [[_ o] (task-args/split-args args)]
    (pprint/pprint (tickets/read-meta (project-kw o) (str (:br o))))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  list-cmd
  "bb nido:tickets:list [:status <kw>]
   List ticket records grouped by lifecycle stage. The 'Ready to implement'
   group (:triaged) is what you promote next. Optional :status narrows to one."
  [& args]
  (let [[_ o] (task-args/split-args args)
        all   (cond->> (tickets-view/read-all-tickets)
                (:status o) (filter #(= (keyword (str (:status o))) (:status %))))
        g     (tickets-view/grouped-tickets all)]
    (doseq [[label k] [["Ready to implement" :ready]
                       ["In progress"        :in-progress]
                       ["Dismissed"          :dismissed]]
            :let  [ts (get g k)]
            :when (seq ts)]
      (println (str "── " label " (" (count ts) ") ──"))
      (doseq [t ts] (println "  " (tickets-view/format-row t)))
      (println))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  apply-cmd
  "bb nido:ticket:apply :project <p> :br BR-#### — execute a parked triage's verdict via
   nido (work/apply!): reads the typed report from the ledger and writes Notion (Ball
   Holder + App Domain, deep properties + callout), then completes the record. Prints the
   decision; exits non-zero on :notion-failed or an unknown BR so the caller can retry."
  [& args]
  (let [[_ o] (task-args/split-args args)
        project (project-kw o)
        br      (str (:br o))]
    (if-let [w (workstream/find-by-ref-id project br)]
      (let [{:keys [decision error callout]} (work/apply! project (:id w))]
        (println "apply" br "->" (name decision) (when callout (str "(callout " (name callout) ")")))
        (when (= :notion-failed decision)
          (binding [*out* *err*] (println "Notion write failed:" (some-> error name)))
          (exit! 1)))
      (do (binding [*out* *err*] (println "no workstream for" br))
          (exit! 1)))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  conclude-cmd
  "bb nido:ticket:conclude :project <p> :br <slack-id> — carry out the workstream's concluded
   Slack proposal (work/conclude!): file its product page for verification and link it in the
   thread, or post its doubt to the owner — for a thread's verdict, once per proposed ticket, on
   each ticket's own workstream. The triage-slack skill's last step before parking.
   Prints the decision; exits non-zero on an error so the skill can report it."
  [& args]
  (let [[_ o] (task-args/split-args args)
        project (project-kw o)
        br      (str (:br o))]
    (if-let [w (workstream/find-by-ref-id project br)]
      (let [{:keys [decision error url link tickets]} (work/conclude! project (:id w))]
        (println "conclude" br "->" (name decision)
                 (str (when url (str " " url)) (when link (str " (link " (name link) ")"))))
        ;; A thread's verdict fans out: one line per ticket, each concluded on its own workstream.
        (doseq [t tickets]
          (println " " (:key t) "->" (name (:decision t))
                   (str (when (:url t) (str " " (:url t))) (when (:error t) (str " " (name (:error t))))
                        " (" (:ws-id t) ")")))
        (when (= :error decision)
          (binding [*out* *err*] (println "conclude failed:" (some-> error name)))
          (exit! 1))
        (when (some #(= :error (:decision %)) tickets)
          (binding [*out* *err*] (println "conclude: some tickets failed to file; their own gates retry"))
          (exit! 1)))
      (do (binding [*out* *err*] (println "no workstream for" br))
          (exit! 1)))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  promote-cmd
  "bb nido:ticket:promote :project <p> :br BR-#### (or positional BR-####)
   Start a triaged ticket: its workstream's unit opened in the core, which provisions its session.
   Exits non-zero (and starts nothing) when the ticket has no workstream or the core refuses."
  [& args]
  (let [[pos o] (task-args/split-args args)
        p       (project-kw o)
        br      (str (or (:br o) (first pos)))
        w       (workstream/find-by-ref-id p br)
        res     (if w (work/set-stage! p (:id w) :in-progress) {:decision :no-workstream})]
    (if (= :promoted (:decision res))
      (println "started" br "on" (:id w))
      (do (println "refused" br "—" (pr-str (or (:because res) (:decision res))))
          (System/exit 3)))))
