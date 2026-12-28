(ns nido.platform.project
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [nido.platform.clutch :as clutch]
            [nido.platform.config :as config]
            [nido.platform.core :as core]
            [nido.platform.jj :as jj]
            [nido.platform.launch :as launch]))

(defn- nido-refusal
  "Why registering (`:add`) or removing (`:remove`) the nido project is refused in the clutch this
   process acts for, or nil: nido is registered in the mothership alone and never removed from it.
   The legacy home, before adoption, allows both."
  [op name]
  (when (= "nido" name)
    (let [[tag c] (clutch/current)]
      (case tag
        :legacy  nil
        :refused (:why c)
        (case op
          :add    (when-not (:mothership? c)
                    (str "the nido project is registered in the mothership alone, not in clutch " (:name c)))
          :remove (when (:mothership? c)
                    "the nido project cannot be removed from the mothership"))))))

(defn- name-refusal
  "Why `name` cannot be a project's, or nil. A project's name keys what the home keeps for it, beside
   what other modules keep: a runtime's id is `<project>--<key>`, so a name holding `--` would make
   one id two projects'; and chats/<project>/ shares chats/ with the chat image store at
   chats/images/, so `images` would put a project's chats inside the store. The rest is of the form
   the dashboard reads out of an address (`nido.ui.view-state`), which names no project in another."
  [name]
  (cond
    (not (re-matches #"[A-Za-z0-9][A-Za-z0-9._-]*" name))
    (str "a project's name is made of letters, digits, dots, dashes and underscores, and starts with a letter or a digit: "
         (pr-str name))
    (str/includes? name "--") (str "a project's name cannot contain --: " name)
    (= "images" name)         "a project cannot be named images: chats/images is the chat image store"))

(defn ^{:malli/schema [:function [:=> [:cat :string] [:maybe :string]]
                       [:=> [:cat :string :string] [:maybe :string]]]}
  add-refusal
  "Why add! would refuse registering `name`, or nil — at `directory` when given, otherwise the name
   alone: a name of another form than an address can name, holding `--` or naming the chat image store, the nido project in a clutch other
   than the mothership, a directory that does not exist. The one statement of what add! refuses,
   so a caller that must not start what it cannot finish (a split, whose new clutch registers the
   projects it moves) asks it before anything moves."
  ([name] (name-refusal name))
  ([name directory]
   (or (name-refusal name)
       (nido-refusal :add name)
       (when-not (fs/exists? (str (fs/absolutize (fs/path directory))))
         (str "project " name "'s directory does not exist: " directory)))))

(defn ^{:malli/schema [:function [:=> [:cat :string :string] :map]
                       [:=> [:cat :string :string :map] :map]]}
  add!
  "Register a project, with the rest of the entry it had in another clutch's registry when given
   `entry` (as a split gives it), and create its definitions dir under the home's
   projects/<name>/. Refuses a directory that does not exist — a registry entry pointing nowhere
   fails later, further from the cause — a name holding `--` or naming the chat image store
   (ex-data :refused :project-name), and the nido project in a clutch other than the
   mothership (ex-data :refused :nido-outside-mothership)."
  ([name directory] (add! name directory {}))
  ([name directory entry]
  (let [directory (str (fs/absolutize (fs/path directory)))
        entry (assoc entry :directory directory)]
    (when-let [why (name-refusal name)]
      (throw (ex-info why {:refused :project-name})))
    (when-let [why (nido-refusal :add name)]
      (throw (ex-info why {:refused :nido-outside-mothership})))
    (when (add-refusal name directory)
      (throw (ex-info "Project directory does not exist" {:directory directory})))
    (config/update-projects! #(assoc % name entry))
    ;; Create project definitions dir
    (let [project-dir (str (fs/path (core/nido-home) "projects" name))]
      (fs/create-dirs project-dir))
    (core/log-step (str "Added project '" name "' -> " directory))
    entry)))

(defn ^{:malli/schema [:=> [:cat] :map]}
  list-projects
  "Return the projects map."
  []
  (config/read-projects))

(defn ^{:malli/schema [:=> [:cat :any] [:maybe :string]]}
  main-checkout
  "A checkout of `project` that holds its main as origin has it now: for a jj project, the workspace
   nido keeps under the clutch's home for that (`nido.platform.jj/on-main!`), fetched and moved
   onto main on every call; otherwise — or when that cannot be made — the project's own directory.
   What a reading of main reads, rather than the project's directory, which is a person's checkout
   and sits wherever they left it."
  [project]
  (let [dir (get-in (list-projects) [(name project) :directory])]
    (or (when (and dir (jj/repo? dir))
          (try (jj/on-main! dir (str (fs/path (core/nido-home) "projects" (name project) "main")) "nido-main")
               (catch Exception _ nil)))
        dir)))

(defn ^{:malli/schema [:=> [:cat :string] :boolean]}
  remove!
  "Unregister a project, leaving its definitions on disk. True when it was there. Refuses the nido
   project in the mothership (ex-data :refused :nido-in-mothership)."
  [name]
  (when-let [why (nido-refusal :remove name)]
    (throw (ex-info why {:refused :nido-in-mothership})))
  (if (contains? (config/read-projects) name)
    (do
      (config/update-projects! #(dissoc % name))
      (core/log-step (str "Removed project '" name "'"))
      true)
    (do
      (core/log-step (str "Project '" name "' not found"))
      false)))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :map]]}
  get-project
  "Get a project entry by name, or nil."
  [name]
  (get (config/read-projects) name))

