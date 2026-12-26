(ns tasks.nido-workstream
  "bb-task entry points for the workstream ledger: append an entry, advance the
   stage, close a workstream. Resolves the target workstream by id or by Notion
   external ref (BR-####). Used by the triage skill's dual-write and by humans."
  (:require
   [cheshire.core :as json]
   [clojure.edn :as edn]
   [clojure.string :as str]
   [nido.coordinator.lane.pipeline :as pipeline]
   [nido.coordinator.view.workstreams :as wsv]
   [nido.coordinator.report :as report]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.record.records :as records]
   [clojure.pprint :as pprint]
   [nido.core.client :as core-client]
   [nido.core.domain :as d]
   [nido.core.provision :as provision]
   [nido.coordinator.record.clock :as clock]
   [nido.session.change :as change]
   [nido.coordinator.record.fork :as fork]
   [nido.review.merge :as unit-merge]
   [nido.platform.launch :as launch]
   [nido.platform.project]
   [nido.platform.task-args :as task-args]
   [nido.review.cwd :as rcwd]
   [tasks.nido-envision :as nido-envision]
   [nido.coordinator.work :as work]
   [nido.coordinator.work.core :as wcore]
   [nido.core.domain :as d]
   [nido.coordinator.lane.landing :as landing]
   [babashka.fs :as fs]
   [tasks.nido-attach :as attach])
  (:import (java.nio.file Files)
           (java.security MessageDigest)
           (java.util Base64)))

(defn- resolve-ws-id
  "Workstream id from opts: explicit :ws-id, or :ref resolved via find-by-ref
   (:notion adapter). Throws when neither resolves."
  [{:keys [project ws-id ref]}]
  (let [p (keyword project)]
    (or ws-id
        (some-> (and ref (ws/find-by-ref p :notion ref)) :id)
        (throw (ex-info "Cannot resolve workstream — pass :ws-id or a known :ref"
                        {:project project :ref ref})))))

(defn- resolve-run
  "The core key of the run a verb acts for: explicit :run (a run id) of :project, else the run the
   turn calling it runs in (`NIDO_CORE_WORK`). Exits when neither names one — these verbs record
   what a run did, and a person's shell is no run."
  [{:keys [project run]}]
  (or (when run (core-client/unit-of-work-key (keyword project) (str run)))
      (not-empty (System/getenv "NIDO_CORE_WORK"))
      (do (println "No run — pass :run <run-id>, or call this from the run's own turn (NIDO_CORE_WORK)")
          (System/exit 2))))

