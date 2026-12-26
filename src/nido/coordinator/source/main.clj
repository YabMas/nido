(ns nido.coordinator.source.main
  "The :main source: watches a project's main where it lives, on its remote, so that every landing
   procedure — a pull request merged by any route, a push to main — is one event [main-move-observed].

   One instance per project the clutch holds with a checkout directory, needing no forge
   configuration and no landing declaration. Each pass reads the commit origin's main names with a
   read-only listing of the remote's ref (`git ls-remote`, against the git store behind the
   checkout, whatever its VCS), changing nothing in the checkout. With no cursor it records the tip
   and delivers nothing; with a cursor the tip differs from, it delivers one main-moved event naming
   the tip, identified by project, commit and the time of the pass that read it, and advances the
   cursor to the tip only once that delivery is accepted (`sources/deliver-advancing!`). The cursor
   persists, so a tip that moved while the host was down is delivered on the first pass after.

   What a moved main means to a workstream is the Lane's (`nido.coordinator.lane.rebase`)."
  (:require
   [clojure.string :as str]
   [nido.coordinator.source.registry :as sources]
   [nido.coordinator.source.state :as sst]
   [nido.platform.launch :as launch]
   [nido.platform.project :as project]))

(def adapter
  "The adapter a main-moved event carries."
  :main)

(def ^:private main-ref "refs/heads/main")

(def ^:private read-timeout-ms (* 60 1000))

(defn- checkout
  "The directory `project`'s checkout lives in, as the projects registry names it, or nil."
  [project]
  (:directory (project/get-project (name project))))

(defn- read-tip
  "The commit origin's main names for the checkout at `dir`, read without touching the checkout:
   {:commit c}, or {:error kind :detail s} — :no-checkout, :no-store, or :network when the listing
   failed or named no main."
  [dir]
  (if-not dir
    {:error :no-checkout :detail "the project names no checkout directory"}
    (if-let [store (first (project/stores dir))]
      (try
        (let [done (launch/call! ["git" "--git-dir" store "ls-remote" "origin" main-ref]
                                 {:dir (str dir) :timeout-ms read-timeout-ms})]
          (cond
            (:timed-out done)           {:error :network :detail "ls-remote timed out"}
            (:not-started done)         {:error :network :detail (:message done)}
            (not (zero? (:exit done)))  {:error :network :detail (str/trim (str (:err done)))}
            :else
            (if-let [[_ c] (re-find #"(?m)^([0-9a-f]{40})\s+refs/heads/main$" (:out done))]
              {:commit c}
              {:error :network :detail "origin names no main"})))
        (catch Exception e {:error :network :detail (ex-message e)}))
      {:error :no-store :detail (str "no git store behind " dir)})))

(defn ^{:malli/schema [:=> [:cat :map :map :any] :map]}
  pass
  "One pass over the instance's `prior` state: read the commit origin's main names; with no cursor
   record it and deliver nothing; with a cursor that differs, deliver one main-moved event with
   `deliver` and advance the cursor only once the delivery is accepted. Answers {:result :state} for
   the poller. `:read-tip` and `:now-ms` in `source-config`'s metadata are the seams a test sets."
  [source-config prior deliver]
  (let [{read :read-tip now :now-ms} (meta source-config)
        project (:project source-config)
        tip     ((or read read-tip) (checkout project))]
    (cond
      (:error tip)
      {:result {:error (:error tip) :detail (:detail tip)}}

      (nil? (:cursor prior))
      {:result :ok :state {:cursor (:commit tip)}}

      (= (:cursor prior) (:commit tip))
      {:result :ok}

      :else
      (let [at    ((or now #(System/currentTimeMillis)))
            event {:kind "main-moved" :adapter adapter :project (name project)
                   :commit (:commit tip) :observed-at at
                   :id (str (name project) "/" (:commit tip) "/" at)}
            answer (sources/deliver-advancing! deliver
                                               {:type :main
                                                ;; the project's identity alone: the one watcher's
                                                ;; poll or seams are no part of what it observed
                                                :source-config (select-keys source-config [:type :project])
                                                :event-id (:id event) :payload event}
                                               [[[:cursor] (:commit tip)]])]
        (if (= :failed answer)
          {:result {:error :deliver-failed}}
          {:result :ok})))))

(defn- instance-state-key [project] (str "main-" (name project)))

(defn ^{:malli/schema [:=> [:cat :project/id] [:maybe :string]]}
  tip
  "The commit origin's main of `project` was last seen at, or nil while no pass has read it. The
   project's checkout may not hold it yet: a pass fetches nothing."
  [project]
  (:cursor (sst/read-state (instance-state-key project))))

(defn ^{:malli/schema [:=> [:cat :map :any] :map]}
  start-instance!
  "Start one configured instance on its `deliver` function: a poller of its own runs `pass`. Its
   state — the cursor among it — is kept under its project alone, so the project's
   one watcher keeps its cursor whatever else its configuration says. `:poller-opts` in
   `source-config`'s metadata are the poller's, the seam a test sets."
  [source-config deliver]
  (sources/poller source-config
                  (fn [prior] (pass source-config prior deliver))
                  (merge {:state-key (instance-state-key (:project source-config))}
                         (assoc (:poller-opts (meta source-config)) :deliver deliver))))

(def events
  "What this source delivers: one main-moved event per moved main."
  [:or
   [:map [:kind [:= "main-moved"]] [:adapter [:= adapter]] [:id :string] [:project :string]
    [:commit :string] [:observed-at :int]]])

(defn ^{:malli/schema [:=> [:cat] :any]}
  register!
  "Register this plugin with the source registry, at load time."
  []
  (sources/register-source!
   {:type   :main
    :schema [:map
             [:type    [:= :main]]
             [:project keyword?]
             [:poll    {:optional true} string?]]
    :events events
    :start! start-instance!}))
