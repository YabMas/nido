(ns nido.coordinator.lane.titles
  "Generated display titles: one short sentence-case name per open workstream, so
   the board reads in one voice whether a row came from Notion, Slack, GitHub or a
   scratch session.

   A title is generated from the row's basis (`wsv/title-basis`) and stored with it,
   so a sweep regenerates only the titles whose basis moved — a new intent, a
   renamed ticket — and an unchanged board costs no model calls."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [nido.core.client :as client]
   [nido.coordinator.agent :as agent]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.view.workstreams :as wsv]
   [nido.platform.shared-tmp :as shared-tmp]))

(def ^:private ^:dynamic *owner*
  "The workstream whose title `generate` is asked for, as the Owner of the Job it opens — bound by
   `refresh-project!` for each row it regenerates; nil opens none."
  nil)

(def ^:private budget
  "How long a title may take before the sweep gives up on it until the next one."
  "60s")

(def ^:private title-max
  "Longer than this is not a title; the generator ignored its brief."
  80)

(defn- prompt [basis]
  (str "Write a title for this piece of software work, for a list of work items.\n"
       "Rules: 3 to 7 words, sentence case, no ticket ids, no quotes, no trailing "
       "punctuation, no prefixes like \"Fix:\". Reply with the title only.\n\n"
       "Work:\n" basis))

(defn- clean
  "The model's reply as a title, or nil when it is not one."
  [reply]
  (let [t (some-> reply str/trim (str/split-lines) first str/trim
                  (str/replace #"^[\"'`]+|[\"'`.]+$" ""))]
    (when (and (seq t) (<= (count t) title-max)) t)))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :string]]}
  generate
  "Ask the light model tier, with no tools, for a title summarising `basis`, through
   coordinator-agent's one-shot call, as a :board-title Job owned by the workstream
   `refresh-project!` regenerates it for. nil when the call fails, times out or replies with something
   that is not a title — the row then keeps its fallback label, and the next sweep tries again."
  [basis]
  (let [log (shared-tmp/create-file! "nido-title-" ".log")]
    (try
      (let [answer (agent/launch! {:first-message (prompt basis)
                                   :job-type :board-title :owner *owner*
                                   :tools :none :model :light
                                   :budget budget :out-file log
                                   :err-file (str log ".err")})]
        (when (= :succeeded (:answer answer)) (clean (get-in answer [:output :result-text]))))
      (catch Exception _ nil)
      (finally (fs/delete-if-exists log) (fs/delete-if-exists (str log ".err"))))))

(defn ^{:malli/schema [:=> [:cat :project/id [:? [:=> [:cat :string] [:maybe :string]]]] :int]}
  refresh-project!
  "Generate a title for every open workstream in `project` whose basis differs from
   the one its stored title was generated from, and clear the title of one that no
   longer has a basis — its stored title describes nothing it can still be checked
   against. Returns how many titles were written or cleared. `gen` is the
   generator (default `generate`); a nil from it skips that workstream until the
   next sweep."
  ([project] (refresh-project! project generate))
  ([project gen]
   ;; one read of the project answers every workstream's sessions below (`ws/over-project`)
   (ws/over-project project
    (fn [_]
     (->> (ws/project-records project {:open? true})
        (keep (fn [w]
                (let [basis (wsv/title-basis w (ws/sessions project (:id w)))]
                  (cond
                    (and (nil? basis) (:title w))
                    (ws/clear-title! project (:id w))

                    (and basis (not= basis (get-in w [:title :basis])))
                    (when-let [text (binding [*owner* {:kind :workstream
                                                       :id (client/ws-key project (:id w))}]
                                      (gen basis))]
                      (ws/set-title! project (:id w) text basis))))))
        count)))))