(def ^:private raw-string-keys
  "Kwarg keys whose values must reach us verbatim. An entry body for a typed
   kind IS EDN, and parse-token would read it into a map — leaving entry-payload
   holding a map where it expects the string it is about to parse. The symbol
   carve-out rescues prose; nothing rescues a leading brace."
  #{:content})

(defn- owed-lines
  "What the amendment of the goal at `goal-seq` still owes its unit, as attach words it."
  [project ws-id goal-seq]
  (attach/amendment-lines (pipeline/amendment-owed project ws-id goal-seq)))

(defn- refusal-lines
  "What a refusal of a record over a replaced goal leaves that record's unit owing, or []. Asked
   of the refused record's own unit, through the replaced goal the refusal carries, and never of
   the position — which may be held by another unit's survey, or by a blocker."
  [opts e]
  (if (:amendment (ex-data e))
    (owed-lines (keyword (:project opts)) (resolve-ws-id opts) (:seq (ex-data e)))
    []))

(def ^:private screenshot-mimes
  {"png" "image/png" "jpg" "image/jpeg" "jpeg" "image/jpeg" "webp" "image/webp" "gif" "image/gif"})

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  screenshot-add*
  "Keep the screenshot file :file through record-workstream's `keep-screenshot!`, and
   answer the digest a :qa-walk result names it by. Throws when the file is missing, is not an
   image by its extension, or its bytes were not kept."
  [{:keys [file]}]
  (let [f (some-> file str fs/file)]
    (when-not (and f (fs/regular-file? f))
      (throw (ex-info (str "No screenshot file at " (pr-str file) " — pass :file <path>") {:file file})))
    (let [ext  (some-> (fs/extension f) str/lower-case)
          mime (or (get screenshot-mimes ext)
                   (throw (ex-info (str "Not a screenshot by its extension: " (pr-str ext)
                                        " — one of " (str/join ", " (sort (keys screenshot-mimes))))
                                   {:file file})))
          bs   (Files/readAllBytes (.toPath ^java.io.File f))
          d    (apply str (map #(format "%02x" %) (.digest (MessageDigest/getInstance "SHA-256") bs)))
          kept (ws/keep-screenshot! {:mime mime :digest d :data (.encodeToString (Base64/getEncoder) bs)})]
      (if (and (string? kept) (ws/screenshot kept))
        kept
        (throw (ex-info (str "The screenshot was not kept: " (pr-str kept)) {:file file :kept kept}))))))

(defn- check-walk-screenshots!
  "Refuse a :qa-walk naming a screenshot digest no bytes are kept for — before
   anything is appended. The ledger cannot ask: the bytes are kept outside it."
  [kind body]
  (when (= :qa-walk kind)
    (let [r       (try (edn/read-string body) (catch Exception _ nil))
          missing (->> (:results r) (mapcat :screenshots) distinct
                       (remove ws/screenshot))]
      (when (seq missing)
        (throw (ex-info (str "The QA walk names screenshots nothing is kept for: "
                             (str/join ", " missing)
                             " — keep each with `bb nido:workstream:screenshot:add :file <path>`"
                             " and name the digest it prints")
                        {:missing (vec missing)}))))))

(defn- turn-env
  "This process's environment, which names the core turn it runs in."
  []
  (into {} (System/getenv)))

(defn- read-goal
  "The :intent record `body` holds, or nil when it is no map."
  [body]
  (let [r (try (edn/read-string body) (catch Exception _ nil))] (when (map? r) r)))

(defn- past-the-first?
  "Whether the :intent `body` joins a workstream that states a goal already: it replaces one
   (:supersedes) or stands beside it (:independent). The append refuses a later goal that says
   neither, and a first one that says either."
  [body]
  (let [r (read-goal body)] (boolean (or (:supersedes r) (:independent r)))))

(defn- answer-words
  "What answered operator ask `ask` was answered with, as [words …]; empty when `state` no longer
   says. The person's answer is read from what the conductor was told of it, waiting in its inbox or
   heard by one of its jobs, which names its ask. Else it is read from the calls the ask bound, and
   only from a job no other closed ask bound: a job keeps the newest resolution alone, so where two
   asks bound it, what it holds may be the other's answer."
  [state {:keys [id binds]}]
  (let [told   (some #(when (and (= :ask-answered (:kind %)) (= id (:ask %))) (:answer %))
                     (concat (vals (:inbox state)) (mapcat (comp vals :hears) (vals (:jobs state)))))
        shared (into #{} (comp (remove #(or (= id (:id %)) (= :open (:status %)))) (mapcat :binds))
                     (vals (:operator-asks state)))]
    (if (some? told)
      [told]
      (keep #(get-in state [:jobs % :resolution :answered]) (remove shared binds)))))

(defn- says-on-the-goal
  "How often the person had a say on the goal of workstream `ws-id`, whose core state is `state`: each
   ask they answered, blocker they answered, grant recorded in words and message they wrote that
   speaks of it (`report/names-goal?`), and every grant given there, a Land above all, which approves
   what the work is judged against. An answer whose words cannot be found counts. Nothing counted is
   ever taken away, so a higher number than an earlier one is a say since."
  [project ws-id state]
  (let [entries (fn [k] (keep #(ws/entry-at-seq project ws-id (:seq %))
                              (filter #(= k (:kind %)) (:entries (ws/read-ws project ws-id)))))
        n       (fn [pred xs] (count (filter pred xs)))]
    (+ (n (fn [{:keys [content] :as ask}]
            (when (and (= :answered (:status ask)) (not (d/machine-ask? ask)))
              (let [said (answer-words state ask)]
                (or (empty? said) (report/names-goal? content) (some report/names-goal? said)))))
          (vals (:operator-asks state)))
       (n #(and (= :person (:from %)) (report/names-goal? (:text %))) (:chat state))
       (n #(and (not= :nido (:by %))
                (or (report/names-goal? %)
                    (report/names-goal? (ws/entry-at-seq project ws-id (:blocker-seq %)))))
          (entries :blocker-answered))
       (n report/names-goal? (entries :grant))
       (:grant-seq state 0))))

(defn- agents-goal?
  "Whether the goal `body` replaces is an agent's to replace: one whose index row nido stamped as
   written by an agent and approved by nobody (`:unapproved`), the person having had no say on it
   since (`says-on-the-goal`). Any other — written by the person, approved by them, or not said
   whose — is the person's."
  [project ws-id body state]
  (let [n     (get-in (read-goal body) [:supersedes :seq])
        stamp (some #(when (and (= n (:seq %)) (= :intent (:kind %))) (:unapproved %))
                    (:entries (ws/read-ws project ws-id)))]
    (boolean (and stamp (<= (says-on-the-goal project ws-id state) (:said stamp 0))))))

(defn- goal-leave!
  "By whose leave the :intent `body` joins workstream `ws-id`: nil outside every turn the core runs,
   where it is the person's; {:by :granted} under the person's :intent grant, held by a unit whose
   turn this is, a workstream's first goal included; else {:by :agent :said n} — a workstream's first
   goal, or one replacing a goal that is the agent's own (`agents-goal?`), in a turn of that
   workstream — with how often the person had a say by then, left out when the core does not answer.
   Any other is refused: the work is judged
   against its goal, so moving one the person wrote or approved, or adding a second a design may
   serve instead, is theirs. A core that cannot say what they granted or answered admits no change."
  [project ws-id body env]
  (when (or (get env "NIDO_CORE_WS") (get env "NIDO_CORE_WORK"))
    (let [state  (try (wcore/state project ws-id) (catch Exception _ ::unanswered))
          own?   (= (wcore/ws-key project ws-id) (get env "NIDO_CORE_WS"))
          agents (fn [] (cond-> {:by :agent}
                          (not= ::unanswered state) (assoc :said (says-on-the-goal project ws-id state))))]
      (cond
        (and own? (get env "NIDO_CORE_UNIT") (contains? (:grants state) :intent)) {:by :granted}
        (not (past-the-first? body))                                              (agents)

        (and own? (= ::unanswered state))
        (throw (ex-info (str "This workstream states a goal already, and nido's core did not answer whether the "
                             "person approved it or granted another. Run it again in a minute.")
                        {:reason :core-unanswered}))

        (and own? (agents-goal? project ws-id body state)) (agents)

        :else
        (throw (ex-info (str "This workstream states a goal already, and it is the person's to change: they wrote or "
                             "approved it, or the record does not say whose it is. Replacing it (:supersedes), or "
                             "adding one beside it (:independent), takes their word. Ask them with nido's ask tool, "
                             "saying what would change and why.")
                        {:reason :goal-change-not-granted}))))))

(defn- goal-stamp
  "What the index row of an :intent appended by `leave` (`goal-leave!`) says of who wrote it: under
   :unapproved, that an agent did with no word of the person's, and how often they had a say by then.
   It is on the row and never in the goal's text, which the writer hands over: no writer sets it or
   leaves it out, and a reader that does not know it reads the goal as ever."
  [{:keys [by] :as leave}]
  (when (= :agent by) {:unapproved (into {:by :agent} (select-keys leave [:said]))}))

(defn- spend-intent-grant!
  "Spend the person's :intent grant on workstream `ws-id` once a unit's turn has appended the
   goal it wrote under it, the workstream's first included, at ledger seq `n`: one grant, one goal. `env` is the environment of
   the process appending. Outside a unit's turn on this workstream there is no grant to spend, and
   the core refuses where none is held. A core that does not answer leaves the grant held, and that
   is said."
  [project ws-id n env]
  (let [k (wcore/ws-key project ws-id)]
    (when (and (get env "NIDO_CORE_UNIT") (= k (get env "NIDO_CORE_WS")))
      (let [o (try (wcore/act! project ws-id {:command :spend-grant :grant :intent}
                               {:key (str "intent-grant/" k "/" n)})
                   (catch Exception e {:error (ex-message e)}))]
        (when (:error o)
          (binding [*out* *err*]
            (println "the intent is recorded, but its grant could not be spent:" (:error o))))))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  entry-add*
  "Append one entry. The body comes from :file when given, else :content — the
   same split nido:ticket:append makes, and for the same reason: a typed report
   is EDN, which does not survive a shell argument intact at any useful size.

   In a turn the core runs an agent writes the workstream's first :intent, and replaces one that is
   an agent's own, with no approval, and nido marks it so on its index row (`goal-stamp`); any other
   change of goal needs the person's :intent grant. One a unit writes while it holds that grant,
   the first included, carries no mark and spends it (`goal-leave!`). One that
   amends a goal something was already built on is followed by
   what the amendment still owes, so its author reads the whole chain at the
   append that started it rather than one refusal at a time."
  [{:keys [project kind content file] :as opts}]
  (let [p     (keyword project)
        ws-id (resolve-ws-id opts)
        k     (keyword (or kind "note"))
        body  (if file (slurp (str file)) (or content ""))
        _     (check-walk-screenshots! k body)
        env   (turn-env)
        leave (when (= :intent k) (goal-leave! p ws-id body env))
        n     (ws/append-entry! p ws-id (merge {:kind k} (goal-stamp leave)) body)]
    (when (= :intent k)
      (when (= :granted (:by leave)) (spend-intent-grant! p ws-id n env))
      (run! println (owed-lines p ws-id n)))
    n))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  stage-advance* [{:keys [project stage] :as opts}]
  (work/set-stage! (keyword project) (resolve-ws-id opts) (keyword stage)))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  close*
  "Close the workstream for the person, by their command to the core: its open units' goals
   retracted, then the workstream closed. :outcome done (the default) or dropped."
  [{:keys [project outcome] :as opts}]
  (let [r (work/core-resolve! (keyword project) (resolve-ws-id opts)
                              (if (= "done" (name (or outcome "done"))) :done :drop) nil)]
    (when (= :core-refused (:decision r))
      (throw (ex-info (str "The core refused the close — " (:because r)) r)))
    r))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  ref-add*
  "Stamp an external ref. For :adapter github this also files the :pr-opened
   ledger event (nido.coordinator.record.workstream/add-ref!), so :summary — the design-
   terms line nido cannot write for itself — belongs on this call, and so does
   :design, the seq of the design the published work was done under."
  [{:keys [project adapter id url title summary design] :as opts}]
  (ws/add-ref! (keyword project) (resolve-ws-id opts)
               (cond-> {:adapter (keyword adapter) :id id}
                 url   (assoc :url url)
                 title (assoc :title title))
               {:summary summary
                :design  (some-> design str parse-long)}))

(declare here)

;; ── The landing QA brief: the plan's sections, then what the walks of it recorded ───────────
;;
;; Rendered here, twice from one value — as the text `show*` prints and as the Notion callout body
;; `qa-notion*` prints for /land — so the two cannot say different steps, outcomes or notes. The
;; value is the work plane's `workstream-qa`: the QA reading, its plan and the QA report derived
;; from the walks the reading names.

(defn- brief-plan-sections
  "A :product plan's sections, in `docs/reference/qa-brief.md`'s order and headings, as
   [heading items] pairs, each item [:p|:numbered|:bulleted text]. A section the plan does not
   carry is left out. Before you start lists each role the plan declares with the state its account
   needs, then the plan's own prose, then — given `cast`, the newest counted walk's — the account
   that played each role; each step begins with the role it is performed as. A plan from before
   roles carries none of the three."
  [{:keys [what-changed before-you-start roles steps also-check not-in-change]} cast]
  (let [label (report/qa-role-labels roles)
        cast  (when (seq roles) (seq cast))
        bys   (concat (for [{:keys [id needs]} roles] [:bulleted (str "As " (label id) ": " needs)])
                      (when before-you-start [[:p before-you-start]])
                      (when cast
                        [[:p (str "In nido's walk: "
                                  (str/join "; " (for [{:keys [role account]} cast]
                                                   (str (get label role role) " was " account)))
                                  ".")]]))]
    (cond-> []
      what-changed        (conj ["What changed" [[:p what-changed]]])
      (seq bys)           (conj ["Before you start" (vec bys)])
      (seq steps)         (conj ["Steps" (mapv (fn [{:keys [role action expected]}]
                                                  [:numbered (str (when role (str "As " (get label role role) ": "))
                                                                  action " Expected: " expected)])
                                                steps)])
      (seq also-check)    (conj ["Also check" (mapv #(vector :bulleted %) also-check)])
      (seq not-in-change) (conj ["Not in this change" (mapv #(vector :bulleted %) not-in-change)]))))

(def ^:private outcome-words {:pass "Passed" :fail "Failed" :blocked "Blocked"})

(defn- walk-names
  "Each walk the report names, by seq, as the reader is told it — `Walk n`, numbered in the order
   they were recorded."
  [{:keys [walks earlier]}]
  (into {} (map-indexed (fn [i s] [s (str "Walk " (inc i))]))
        (sort (concat (map :seq walks) (map :seq earlier)))))

(defn- plural [n word] (str n " " word (when (not= 1 n) "s")))

(defn- step-result-line
  "A step's result as its numbered item reads — its outcome and the walk's note; its number is the
   step's own above."
  [{:keys [outcome note]}]
  (str (outcome-words outcome (some-> outcome name)) (when note (str " — " note))))

(defn- step-line
  "A step a walk did not pass, as the report names it under that walk — `Walk 1, step 2 — failed:
   the note`."
  [walk-name {:keys [n outcome note]}]
  (str walk-name ", step " n " — " (str/lower-case (outcome-words outcome (name outcome)))
       (when note (str ": " note))))

(defn- report-parts
  "The report's section, `Tested before landing`, as the parts both forms render:
   {:summary :walked [line …] :earlier [line …] :also-check <line|nil> :steps [step …]}."
  [{:keys [walks earlier also-check? tally steps] :as report}]
  (let [names (walk-names report)
        many? (< 1 (count walks))]
    {:summary    (str (:passed tally) " of " (plural (:of tally) "step") " passed, on "
                      (plural (count walks) "walk") " of the build that lands.")
     :walked     (vec (mapcat (fn [{:keys [seq note results]}]
                                (cons (str (when many? (str (names seq) ": "))
                                           (or note "no note was recorded."))
                                      (map #(step-line (names seq) %) results)))
                              walks))
     :earlier    (vec (mapcat (fn [{:keys [seq note results]}]
                                (cons (str (names seq) ", before the last change: "
                                           (or note "no note was recorded."))
                                      (map #(step-line (names seq) %) results)))
                              earlier))
     :also-check (when also-check? "The Also check items were not walked.")
     :steps      steps}))

(defn- brief-text
  "The landing brief as text, from `qa` — {:reading :plan :report}: under :passed the plan's
   sections followed by `Tested before landing`; under :not-applicable the one-line reason; under
   any other state nil, and no brief may be written."
  [{:keys [reading plan report]}]
  (case (:state reading)
    :passed
    (when (and (= :product (:surface plan)) report)
      (let [{:keys [summary walked earlier also-check steps]} (report-parts report)
            item (fn [[t text] i] (case t :numbered (str (inc i) ". " text) :bulleted (str "- " text) text))]
        (str/join "\n"
          (concat ["QA instructions" ""]
                  (mapcat (fn [[h items]] (concat [h] (map-indexed (fn [i it] (item it i)) items) [""]))
                          (brief-plan-sections plan (:cast report)))
                  ["Tested before landing" summary ""
                   "How it was walked"] (map #(str "- " %) walked) [""]
                  (when (seq earlier) (concat ["Earlier walks"] (map #(str "- " %) earlier) [""]))
                  (when also-check [also-check ""])
                  ["Step results"]
                  (for [{:keys [n screenshots] :as st} steps]
                    (str n ". " (step-result-line st)
                         (when (seq screenshots) (str " (" (plural (count screenshots) "screenshot") ")"))))))))
    :not-applicable
    (when (= :none (:surface plan))
      (str "QA instructions\n\nNothing a user sees changes: " (:reason plan)))
    nil))

;; ── …and as the Notion body /land sends ──────────────────────────────────────────────────────

(defn- runs
  "`text` as Notion rich-text runs, each under the 2000 characters one run may carry."
  ([text] (runs text nil))
  ([text annotations]
   (vec (for [chunk (map #(apply str %) (partition-all 1900 (str text)))]
          (cond-> {:type "text" :text {:content chunk}}
            annotations (assoc :annotations annotations))))))

(defn- block [t text & [children]]
  (let [k (case t :p "paragraph" :numbered "numbered_list_item" :bulleted "bulleted_list_item"
                  :heading "heading_3" :label "paragraph" :toggle "toggle")]
    {:object "block" :type k
     (keyword k) (cond-> {:rich_text (runs text (when (= :label t) {:bold true}))}
                   (seq children) (assoc :children (vec children)))}))

(defn ^{:malli/schema [:=> [:cat :string :string] [:or [:map [:id :string]] [:map [:error :string]]]]}
  upload-screenshot!
  "Upload the screenshot file at `path` to Notion as `name` with the `notion` CLI, and answer
   {:id <file-upload-id>}, or {:error <why>} — never a throw: a screenshot that does not upload is
   a line in the brief, not a failed brief."
  [path name]
  (try
    (let [{:keys [exit out err]} (launch/sh! {:timeout-ms 300000} ; an upload over the network
                                             "notion" "file" "upload" path "--name" name "-f" "json")]
      (if-not (zero? exit)
        {:error (let [e (str/trim (str err " " out))] (if (str/blank? e) (str "notion exited " exit) e))}
        (if-let [id (or (try (get (json/parse-string out) "id") (catch Exception _ nil))
                        (re-find #"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}" (str out)))]
          {:id id}
          {:error (str "no file upload id in: " (str/trim (str out)))})))
    (catch Exception e {:error (ex-message e)})))

(def ^:private mime-extensions
  {"image/png" "png" "image/jpeg" "jpg" "image/webp" "webp" "image/gif" "gif"})

(defn- screenshot-blocks
  "A step's screenshots as image blocks, each uploaded through `upload!` — or, for one that could
   not be, a line saying so in its place."
  [upload! screenshots]
  (vec (for [d screenshots
             :let [short (subs d 0 12)
                   shot  (ws/screenshot d)
                   up    (if-not shot
                           {:error "nothing is kept under its digest"}
                           (let [ext (get mime-extensions (:mime shot) "png")
                                 f   (fs/create-temp-file {:prefix (str "qa-" short "-") :suffix (str "." ext)})]
                             (try
                               (fs/write-bytes f (.decode (Base64/getDecoder) ^String (:data shot)))
                               (upload! (str f) (str short "." ext))
                               (finally (fs/delete-if-exists f)))))]]
         (if-let [id (:id up)]
           {:object "block" :type "image" :image {:type "file_upload" :file_upload {:id id}}}
           (block :p (str "Screenshot " short " could not be uploaded: " (:error up)))))))

(defn- brief-notion
  "The landing brief as the Notion block /land writes — the 🧪 `QA instructions` callout — from the
   same `qa` value `brief-text` renders, its screenshots uploaded through `upload!`; nil where no
   brief may be written. Inside the callout, after Not in this change: the `Tested before landing`
   heading, the summary line, How it was walked, Earlier walks, the Also check line, and a collapsed
   `Step results` toggle holding one numbered item per step with its screenshots nested under it."
  [{:keys [reading plan report]} upload!]
  (let [callout (fn [children]
                  {:object "block" :type "callout"
                   :callout {:icon {:type "emoji" :emoji "🧪"}
                             :rich_text (runs "QA instructions" {:bold true})
                             :children (vec children)}})]
    (case (:state reading)
      :passed
      (when (and (= :product (:surface plan)) report)
        (let [{:keys [summary walked earlier also-check steps]} (report-parts report)]
          (callout
           (concat
            (mapcat (fn [[h items]] (cons (block :heading h) (map (fn [[t text]] (block t text)) items)))
                    (brief-plan-sections plan (:cast report)))
            [(block :heading "Tested before landing")
             (block :p summary)
             (block :label "How it was walked")]
            (map #(block :bulleted %) walked)
            (when (seq earlier) (cons (block :label "Earlier walks") (map #(block :bulleted %) earlier)))
            (when also-check [(block :p also-check)])
            [(block :toggle "Step results"
                    (for [{:keys [screenshots] :as st} steps]
                      (block :numbered (step-result-line st) (screenshot-blocks upload! screenshots))))]))))
      :not-applicable
      (when (= :none (:surface plan))
        (callout [(block :p (str "Nothing a user sees changes: " (:reason plan)))]))
      nil)))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :string]]}
  qa-notion*
  "The Notion body of the workstream's landing QA brief, as JSON — the callout block /land writes,
   its screenshots uploaded — or nil when no brief may be written. :upload! stands in for
   `upload-screenshot!`."
  [{:keys [upload!] :as opts}]
  (let [[p ws-id] (here opts)]
    (some-> (brief-notion (work/workstream-qa p ws-id) (or upload! upload-screenshot!))
            (json/generate-string {:pretty true}))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  qa-notion
  "bb nido:workstream:qa:notion [:project <p> (:ws-id <id> | :ref BR-####)] — else the cwd's
   Print the Notion body of the landing QA brief, with its screenshots uploaded. Exits 2, saying
   why on stderr, when no brief may be written."
  [& args]
  (let [[_ opts] (task-args/split-args args)]
    (if-let [body (qa-notion* opts)]
      (println body)
      (let [{:keys [reading plan]} (apply work/workstream-qa (here opts))]
        (binding [*out* *err*]
          (println (str "none — QA reads " (name (:state reading))
                        (when-not plan ", and no QA plan cites its QA yardstick")
                        "; /land writes no brief")))
        (System/exit 2)))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  show* [{:keys [project] :as opts}]
  (let [p     (keyword project)
        ws-id (resolve-ws-id opts)
        w     (work/workstream p ws-id)]
    (if-not w
      (println "no such workstream:" ws-id)
      (do
        (println "ws-id:" ws-id)
        (println "stage:" (name (:stage w)) "·" (:label w))
        ;; What is happening in it right now, which the stage cannot say: a
        ;; workstream sits at :in-progress whether an agent is mid-round or
        ;; nothing has run against it for a week.
        (when-let [d (wsv/doing-label (:doing w))]
          (println "doing:" d))
        ;; Its QA, for any workstream and whatever entry is newest: the one reading, whether the
        ;; change is product-facing by the plan that reading stands on, and that plan.
        (let [wqa  (work/workstream-qa p ws-id)
              qa   (:reading wqa)
              plan (:plan wqa)]
          (println (str "qa: " (name (:state qa))
                        (when-let [d (:declaration qa)]
                          (str " (the registry's :qa " (pr-str (:value d)) " is not a QA it knows)"))
                        " · product-facing: "
                        (case (:surface qa) :product ":product" :none ":none" "unclassified")
                        (when (:plan qa) (str " · plan " (:plan qa)))
                        (when (seq (:walks qa)) (str " · walks " (str/join ", " (:walks qa))))))
          (when plan
            (println)
            (println (str "── QA plan (entry " (:plan qa) ") ──"))
            (println (report/report->markdown plan)))
          ;; The landing brief, rendered from that plan and what its walks recorded — the text of
          ;; what /land writes (`qa-notion`), or nothing.
          (println)
          (println "── landing QA brief ──")
          (println (or (brief-text wqa)
                       (str "none — QA reads " (name (:state qa))
                            (when-not plan ", and no QA plan cites its QA yardstick")
                            "; /land writes no brief"))))
        (when-let [idx (:entries w)]
          (println "ledger:")
          (doseq [{:keys [seq kind title]} idx]
            (println (format "  %2d  %-24s %s" seq (name kind) (or title "")))))
        (println)
        (println "── latest entry ──")
        ;; Asked for by name rather than taken off `w`: the pane opens no entry
        ;; unless its reader picks one (work/workstream), but this command's whole
        ;; contract is "the ledger, then the newest entry" — there is no reader here
        ;; to pick, so it names what it wants.
        (println (report/report->markdown (work/latest-report p ws-id)))))))

(def ^:private ref-raw-string-keys
  "Kwarg keys on `ref:add` that must reach us verbatim.

   A stack PR's title starts with `[n/N]` — /prepare-draft-pr mandates that
   shape — and parse-token reads `[2/2]` as a vector holding the ratio 2/2,
   i.e. `[1]`. The Workstream schema then rejects the whole record, so the
   stamp fails on exactly the PRs the stack path exists to stamp.

   The other three are prose-by-luck rather than by design: a URL and a
   sentence both start with something read-string returns as a symbol, and
   the symbol carve-out hands back the original string. Nothing rescues a
   leading bracket, brace, digit or quote — so the keys carrying free text
   say so instead of relying on their first character."
  #{:id :url :title :summary})

(defn- run*
  ([f args] (run* f args #{}))
  ([f args raw-keys]
   (let [[_ opts] (task-args/split-args args raw-keys)]
     (f opts)
     (println "ok"))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  entry-add
  "bb nido:workstream:entry:add :project <p> (:ws-id <id> | :ref BR-####)
     :kind <kw> (:file <path> | :content <str>)
   A typed kind's body is validated at the ledger boundary; a malformed one is
   rejected with its explain dump and a non-zero exit, so the emitting skill can
   fix and retry rather than reading a stack trace."
  [& args]
  (let [[_ opts] (task-args/split-args args raw-string-keys)]
    (try
      (println (entry-add* opts))
      (catch Exception e
        (binding [*out* *err*]
          (println "append rejected:" (ex-message e))
          (when-let [ex (:explain (ex-data e))] (println (pr-str ex)))
          (run! println (refusal-lines opts e)))
        (System/exit 1)))))
(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  screenshot-add
  "bb nido:workstream:screenshot:add :file <path>
   Keep a QA walk's screenshot under the nido home's QA screenshot root and print the digest a
   :qa-walk result names it by. Exits non-zero, saying why, when nothing was kept."
  [& args]
  (let [[_ opts] (task-args/split-args args #{:file})]
    (try
      (println (screenshot-add* opts))
      (catch Exception e
        (binding [*out* *err*] (println "screenshot not kept:" (ex-message e)))
        (System/exit 1)))))
(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  stage-advance [& args] (run* stage-advance* args))
(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  run-record*
  "Record what this run did: one record of :kind, its fields the EDN map in :file — a ledger
   entry's content of that kind, `:format` and all or without it. A `:closed` record needs no file:
   :outcome done, dropped or vetoed says how the run's work ended. Checked against the kind's
   schema before the core sees it; a refusal prints why."
  [{:keys [kind file outcome note] :as opts}]
  (let [k   (keyword (or kind (when outcome "closed")))
        rec (if file
              (-> (records/->record (assoc (edn/read-string (slurp (str file))) :format k)) (assoc :kind k))
              (cond-> {:kind k :outcome (keyword (or outcome "done")) :by :nido}
                note (assoc :note (str note))))
        n   (records/append-to-run! (resolve-run opts) rec)]
    (println "recorded" (name k) "at seq" n)))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  run-record-cmd [& args] (run* run-record* args #{:file :note}))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  settle-closed-cmd
  "bb nido:workstream:settle-closed [:project <p>] [:apply true] — list the workstreams the core
   holds closed with an ask still open on them, of `:project` or of every project of the clutch.
   With :apply true each is settled: its asks withdrawn and the turns waiting on them ended. It
   answers no ask and wakes nobody, and leaves one closed between phases as it is. Run again, it
   finds nothing to settle."
  [& args]
  (let [[_ {:keys [project] :as opts}] (task-args/split-args args)
        found   (vec (for [p (if project [(keyword (name project))] (map keyword (keys (nido.platform.project/list-projects))))
                           w (work/closed-with-asks p)]
                       (assoc w :project p)))
        {kept true owed false} (group-by (comp boolean :between-phases?) found)
        line    (fn [{:keys [project ws-id label questions]}]
                  (str (name project) "/" ws-id "  " label "\n    asks: " (str/join " | " questions)))]
    (println (str (count owed) " closed workstream(s) with an open ask"))
    (doseq [w owed] (println (line w)))
    (when (seq kept)
      (println (str (count kept) " left as they are, closed between phases"))
      (doseq [w kept] (println (line w))))
    (if-not (true? (:apply opts))
      (when (seq owed) (println "Nothing was changed. Pass :apply true to settle them."))
      (let [refused (doall (for [{:keys [project ws-id]} owed
                                 :let [r (work/settle-closed! project ws-id)]
                                 :when (not= :settled (:decision r))]
                             (str (name project) "/" ws-id ": " (:because r))))]
        (println (str "Settled " (- (count owed) (count refused))))
        (when (seq refused)
          (println (str "The core refused " (count refused)))
          (run! println refused)
          (System/exit 1))))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  close-cmd     [& args] (run* close* args))
(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  ref-add       [& args] (run* ref-add* args ref-raw-string-keys))
(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  bindings-cmd
  "`bb nido:workstream:bindings [:backfill true]`: print, per registered project, how many of its
   workstreams the core has bound to no recipe (`ws/unbound`); with `:backfill true`, bind them first
   to what the registry declares now (`ws/backfill-bindings!`), as the intake host does at its start."
  [& args]
  (let [[_ opts] (task-args/split-args args)]
    (doseq [p (sort (map name (keys (nido.platform.project/list-projects))))
            :let [p (keyword p)]]
      (when (= "true" (str (:backfill opts)))
        (let [{:keys [bound refused]} (ws/backfill-bindings! p)]
          (println "bindings ·" (name p) "bound" bound (if (pos? refused) (str "refused " refused) ""))))
      (let [u (ws/unbound p)]
        (println "bindings ·" (name p) (count u) "unbound" (str/join " " (take 5 u)))))))

(def ^:private settled-bands
  "The bands of work that is over or is not work, which the list leaves out unless asked."
  #{:done :dismissed})

(defn- list-line
  "One row as a line: id, band, who owes the next move — the person with the category they are
   needed in (`person:landing`) — what is underway, title."
  [row]
  (str/join "  "
            [(:ws-id row)
             (format "%-13s" (name (:stage row)))
             (format "%-19s" (let [{:keys [owed-by needs]} (:status row)]
                               (cond needs   (str "person:" (name needs))
                                     owed-by (name owed-by)
                                     :else   "-")))
             (format "%-28s" (or (wsv/doing-label (:doing row)) "-"))
             (:label row)]))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  list*
  "Print where each workstream of :project stands — its id, band, who owes the next move
   (`person` first: those wait on a person), what is underway and its title — one line each,
   and the count. Shows work that is not over; `:all true` adds the settled bands."
  [{:keys [project all]}]
  (let [rows (->> (work/list-workstreams (keyword project))
                  (remove #(and (not all) (settled-bands (:stage %))))
                  (sort-by (juxt #(if (:needs-you %) 0 1) #(or (:last-activity %) "")))
                  (partition-by :needs-you)
                  (mapcat #(sort-by :last-activity (fn [a b] (compare b a)) %)))]
    (doseq [r rows] (println (list-line r)))
    (println (str (count rows) " workstream(s), " (count (filter :needs-you rows)) " waiting on a person"))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  list-cmd [& args]
  (let [[_ opts] (task-args/split-args args)]
    (when-not (:project opts)
      (throw (ex-info "Missing :project <name>" {})))
    (list* opts)))

(defn- here
  "[project ws-id] from explicit opts — :project with :ws-id or :ref — else from the session the
   cwd is in. The agent recording its own progress is standing in its worktree, and naming the
   workstream it already sits in is a step it can get wrong."
  [{:keys [project ws-id ref] :as opts}]
  (if (and project (or ws-id ref))
    [(keyword project) (resolve-ws-id opts)]
    (or (rcwd/project+ws-from-cwd (System/getProperty "user.dir"))
        (throw (ex-info "No workstream here — run from a session's worktree or session home, or pass :project and :ws-id"
                        {:cwd (System/getProperty "user.dir")})))))

(defn- describe-watch [{:keys [id on why by lapses-at]}]
  (str id " (set by " (name by) ", lapses " (java.time.Instant/ofEpochMilli lapses-at) "): until " why
       " — " (pr-str on)))

(defn ^{:malli/schema [:=> [:cat :map] :string]}
  watch*
  "Set, list or withdraw a watch on the workstream resolved from cwd (or named by :project with
   :ws-id or :ref), through the same core commands the conductor's watch tools send — so a unit's
   process (`NIDO_CORE_WORK` set) or a person sets a watch as the conductor does.
     :on <condition EDN> :why <words> [:lapse-minutes n]   set one
     :withdraw <watch id>                                 withdraw one; it wakes nobody
     :sources true                                        the source ids an :event watch may name
     (none of these)                                      list the open watches
   Answers what it did, in words; a refusal is thrown with the core's reason."
  [{:keys [on why withdraw sources lapse-minutes] :as opts}]
  (let [[p id] (here opts)
        k      (wcore/ws-key p id)
        send!  (fn [command]
                 (let [o (wcore/request! {:op :command :ws k :key (str "watch/" k "/" (random-uuid))
                                          :command command :input? true})]
                   (if (contains? o :events)
                     o
                     (throw (ex-info (str "Refused — " (pr-str (or (:refused o) (:error o))))
                                     {:outcome o})))))]
    (cond
      sources
      (let [ids (sort (:running-sources (:state (wcore/request! {:op :state :ws d/sources-stream}))))]
        (if (seq ids)
          (str "Running sources (name one as :source in an :event watch):\n" (str/join "\n" (map #(str "- " %) ids)))
          "No source instance is recorded running."))

      withdraw
      (do (send! {:command :withdraw-watch :watch (str withdraw)})
          (str "Withdrew " withdraw " on " id "; nobody is woken."))

      on
      (let [cond-map (if (string? on) (edn/read-string on) on)
            o (send! (cond-> {:command :set-watch :on cond-map :why (str why)
                              :by (if (System/getenv "NIDO_CORE_WORK") :unit :person)}
                       lapse-minutes (assoc :lapse-ms (long (* 60000 (if (string? lapse-minutes)
                                                                       (parse-double lapse-minutes)
                                                                       lapse-minutes))))))
            added (some #(when (= :watch-set (:event %)) %) (:events o))
            st  (wcore/state p id)
            w   (get (:watches st) (str "w" (:watch-seq st)))]
        (str "Set " (if w (describe-watch w) (pr-str (:watch added))) " on " id
             (when (:replaces added) (str " — replacing " (:replaces added)))))

      :else
      (let [ws (sort-by :id (vals (:watches (wcore/state p id))))]
        (if (seq ws)
          (str/join "\n" (cons (str "Open watches on " id ":") (map #(str "- " (describe-watch %)) ws)))
          (str "No open watch on " id "."))))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  watch-cmd [& args]
  (let [[_ opts] (task-args/split-args args #{:on :why :withdraw})]
    (try (println (watch* opts))
         (catch clojure.lang.ExceptionInfo e
           (println (ex-message e))
           (System/exit 1)))))

(defn ^{:malli/schema [:=> [:cat :map] :string]}
  layer-complete*
  "Record that layer :layer of :of is finished under the design it was built under — :design
   <seq>, else the workstream's only design. NEVER the newest of several: a design appended while
   the layer was being built is one it was never built under, so with more than one the caller
   names it. A seat's layer names its :seat, and :layer and :of are then its position and count
   within that seat. :claims, comma-separated, are the ids of the design's claims the builder
   says the layer works toward, recorded as the entry's :claims; the ledger refuses one the design
   does not hold. Recording it again under the same design and seat appends nothing and answers
   the entry already there."
  [{:keys [layer of bookmark commit seat claims] :as opts}]
  (let [[p id]  (here opts)
        designs (filterv #(= :design (:kind %)) (:entries (ws/read-ws p id)))
        n       (some-> (:design opts) str parse-long)
        design  (cond
                  (empty? designs)
                  (throw (ex-info "No design on this workstream — a layer is built under one" {:ws-id id}))
                  (:design opts)
                  (or (some #(when (= n (:seq %)) %) designs)
                      (throw (ex-info "No design at that seq" {:ws-id id :design (:design opts)
                                                               :designs (mapv :seq designs)})))
                  (= 1 (count designs)) (first designs)
                  :else
                  (throw (ex-info (str "This workstream holds " (count designs) " designs — name the one"
                                       " the layer was built under with :design <seq>")
                                  {:ws-id id :designs (mapv :seq designs)})))
        ids     (into [] (comp (map str/trim) (remove str/blank?) (distinct))
                      (str/split (str claims) #","))]
    (some val (ws/append-entry-once!
               p id {:kind :layer-completed}
               (pr-str (cond-> {:format :layer-completed :design {:seq (:seq design)}
                                :layer layer :of of}
                         bookmark (assoc :bookmark (str bookmark))
                         commit   (assoc :commit (str commit))
                         seat     (assoc :seat (str seat))
                         (seq ids) (assoc :claims ids)))
               #(and (= (:seq design) (-> % :design :seq)) (= layer (:layer %))
                     (= (some-> seat str) (:seat %)))))))

(defn- unanswered-blockers
  "The seqs of this workstream's blockers no :blocker-answered names, oldest first — off the
   index, so a blocker whose payload no longer reads is still one to answer."
  [p id]
  (let [answered (into #{} (keep :blocker-seq) (ws/entries-of p id :blocker-answered))]
    (into [] (comp (filter #(= :blocker (:kind %))) (map :seq) (remove answered))
          (:entries (ws/read-ws p id)))))

(defn- grants-opt
  "The acts a `:grants` option names — one word, or a vector of them, colon or none — as keywords,
   or nil when none is given. One outside `report/answer-grants` is refused: it stays the
   person's own, and a landing is given with the Land button alone."
  [v]
  (when (some? v)
    (let [ks (->> (if (sequential? v) v [v])
                  (map #(keyword (str/replace (str (if (keyword? %) (name %) %)) #"^:" "")))
                  distinct vec)]
      (when-let [bad (seq (remove report/answer-grants ks))]
        (throw (ex-info (str "Here only " (str/join ", " (map name (sort report/answer-grants)))
                             " may be granted; " (str/join ", " (map name bad)) " stays the person's own"
                             (when (some #{:merge} bad) ", given with the Land button"))
                        {:grants ks})))
      (not-empty ks))))

(defn ^{:malli/schema [:=> [:cat :map] :string]}
  blocker-answer*
  "Record a person's answer, in their words: to a review's blocker — :blocker-seq, else the newest
   one nothing has answered — as their :blocker-answered work record, and to the oldest ask
   awaiting them in the core as their command. A :blocker-seq that names no unanswered blocker is
   refused, and so is an answer with nothing awaiting it. :grants names the acts the person's
   answer hands the conductor (`grants-opt`), passed because they said so — the words are not
   read for one. An answer never lands the work: only `report/answer-grants` are taken."
  [{:keys [answer blocker-seq grants] :as opts}]
  (let [[p id] (here opts)
        owed   (unanswered-blockers p id)
        asked? (some #(= :open (:status %)) (vals (:operator-asks (wcore/state p id))))
        n      (or blocker-seq (peek owed))]
    (when (str/blank? (str answer))
      (throw (ex-info "An answer is the person's words — pass :answer \"…\"" {:ws-id id})))
    (when (and (nil? n) (not asked?))
      (throw (ex-info "Nothing on this workstream awaits an answer" {:ws-id id})))
    (when (and n (not (some #{n} owed)))
      (throw (ex-info "No unanswered blocker at that seq" {:ws-id id :blocker-seq n :unanswered owed})))
    (let [gs (grants-opt grants)
          ;; A review's blocker is a work record: the person's answer to it is theirs, appended in
          ;; their own process, before the core hears it.
          path (when n
                 (ws/append-entry! p id {:kind :blocker-answered}
                                   (pr-str {:format :blocker-answered :blocker-seq n :summary (str answer)})))
          said (work/person-says! p id (when asked? (str answer)) (vec gs))]
      (when (seq (:refused said))
        (binding [*out* *err*] (println "the core refused:" (str/join ", " (:refused said)))))
      (str (or path (str "answered " (:answered said)))))))

(defn- images-opt
  "The images an `:images` option names — digests, comma-separated — copied from the side chat's
   image store into the core's, answered as the digests a chat message names them by; nil when
   none is given. A digest the side chat does not keep is refused, naming it, before anything is
   copied or sent: a relay passes on only images the person attached, all it names or none."
  [v]
  (when-let [ds (seq (remove str/blank? (map str/trim (str/split (str v) #","))))]
    (let [ds (vec (distinct ds))]
      (when-let [gone (seq (:gone (wcore/relay-images! ds)))]
        (throw (ex-info (str "No image is kept by digest " (str/join ", " gone)
                             " — name only the digests the person's message carried")
                        {:images (vec gone)})))
      ds)))

(defn- no-answer-from-a-turn!
  "Refuse words that would answer an ask awaiting the person on workstream `ws-id`, where `env` names a
   turn the core runs: an agent's words would be recorded as the person's answer, which may approve
   what only they may."
  [project ws-id env]
  (when (some #(not-empty (get env %)) ["NIDO_CORE_WS" "NIDO_CORE_WORK"])
    (when-let [ask (some #(when (and (= :open (:status %)) (not (d/machine-ask? %))) (:id %))
                         (vals (:operator-asks (wcore/state project ws-id))))]
      (throw (ex-info (str "A question on " ws-id " awaits the person, and these words would be recorded as their "
                           "answer. This is a turn nido runs, so they are not: leave the question to the person, "
                           "and say in your own answer what you would have passed on.")
                      {:reason :awaits-the-person :ws-id ws-id :ask ask})))))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  tell*
  "Pass :text on to the conductor of the workstream this runs in, as the person's chat message —
   or their answer, when an ask awaits them — and print where it went. :grants names the acts the
   person's word hands the conductor (`grants-opt`), each given as the person's grant — never the
   landing, which only the Land button gives: naming :merge is refused and passes nothing on; :images
   the person's images that go with it, by digest (`images-opt`). In a turn the core runs the words
   are an agent's, never the person's answer: while an ask awaits the person there they are refused,
   and nothing is passed on."
  [{:keys [text grants images] :as opts}]
  (when (and images (str/blank? (str text)))
    (throw (ex-info "Images go with the person's words — pass :text \"…\" with :images" {:images images})))
  (let [[p id] (here opts)
        _      (when-not (str/blank? (str text)) (no-answer-from-a-turn! p id (turn-env)))
        m      (work/person-says! p id (str text) (vec (grants-opt grants)) (images-opt images))]
    (println (cond (:posted m)   (str "posted to " id "'s conductor")
                   (:answered m) (str "answered " (:answered m) " on " id)
                   :else         (str "nothing reached " id "'s conductor: " (str/join ", " (:refused m)))))
    m))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  send-back*
  "Record that the person's :words sent the workstream back for rework from a landing — placed
   :release-candidate, :published, :land-granted — when the core holds their Land — or
   :landing-refused — as
   its :sent-back, and in the same core commit withdraw the operator asks :asks names (ids, which
   the rework makes moot) and spend the :merge grant the core held when the position was read. Run
   by the conductor's send_back tool, which decides that the word sends the work back.

   Answers {:sent-back seq :from position :withdrew [ask-id] :spent? bool}, or {:refused reason
   …} having written nothing: at any other position, with no words, when the ledger moved since the
   position was read, or when the core refused the commit — a named ask not open, or one that is a
   machine failure, the open question about its interrupted landing left unnamed, a push of the
   change under way, or its landing queued under a Land given since. A refusal at the position sends the core nothing."
  [{:keys [words asks] :as opts}]
  (let [[p id] (here opts)
        ;; The ledger first: the writer refuses once it has moved past what was read here, so a
        ;; position read off a newer ledger than this one is never written against.
        after  (count (:entries (ws/read-ws p id)))
        at     (:at (pipeline/of p id))
        held   (get-in (wcore/state p id) [:grants :merge])
        ;; The person's Land the core holds places a landing :land-granted, as the board places it.
        from   (if (and held (#{:release-candidate :published} at)) :land-granted at)
        asks   (vec (distinct (map str (if (sequential? asks) asks (when (some? asks) [asks])))))]
    (cond
      (str/blank? (str words))
      {:refused :no-words}

      (not (contains? report/sent-back-positions from))
      {:refused :not-at-a-landing :at from}

      :else
      (let [r (ws/append-sent-back! p id after {:format :sent-back :words (str words) :from from}
                                    {:asks asks
                                     :reason (str "The person sent the workstream back for rework"
                                                  " (its :sent-back, entry " (inc after) ")")
                                     :merge-occurrence (:occurrence held)})]
        (if (int? r)
          {:sent-back r :from from :withdrew asks :spent? (some? held)}
          (let [why (:refused r)]
            (if (map? why)
              (assoc why :refused (:reason why))
              {:refused why :latest (:latest r)})))))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  send-back-cmd
  "bb nido:workstream:send-back :project <p> :ws-id <id> :words \"…\" [:asks '[\"ask …\" …]'] —
   print what `send-back*` answered; a refusal exits 1, naming it."
  [& args]
  (let [[_ opts] (task-args/split-args args #{:words})
        r        (send-back* opts)]
    (if (:sent-back r)
      (println (str "sent back from " (name (:from r)) " at entry " (:sent-back r)
                    (when (seq (:withdrew r)) (str "; withdrew " (str/join ", " (:withdrew r))))
                    (if (:spent? r)
                      "; the person's Land is used up, and the person presses Land again after the rework"
                      "; the person presses Land after the rework")
                    ", whatever this message grants"))
      (do (binding [*out* *err*]
            (println (str "send-back REFUSED · " (pr-str r))))
          (System/exit 1)))))

(defn- worktree-of
  "The worktree a session's directory `cwd` stands for: its `worktree/` when `cwd` is the
   session's home, else `cwd` itself."
  [cwd]
  (let [wt (fs/path cwd "worktree")]
    (if (fs/exists? wt) (str (fs/canonicalize wt)) cwd)))

(defn- refusal-words
  "What a refused landing says to the person: land!'s sentence — what blocked it and what to do
   next — followed by GitHub's own words when it gave any."
  [{:keys [detail github]}]
  (let [sentence (if (str/blank? (str detail)) "refused, with no reason given" (str detail))]
    (if (str/blank? (str github)) sentence (str sentence " GitHub said: " (str/trim (str github))))))

(defn- unrecorded!
  "Throw that `what` — a PR handed over — could not be recorded, for `why`. Never a refusal of
   the landing: `pr-land*` answers no landing it did not record, so this leaves it in the answer's
   place, marked :landing-unrecorded."
  [what why cause]
  (throw (ex-info (str what " The landing step could not be recorded on the workstream: " why)
                  {:reason :landing-unrecorded} cause)))

(defn- warn-unrecorded [why]
  (binding [*out* *err*]
    (println (str "pr:land · the refusal could not be recorded on the workstream: " why))))

(defn- record-refusal!
  "Append the refusal land! — or pr-land* itself — answered `r` in, as the landing's :refused step
   in `refusal-words`, of PR `pr` when there is one. The person's :merge grant is left held
   (`ws/append-landing-refused!`). One that was not appended is warned about: the landing was refused
   all the same, and the refusal is what its caller answers."
  [project ws-id pr r]
  (try
    (let [out (ws/append-landing-refused! project ws-id
                                          (cond-> {:format :landing :step :refused :words (refusal-words r)}
                                            pr (assoc :pr pr)))]
      (when (map? out) (warn-unrecorded (pr-str (:refused out)))))
    (catch Exception e (warn-unrecorded (ex-message e)))))

(defn- waits-as-a-slice?
  "Whether workstream `id` is a drain's slice whose landing something unsettled holds
   (`pipeline/slice-held`). Its landing waits then and has not failed: a :refused step would fail the
   grant it is made under, and the person would have to press Land again once it settled. False when
   that cannot be read, so the refusal is recorded."
  [project id]
  (try (some? (pipeline/slice-held project id)) (catch Exception _ false)))

(defn- record-landing-step!
  "Append what land! answered for PR `pr` as the landing's step: :submitted, with how the PR was
   handed over, or :refused (`record-refusal!`) — of no PR when `pr` is nil, since a workstream
   that records none is refused too. Throws (`unrecorded!`) when a :submitted was not appended,
   saying the PR was handed over, since that stands whatever the record does."
  [project ws-id pr {:keys [status via] :as r}]
  (if (= :ok status)
    (try
      (ws/append-entry! project ws-id {:kind :landing}
                        (pr-str {:format :landing :step :submitted :pr pr :via via}))
      (catch Exception e
        (unrecorded! (str pr " was handed to GitHub to merge (" (some-> via name) "), and that stands: do not land it again.")
                     (ex-message e) e)))
    (record-refusal! project ws-id pr r)))

(defn- turn-unit
  "The unit whose core turn this process runs in, or nil."
  []
  (when (ws/turn-ws) (not-empty (System/getenv "NIDO_CORE_UNIT"))))

(defn- in-own-copy!
  "Refuse, in a unit's turn on workstream `id` of `p`, a landing from `cwd` unless that is the unit's own
   working copy or inside it: the person's grant is to that unit, and what lands is the directory's."
  [p id cwd]
  (when-let [unit (turn-unit)]
    (let [own (get-in (wcore/state p id) [:units unit :session :cwd])]
      (when-not (and own (fs/exists? own) (fs/starts-with? (fs/real-path (worktree-of cwd)) (fs/real-path own)))
        (throw (ex-info (str "This turn works on unit " unit " of " id ", and this directory is not its working copy"
                             (when own (str ", " own)) " — run it from there")
                        {:reason :other-working-copy :ws-id id :unit unit :cwd cwd}))))))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  pr-land*
  "Land the change of the workstream of the session this runs in, by its project's declared
   procedure, through landing/land!; answer its result. Where the landing its recipe is bound to
   names a PR (landing/names-pr?), land! is handed the workstream's own :github refs as :prs and settles
   which one lands; a :pr — `owner/repo#n`, or `n` when one ref has that number — names it
   instead, and must be the workstream's own PR (`ws/own-pr`): one it does not record is refused
   before anything runs. land! is told the finished commit of the session's working copy
   (change/arc-tip), so a PR it was never pushed to is refused, as is every PR while that commit
   cannot be read; for a workstream that records no PR it is not read, land! refusing it as having
   nothing to land. Before that commit is read the change is reviewed as it is, when no review has
   seen it so (`nido-envision/review-first!`), and a review that does not end clear lands nothing;
   nor does a workstream on which something has not settled (`pipeline/landing-held`). A
   :push-main landing takes no :pr and is reviewed first here too: then the change of the unit in
   this worktree is put in the landing queue, where nido lands it.
   A directory in no session's workstream is refused, and so, in a turn the core runs, is one that
   is not a session of the turn's own workstream, or in a unit's turn not that unit's own working copy.

   A PR an earlier landing handed to GitHub, still on its way there or merged, is not landed again:
   landing/on-its-way answers it ({:status :ok :already …}), or that it is not known to be, or
   still lacks the finished commit ({:status :undecided …}), before anything is reviewed or landed, and neither is recorded.

   What land! answered is recorded on the workstream: an ok as the :submitted step where the
   landing names a PR (the core records how a queued landing's every attempt ended), and every
   refusal — land!'s by any procedure, and this verb's own once the workstream is resolved and the
   directory is one of its sessions': a directory not the unit's own working copy, a landing
   declaration it cannot read, a workstream bound to no recipe (`ws/unbound-why`), a PR
   that is not the workstream's, anything thrown as a refusal — as one :refused step in the words
   it is answered in, which leaves the person's :merge grant held. The step is recorded against
   the PR land! answered for, else against the refs it considered, else — a workstream with no PR
   — against none. A :submitted that could not be recorded is never passed over: in place of the
   answer this throws :landing-unrecorded, saying the PR was handed over. A refusal that could not be
   is warned about on stderr and answered all the same. One made of a drain's slice while something
   on it has not settled is answered and not recorded (`waits-as-a-slice?`). The workstream is read from the
   directory and never named, so this lands no other workstream."
  [{:keys [pr]}]
  (let [cwd    (System/getProperty "user.dir")
        [p id] (or (rcwd/project+ws-from-cwd cwd)
                   (throw (ex-info "No workstream here — run from a session's worktree or session home"
                                   {:reason :no-workstream :cwd cwd})))
        ;; A turn's workstream comes from its environment, whatever directory it moved to, while
        ;; what lands is the directory's: the two must be one workstream's, or nothing is touched.
        _      (when (ws/turn-ws)
                 (let [there (rcwd/session-ws cwd)]
                   (when (not= there [p id])
                     (throw (ex-info (str "This turn works on " id ", and this directory is "
                                          (if there (str "a session of " (second there)) "no session of an open workstream")
                                          " — run it from the workstream's own working copy")
                                     {:reason :other-working-copy :ws-id id :cwd cwd})))))
        reviewed! (fn []
                    (when-let [{:keys [refused way-out]} (nido-envision/review-first! (str (worktree-of cwd)))]
                      (throw (ex-info (str refused " — " way-out) {:reason :unreviewed :ws-id id}))))
        ;; read after the review, whose outcome is one of the things that must have settled
        settled!  (fn []
                    (when-let [{:keys [message reason]} (pipeline/landing-held p id)]
                      (throw (ex-info message {:reason reason :ws-id id}))))]
    ;; Every refusal thrown from here on — the workstream resolved — is one pr-land-cmd answers,
    ;; so it is recorded in the words it is answered in before it leaves.
    (try
      (in-own-copy! p id cwd)
      (let [needs (landing/names-pr? p id)]
        ;; Bound to no recipe, it is not known to take QA or to land a PR: it lands by no default.
        (when (= :unbound (:error needs))
          (throw (ex-info (:detail needs) {:reason :unbound :ws-id id})))
        (when (map? needs)
          (throw (ex-info (str "Project " (name p) " declares :landing " (pr-str (:value needs))
                               ", which is none of :pr-auto, :pr-squash or :push-main")
                          {:reason :undeclared-landing :value (:value needs)})))
        (if needs
          (let [w   (ws/read-ws p id)
                prs (mapv :id (filter #(= :github (:adapter %)) (:external-refs w)))
                ref (when (some? pr) (ws/own-pr w (str pr)))]
            (when (and (some? pr) (not ref))
              (throw (ex-info (str "PR " (pr-str pr) " is not one workstream " id " records as its own; its PRs: "
                                   (or (some->> prs seq (str/join ", ")) "none"))
                              {:reason :not-own :pr pr :ws-id id})))
            ;; A landing handed to GitHub already is not made again: no review, no landing, no step. A
            ;; refusal recorded for it would fail a landing that is under way.
            (or (landing/on-its-way p id (cond-> {:prs prs :tip #(change/arc-tip (worktree-of cwd))} ref (assoc :pr (:id ref))))
                (do
                  ;; before the finished commit is read: the review's fixer may add to it. With no PR there
                  ;; is nothing to land, which is land!'s to say
                  (when (seq prs) (reviewed!) (settled!))
                  (let [tip (when (seq prs) (change/arc-tip (worktree-of cwd)))
                        r  (landing/land! p id (cond-> {:prs prs} ref (assoc :pr (:id ref)) tip (assoc :commit tip)))
                        on (or (:pr r) (some->> prs seq (str/join ", ")))]
                    (record-landing-step! p id on r)
                    r))))
          (let [_ (reviewed!)
                _ (settled!)
                r (landing/land! p id {:dir (worktree-of cwd)})]
            (when-not (= :ok (:status r))
              (record-refusal! p id nil r))
            r)))
      (catch clojure.lang.ExceptionInfo e
        ;; the record that failed is no refusal, and its landing may have been handed over
        (when-not (or (= :landing-unrecorded (:reason (ex-data e))) (waits-as-a-slice? p id))
          (record-refusal! p id nil {:error :refused :detail (ex-message e)}))
        (throw e)))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  pr-land-cmd
  "bb nido:workstream:pr:land [:pr <owner/repo#n | n>] — exits non-zero, printing why, when the
   landing is refused: a PR that is not the workstream's own, a project landing it cannot read, or
   the procedure's own refusal; when a PR handed to GitHub before is not known to be on its way
   with the finished commit in it, while one could still be pushed; or when how it went could not
   be recorded, which is said as that and not as a refusal. A core restarting under it is waited out."
  [& args]
  (let [[_ opts] (task-args/split-args args #{:pr})
        r        (try (records/awaiting-core-restart #(pr-land* opts))
                      (catch clojure.lang.ExceptionInfo e
                        {:error  (if (= :landing-unrecorded (:reason (ex-data e))) :unrecorded :refused)
                         :detail (ex-message e)}))]
    (cond
      (:already r)
      (println (str "pr:land · " (:pr r) " "
                    (case (:already r)
                      :queued "is in its merge queue already"
                      :auto   "is set to merge once its checks allow already"
                      :merged "has merged already")
                    " — nothing was done; push nothing to it"
                    (when-let [c (:left-out r)]
                      (str ". This working copy's finished commit " c " is NOT in this landing: the PR lacks it. "
                           "Report that; it needs a landing of its own"))
                    (when-let [why (:unread r)]
                      (str ". Whether this working copy's finished commit is in this landing could not be read: " why))))

      (= :undecided (:status r))
      (binding [*out* *err*]
        (println (str "pr:land · nothing done: " (:detail r)))
        (System/exit 1))

      (= :ok (:status r))
      (println (str "pr:land · " (or (:pr r) "main") " "
                    (case (:via r)
                      :auto   "set to merge once its checks allow"
                      :queue  "enqueued on its merge queue"
                      :squash "squash-merged"
                      :queued "— the change is in the landing queue: nido lands it and says here how it ended")
                    (when-let [n (:collapsed r)] (str " — its stack #" n " collapsed into it first"))))

      :else
      (binding [*out* *err*]
        (println (str "pr:land · " (if (= :unrecorded (:error r)) "not recorded: " "refused: ") (refusal-words r)))
        (System/exit 1)))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  tell-cmd [& args] (run* tell* args #{:text :images}))
(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  layer-complete-cmd [& args] (run* layer-complete* args #{:bookmark :commit :seat :claims}))
(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  blocker-answer-cmd [& args] (run* blocker-answer* args #{:answer}))

;; ── the unit's rebase onto a moved main ──────────────────────────────────────

(defn- rebase-turn
  "The workstream and unit of the core turn this verb runs in — NIDO_CORE_WS and NIDO_CORE_UNIT, as
   the core sets them for a unit's turn — with the workstream's committed state, the unit's project
   and session, and the newest main noted for that project with the time it was observed; nil when it runs in no unit's turn."
  [env]
  (let [k    (get env "NIDO_CORE_WS")
        unit (not-empty (get env "NIDO_CORE_UNIT"))
        [project ws-id] (some-> k core-client/split-key)]
    (when (and project ws-id unit)
      (let [st (core-client/value! (core-client/state k) :state)
            u  (get-in st [:units unit])]
        (when u
          {:key k :ws-id ws-id :unit unit :state st
           :project (:project u)
           ;; the unit's working copy where its cwd is recorded — an adopted checkout's included —
           ;; never rebuilt from the session's name
           :session (let [cwd (get-in u [:session :cwd])]
                      (cond-> {:name (provision/session-name {:unit unit :cwd cwd})}
                        cwd (assoc :path cwd)))
           :noted   (get-in st [:mains (:project u) :commit])
           :observed (get-in st [:mains (:project u) :observed-at])
           :owed    (:onto (first (filter #(= unit (:unit %)) (d/rebases-owed st))))})))))

(defn- rebase-command!
  "Commit `command` on the turn's workstream, keyed by what it records and by the observation of
   main it answers — a main that returns to a commit is a new occurrence, owed and recorded anew —
   so a retry within one observation is answered rather than recorded twice; answers the outcome."
  [{:keys [key unit observed]} command what]
  (core-client/command! key (str "rebase/" key "/" unit "/" observed "/" (:onto command) "/" what) command))

(defn- recorded
  "The outcome of committing a record: {:recorded kind} once the core accepts it, {:refused why}
   when it refuses it, {:failed why} when it gives no answer."
  [o kind]
  (cond
    (contains? o :events)  {:recorded kind}
    (contains? o :refused) {:refused (str "refused by the core: " (pr-str (:refused o)))}
    :else                  {:failed (str "the core gave no answer: " (pr-str (or (:error o) o)))}))

(defn- say!
  "Print `done` when `outcome` is a success — a failure is printed once, by `rebase*`; answer it."
  [outcome done]
  (when-not (or (:failed outcome) (:refused outcome)) (println done))
  outcome)

(def ^:dynamic ^:private *rebase-env*
  "The environment `rebase*` reads the turn it runs in from: the process's, which a test rebinds."
  (System/getenv))

(defn- rebase-record!
  "`:record true`: :record-rebase onto the noted main, only once the working copy holds it with no
   conflict left in the arc's own commits."
  [{:keys [project session noted unit] :as t}]
  (if (nil? noted)
    {:refused (str "nothing to record: no main is noted for " project)}
    (let [h (change/holds? project session noted)]
      (cond
        (:failed h) {:failed (str "not recorded: " (:failed h))}
        (not (:holds? h))
        {:refused (str "not recorded: the working copy does not hold " noted " — run the rebase first")}
        :else
        ;; held already, so this rebases nothing: it answers the conflicts still left in the arc's
        ;; own commits — another workspace's are its own to resolve
        (let [r (change/rebase-onto! project session noted)]
          (cond
            (:failed r)          {:failed (str "not recorded: " (:failed r))}
            (seq (:conflicts r)) {:refused (str "not recorded: conflicts remain — " (str/join ", " (:conflicts r)))}
            :else
            (say! (recorded (rebase-command! t {:command :record-rebase :unit unit :onto noted
                                                :at (clock/now-iso)} "record")
                            :record-rebase)
                  (str "recorded: " unit " rebased onto " noted))))))))

(defn- record-failed!
  "Record the failed attempt onto `tried` — the commit the unit's last attempt tried, nil when none
   was — as :record-rebase-failed with `reason`, only while it is still the commit owed and the
   working copy no longer holds it, read from local evidence alone: the failure being recorded may
   be a fetch of `tried` that failed, which is not asked again."
  [{:keys [project session owed unit] :as t} tried reason]
  (cond
    (nil? tried)
    {:refused (str "no failure recorded: no rebase of " unit " was tried — run the rebase first")}
    (not= tried owed)
    {:refused (str "no failure recorded: the rebase tried " tried " but the unit owes " (or owed "no rebase") " now")}
    :else
    (let [h (change/holds? project session tried {:fetch? false})]
      (cond
        (:failed h) {:failed (str "no failure recorded: " (:failed h))}
        (:holds? h)
        {:refused (str "no failure recorded: the working copy still holds " tried " — the rebase is still applied")}
        :else
        (say! (recorded (rebase-command! t {:command :record-rebase-failed :unit unit :onto tried
                                            :reason (str reason) :at (clock/now-iso)} "failed")
                        :record-rebase-failed)
              (str "recorded: the rebase onto " tried " failed — not tried onto it again"))))))

(defn- rebase-abandon!
  "`:abandon true`: return the arc to the commits it had before its rebase. With `:reason`, the
   failure's record: a rebase that stands — one not abandoned and not the one the unit was last
   recorded brought onto — is abandoned first, and once the arc is restored the failure is recorded
   onto the commit the unit's last attempt tried, as `change/rebase-standing` keeps it — whether
   that attempt rebased, was refused before it changed anything, failed while fetching, or was
   abandoned already. Never onto the commit owed now in its stead: main may have moved since, and
   no attempt was made onto the newer — that is refused, as is a record while the working copy
   holds the commit tried."
  [{:keys [project session unit state] :as t} reason]
  (if (str/blank? (str reason))
    (let [a (change/abandon-rebase! project session)]
      (when (:restored a) (println "abandoned: the arc is back on the commits it had before the rebase"))
      a)
    (let [{:keys [onto tried] :as standing} (change/rebase-standing project session)
          base (get-in state [:units unit :base])
          ;; the rebase that stands is undone first — unless it is the one recorded as the unit's base
          a    (when (and (nil? (:failed standing)) onto (not= onto base))
                 (change/abandon-rebase! project session))]
      (when (:restored a) (println "abandoned: the arc is back on the commits it had before the rebase"))
      (cond
        (:failed standing) {:failed (str "no failure recorded: " (:failed standing))}
        ;; a restoration that failed: the rebase still stands, so no failure is recorded over it
        (and a (not (:restored a))) {:failed (str "no failure recorded: " (:failed a))}
        :else (record-failed! t tried reason)))))

(defn- rebase-run!
  "No flag: rebase the unit's arc onto the commit owed, naming the conflicts left."
  [{:keys [project session noted owed unit]}]
  (if-not owed
    {:refused (str "no rebase owed: " unit " is on " (or noted "its project's main") " already, or its attempt on it failed")}
    (let [r (change/rebase-onto! project session owed)]
      (cond
        (:failed r) {:failed (str "not rebased: " (:failed r))}
        (seq (:conflicts r))
        (do (println (str "rebased onto " owed " — conflicted, resolve each:\n  " (str/join "\n  " (:conflicts r))))
            r)
        :else
        (do (println "rebased onto" owed "— no conflicts left. Record it with :record true.")
            r)))))

(defn ^{:malli/schema [:=> [:catn [:opts :map]]
                        [:or [:map [:conflicts [:vector :string]]]
                             [:map [:restored :string]]
                             [:map [:recorded :keyword]]
                             [:map [:refused :string]]
                             [:map [:failed :string]]]]}
  rebase*
  "The unit's one seat verb for a rebase onto the main its workstream owes it, for the workstream
   and unit of the core turn it runs in [rebase-recorded-by-the-unit]. One step a call, answering
   and printing its outcome — {:conflicts paths}, {:restored commit}, {:recorded kind}, or a
   {:refused why} for a record it did not issue or the core refused, {:failed why} for a fetch,
   rebase or restoration that failed; never a throw.
     (no flag)                  rebase the unit's arc onto the owed commit and print the conflicted paths
     :abandon true              return the arc to the commits it had before the rebase
     :abandon true :reason <s>  ...and record the failed attempt — :record-rebase-failed onto the commit
                                the unit's last attempt tried, however it failed, with that reason —
                                only while that commit is still the one owed and once the arc no
                                longer holds it, so it is not tried onto that commit again
     :record true               record the rebase — :record-rebase onto the noted main — only once the
                                working copy holds it with no conflict left in the arc's own commits"
  [{:keys [abandon reason record]}]
  (let [outcome (try
                  (if-let [t (rebase-turn *rebase-env*)]
                    (cond
                      record  (rebase-record! t)
                      abandon (rebase-abandon! t reason)
                      :else   (rebase-run! t))
                    {:refused "nido:workstream:rebase runs only in a unit's turn the core started (NIDO_CORE_WS and NIDO_CORE_UNIT)"})
                  (catch Exception e
                    {:failed (str "the rebase verb could not run: " (or (ex-message e) (str (class e))))}))]
    (when-let [why (or (:failed outcome) (:refused outcome))]
      (println why))
    outcome))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  show-cmd [& args]
  (let [[_ opts] (task-args/split-args args)]
    (show* opts)))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  fork*
  "Fork a unit into a child workstream, from a parent whose governing design stands. Prints the
   child's id on stdout, and on stderr the activation that hands it to the core; the parent's
   ledger is not written. The child owes its design next, envisioned over the one it was forked
   from. A refusal says why and exits 1."
  [{:keys [project goal done-when context] :as opts}]
  (when (or (str/blank? (str goal)) (empty? done-when))
    (println "Missing :goal <str> or :done-when [\"...\"] — a child is a unit, and a unit is rooted in a goal")
    (System/exit 2))
  (try
    (let [child (fork/fork! (keyword project) (resolve-ws-id opts)
                            (cond-> {:goal      (str goal)
                                     :done-when (if (sequential? done-when)
                                                  (mapv str done-when)
                                                  [(str done-when)])}
                              context (assoc :context (str context))))]
      (println (:id child))
      (binding [*out* *err*]
        (println (str "Hand it to the core, which provisions its session: bb nido:activate :project "
                      (name (keyword project)) " :ws " (:id child)))))
    (catch clojure.lang.ExceptionInfo e
      (if (= :fork (:refused (ex-data e)))
        (do (println "fork REFUSED ·" (ex-message e))
            (System/exit 1))
        (throw e)))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  fork-cmd [& args]
  (let [[_ opts] (task-args/split-args args #{:goal :context})]
    (fork* opts)))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  merge*
  "Merge a child unit's design into its parent: append the merged design — derived from the
   parent's and the child's envisioned designs — to the parent, and print where. Prints every
   conflict and exits 1 while any stands. With :dry-run true it prints the design it would append
   and appends nothing; :file names EDN rewording the merged design's summary, rejected options,
   open questions, effort or :supersedes :why."
  [{:keys [project file dry-run] :as opts}]
  (let [p     (keyword project)
        child (resolve-ws-id opts)]
    (try
      (let [{:keys [proposal appended]}
            (if (true? dry-run)
              {:proposal (unit-merge/proposal p child)}
              (unit-merge/merge! p child (when file (edn/read-string (slurp (str file))))))]
        (cond
          (seq (:conflicts proposal))
          (do (println "merge REFUSED ·" (count (:conflicts proposal)) "conflict(s) stand")
              (println (unit-merge/conflicts-text proposal))
              (System/exit 1))

          appended
          (do (println appended)
              (binding [*out* *err*]
                (println (str "The parent's merged design converges like any other: bb nido:review:design"
                              " in a session of " (get-in proposal [:parent :ws-id])))))

          :else
          (do (println "no conflict stands. The merged design would be:")
              (prn (:design proposal)))))
      (catch clojure.lang.ExceptionInfo e
        (println (if (= :merge (:refused (ex-data e))) "merge REFUSED ·" "append rejected:")
                 (ex-message e))
        (System/exit 1)))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  merge-cmd [& args]
  (let [[_ opts] (task-args/split-args args #{:file})]
    (merge* opts)))
