(ns nido.ui.domain
  "The Domain slice: what a project's Lexicon vocabulary says on `main`, as fukan reads it from the
   code — the readings — and fukan's explorer drawing the vocabulary's plane beside them.

   One reading per project, pinned to the commit `main` named when it started, as the Structure
   slice pins its explorer. Each visit to the slice asks jj where `main` is now; a `main` that moved
   gets a new reading of its own tree, and the old one's explorer is stopped and its directory
   deleted. Between visits nothing is polled.

   The reading is minutes of fukan on a large project, so it never runs on the request: a visit
   starts it in the background and answers `:reading` until it is done. The tree it reads is main's
   source roots and spec dirs, written out at that commit (`nido.platform.jj/materialize-tree!`),
   because the vocabulary is declared in the code and a person's checkout is not main. Once the
   reading finds a vocabulary, an explorer is started over the same tree with the `domain` plane,
   and the page frames it through `forward`, under `/domain/explorer/<project>/`, so the drawing
   shares the dashboard's origin and its port never reaches a browser."
  (:require [babashka.fs :as fs]
            [babashka.http-client :as http]
            [clojure.string :as str]
            [hiccup2.core :as h]
            [nido.design.check :as design]
            [nido.design.explorer :as explorer]
            [nido.platform.jj :as jj]
            [nido.platform.project :as project]
            [nido.ui.registry :as registry]))

(def default-view
  "The view the drawing opens on: the domain plane, each vocabulary holding its shapes and each
   shape its attributes, linked by what refers to, embeds and draws on what. The plane alone is
   not a view — fukan refuses one that names no relation to nest by."
  "embed=1&plane=domain&nest=declares-shape,attribute&link=refers-to,embeds,draws-on")

;; project name → {:commit :dir :reading (atom DomainReadings-or-{:status :reading}) :explorer handle}
(defonce ^:private held (atom {}))

(defn- main-commit
  "The commit `main` names in `dir`, or nil when it names none — read without snapshotting the
   working copy, which is a person's."
  [dir]
  (let [{:keys [exit out]} (jj/jj! dir "log" "-r" "main" "-T" "commit_id" "--no-graph"
                                   "--ignore-working-copy")]
    (when (and (zero? (long exit)) (not (str/blank? out))) (str/trim out))))

(defn- release! [{:keys [explorer dir]}]
  (explorer/stop! explorer)
  (when dir (fs/delete-tree dir)))

(defn- source-dirs
  "What a reading of `project` reads, relative to its tree: the design's source root, as its
   checkout `dir` configures it, and its spec dirs."
  [project dir]
  (vec (distinct (cons (or (:src (design/design-of project dir)) "src") (design/spec-dirs project)))))

(defn- read!
  "Read `project`'s vocabulary in `dir` into `entry`'s reading, and start the drawing once there is
   a vocabulary to draw. Runs on a thread of its own; whatever it throws is the reading's failure."
  [project dir entry]
  (let [r (try (design/domain project dir)
               (catch Exception e
                 {:status :undecidable :cause :unanswered :error (or (ex-message e) (str e))}))]
    ;; only while the entry is still the one held: a `main` that moved meanwhile released it, and
    ;; an explorer started now would draw a deleted tree until its budget ran out
    (locking held
      (when (identical? entry (get-in @held [project :entry]))
        (swap! entry assoc
               :reading r
               :explorer (when (= :read (:status r))
                           (try (explorer/start! project dir {:plane "domain"})
                                (catch Exception _ nil))))))))

(defn- answer
  "What a held entry says to the page: its reading, and where its drawing is."
  [entry]
  (let [{:keys [reading explorer]} @entry]
    (cond-> reading
      explorer (assoc :drawing (explorer/address explorer)))))

(defn ^{:malli/schema [:=> [:cat :string [:? [:maybe :map]]] :map]}
  ensure!
  "The reading of `project`'s vocabulary on `main`, started or restarted as `main` requires:
   `{:status :reading}` while fukan reads it, then what `nido.design.check/domain` answered —
   `:read` with its `:readings` and, once an explorer was started, its `:drawing` as
   `nido.design.explorer/address` answers — `:unmodelled`, or `:undecidable` with why; or
   `{:status :no-main}` when the project has no `main` to read.

   A reading fukan did not finish stays what the page shows until the person asks for it again
   with `:reread?` — a visit that restarted it silently would never let the failure be read, and
   the page's own reload while it reads would retry it without end."
  ([project] (ensure! project nil))
  ([project {:keys [reread?]}]
   (locking held
     (let [dir    (:directory (project/get-project project))
           commit (some-> dir main-commit)
           cur    (get @held project)]
       (cond
         (nil? commit)
         {:status :no-main}

         (and (= commit (:commit cur))
              (not (and reread? (= :undecidable (:status (:reading @(:entry cur)))))))
         (answer (:entry cur))

         :else
         (do (when cur (release! @(:entry cur)))
             (let [[base why] (try [(jj/materialize-tree! dir commit (source-dirs project dir)) nil]
                                   (catch Exception e [nil (ex-message e)]))
                   entry (atom {:dir base :reading {:status :reading}})]
               (swap! held assoc project {:commit commit :entry entry})
               (if base
                 (future (read! project base entry))
                 (swap! entry assoc :reading {:status :undecidable :cause :unanswered
                                              :error (str "main (" commit ") could not be written out" (when why (str ": " why)))}))
               (answer entry))))))))

(defn- notice
  "A page standing in for the drawing while it cannot answer, in the dashboard's own stylesheet so
   the frame reads as part of the page around it; `refresh?` asks the browser to try again shortly."
  [text refresh?]
  {:status  (if refresh? 503 502)
   :headers {"Content-Type" "text/html; charset=utf-8" "Cache-Control" "no-store"}
   :body    (str (h/html [:html
                          [:head [:meta {:charset "utf-8"}]
                           (when refresh? [:meta {:http-equiv "refresh" :content "2"}])
                           [:style (h/raw (registry/assembled-stylesheet))]]
                          [:body.notice-page
                           [:p.meta.notice-text text]]]))})

(defn ^{:malli/schema [:=> [:cat :string :string [:maybe :string]] :map]}
  forward
  "Answer a request for `path` under `project`'s drawing with what its explorer answers, or with a
   notice while it is starting, after it failed, or before there is one. Reads the held entry only:
   what starts one is a visit to the slice, so a page left open never starts anything."
  [project path query-string]
  (let [{:keys [explorer reading]} (some-> (get-in @held [project :entry]) deref)
        {:keys [status port error]} (when explorer (explorer/address explorer))]
    (case status
      :serving
      (try
        (let [resp (http/get (str "http://localhost:" port "/" path
                                  (when (seq query-string) (str "?" query-string)))
                             {:throw false})]
          {:status  (:status resp)
           :headers (select-keys (:headers resp) ["content-type" "cache-control"])
           :body    (:body resp)})
        (catch Exception e
          (notice (str "The drawing stopped answering: " (ex-message e)
                       "\nReload the Domain page to start it again.")
                  false)))
      :starting (notice (str "Starting fukan's explorer over " project "'s vocabulary…") true)
      :failed   (notice (str "fukan's explorer did not start:\n\n" error) false)
      (if (= :reading (:status reading))
        (notice (str "Reading " project "'s vocabulary on main…") true)
        (notice "Nothing is drawn for this project. Open the Domain page." false)))))