(def ^:private landings
  "The landing procedures a project may declare under :landing in its registry entry."
  #{:pr-auto :pr-squash :push-main})

(defn ^{:malli/schema [:=> [:cat :any]
                        [:or [:enum :pr-auto :pr-squash :push-main]
                         [:map [:error [:= :undeclared-landing]] [:value :any]]]]}
  landing
  "How project `name`'s work reaches its main, as its registry entry declares it under :landing:
   :pr-auto (auto-merge, else its merge queue, else a squash-merge where the PR's repository has
   neither), :pr-squash (a direct squash-merge of the PR) or
   :push-main (nido:land). :pr-auto when the entry — or the project — declares none. Any other
   value answers {:error :undeclared-landing :value v} rather than the default, because a misspelt
   declaration would otherwise land by a procedure nobody chose. `name` may be a keyword."
  [name]
  (let [v (:landing (get-project (clojure.core/name name)))]
    (cond (nil? v)       :pr-auto
          (landings v)   v
          :else          {:error :undeclared-landing :value v})))

(def ^:private qa-declarations
  "The QA a project may declare under :qa in its registry entry: :browser, a walk of the plan
   through agent-browser against the session's running app."
  #{:browser})

(defn ^{:malli/schema [:=> [:cat :any]
                        [:or :nil [:enum :browser]
                         [:map [:error [:= :undeclared-qa]] [:value :any]]]]}
  qa
  "The QA stage project `name` takes on, as its registry entry declares it under :qa: :browser,
   or nil when the entry — or the project — declares none, and every workstream of it reads QA
   :off. Any other value answers {:error :undeclared-qa :value v}, never nil: a misspelt
   declaration would otherwise switch the stage off without anybody choosing it. `name` may be a
   keyword."
  [name]
  (let [v (:qa (get-project (clojure.core/name name)))]
    (cond (nil? v)            nil
          (qa-declarations v) v
          :else               {:error :undeclared-qa :value v})))

(defn- test-command?
  "Whether `v` is a :test-command platform-project knows: a non-empty argv of strings, or
   {:project-command <keyword>} and nothing else."
  [v]
  (or (and (vector? v) (seq v) (every? string? v))
      (and (map? v) (= #{:project-command} (set (keys v))) (keyword? (:project-command v)))))

(defn ^{:malli/schema [:=> [:cat :any]
                        [:or :nil :TestCommand
                         [:map [:error [:= :undeclared-test-command]] [:value :any]]]]}
  test-command
  "How project `name`'s full test suite is run, as its registry entry declares it under
   :test-command: an argv, run in a session's worktree, or {:project-command <ref>}, the session's
   declared project-command — and nil when the entry, or the project, declares none. Any other
   value answers {:error :undeclared-test-command :value v}, never nil: a misspelt declaration
   would otherwise read as no suite at all. `name` may be a keyword."
  [name]
  (let [v (:test-command (get-project (clojure.core/name name)))]
    (cond (nil? v)           nil
          (test-command? v)  v
          :else              {:error :undeclared-test-command :value v})))

(defn ^{:malli/schema [:=> [:cat :string] [:vector :string]]}
  stores
  "Every git store behind the checkout at `dir`, absolute, whatever its layout, asked of the tool
   that keeps it rather than read from a pointer: for a jj repository or any workspace of one, the
   store jj names (`jj git root`); for git — a repository of its own, a linked worktree or one
   whose git directory is kept apart — its git directory and the common one it shares. Empty when
   neither answers, or there is no such directory."
  [dir]
  (cond
    (not (fs/directory? (str dir))) []
    (jj/repo? dir)
    (vec (remove nil? [(jj/git-store dir)]))
    :else
    (let [r (launch/sh! {:dir (str dir) :timeout-ms 120000}
                        "git" "rev-parse" "--path-format=absolute" "--git-common-dir" "--git-dir")]
      (if (zero? (:exit r))
        (vec (distinct (remove str/blank? (str/split-lines (:out r)))))
        []))))
