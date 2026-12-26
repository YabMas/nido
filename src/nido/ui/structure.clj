(ns nido.ui.structure
  "The Structure slice: a project's declared design as it stands on `main`, drawn by fukan's
   explorer inside the dashboard.

   One explorer per project, pinned to the commit `main` named when it started. Each visit to the
   slice asks jj where `main` is now, and a `main` that moved gets a new explorer over its own
   declaration; the old one is stopped and its directory deleted. Between visits nothing is polled.

   An explorer ends by itself — unused for fifteen minutes, or for a start that needs its room — and
   the next request for it, a visit's or an open page's own, starts another.

   The page reaches the explorer only through `forward`, under `/structure/explorer/<project>/`, so
   the dashboard and the drawing share one origin and the explorer's port never reaches a browser.
   The explorer's own requests are relative, which is what lets it run under that prefix
   unchanged."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [nido.design.check :as design]
            [nido.design.explorer :as explorer]
            [nido.platform.project :as project]
            [nido.ui.explorer-frame :as frame]
            [nido.platform.jj :as jj]))

(def default-view
  "The view the slice opens on: the Bands and what each may depend on — the system at the altitude
   a reader starts from. Bands claim their namespaces by prefix rather than containing them, so
   under `child` they are unplaced, and the view asks for unplaced nodes to draw them at all. Any
   other view is a pick in the page away, and stays in its address."
  "embed=1&nest=child&link=may-depend&unplaced=1&select=%5B(Band%20%3Fn)%5D")

;; project name → {:commit :dir :handle :unread}; :handle is nil when that commit declares no
;; design, or when its files could not be read, which `:unread` then says as the failure it is
(defonce ^:private held (atom {}))

(defn- main-commit
  "The commit `main` names in `dir`, or nil when it names none. `--ignore-working-copy`, because
   the project's checkout is a person's, and reading a bookmark must not snapshot their edits."
  [dir]
  (let [{:keys [exit out]} (jj/jj! dir "log" "-r" "main" "-T" "commit_id" "--no-graph"
                                   "--ignore-working-copy")]
    (when (and (zero? (long exit)) (not (str/blank? out))) (str/trim out))))

(defn- release! [{:keys [handle dir]}]
  (explorer/stop! handle)
  (when dir (fs/delete-tree dir)))

(defn ^{:malli/schema [:=> [:cat :string] :map]}
  ensure!
  "The explorer over `project`'s declaration on `main`, started or restarted as `main` requires:
   one of `{:status :starting|:serving|:failed …}` as `nido.design.explorer/address` answers, or
   `{:status :unmodelled}` when `main` declares no design, or `{:status :no-main}` when the project
   has no `main` to read. An explorer that failed is started again, since the visit that asks is
   the only retry there is; so is one that has ended, and so is a `main` whose files could not be
   read."
  [project]
  (locking held
    (let [dir    (:directory (project/get-project project))
          commit (some-> dir main-commit)
          cur    (get @held project)]
      (cond
        (nil? commit)
        {:status :no-main}

        (and (= commit (:commit cur))
             (nil? (:unread cur))
             (or (nil? (:handle cur))
                 (not (#{:failed :ended} (:status (explorer/address (:handle cur)))))))
        (if (:handle cur) (explorer/address (:handle cur)) {:status :unmodelled})

        :else
        (do (when cur (release! cur))
            (let [[base why] (try [(jj/materialize-spec-dirs! dir commit (design/spec-dirs project)) nil]
                                  (catch Exception e [nil {:status :failed :error (ex-message e)}]))
                  handle (when base (explorer/start! project base))]
              (swap! held assoc project {:commit commit :dir base :handle handle :unread why})
              (cond why    why
                    handle (explorer/address handle)
                    :else  {:status :unmodelled})))))))

(defn ^{:malli/schema [:=> [:cat :string :string [:maybe :string]] :map]}
  forward
  "Answer a request for `path` under `project`'s explorer with what the explorer answers, or with
   a notice while it is starting or after it failed (`frame/answer`). A request to one that has
   ended, or to none — a page left open across a dashboard's restart — starts it, as a visit to the
   slice does. An open page asks for nothing on its own, so only a person's use starts one."
  [project path query-string]
  (let [what   (str project "'s declared design")
        {:keys [handle unread]} (get @held project)
        begun  (or unread (when-not handle (ensure! project)))
        handle (or handle (get-in @held [project :handle]))]
    (case (:status begun)
      :unmodelled (frame/notice (str project " declares no design on main.") false)
      :no-main    (frame/notice (str project " has no main bookmark to read a design from.") false)
      (if (and (nil? handle) (= :failed (:status begun)))
        (frame/notice (str what " on main could not be read:\n\n" (:error begun)) false)
        (frame/answer handle {:path path :query-string query-string :what what :again! #(ensure! project)})))))
