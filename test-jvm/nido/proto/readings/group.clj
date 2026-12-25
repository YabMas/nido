(ns nido.proto.readings.group
  "What today's functions read of the core beyond their own workstream, named: which function is asking,
   which stream is asked for, and which reads no relation declares yet."
  (:require [nido.core.domain :as d]))

(defn generic
  "Request `what` with the stream it names cut to its kind (the part before its `:`, as in
   `loop:…`), or to \"<another workstream>\" for a `<project>/<ws-id>` key, so one read of every
   loop stream counts as one input."
  [what]
  (cond-> what
    (string? (:ws what))
    (update :ws #(if-let [[_ kind] (re-find #"^([^:/]+):" %)]
                   (str kind ":…")
                   "<another workstream>"))))

(def ^:dynamic *asking*
  "Which of today's functions is asking, for a read whose request alone does not say
   (`asking-as`); nil outside one."
  nil)

(defn asking-as
  "Today's function `f`, every read made inside it recorded as `who`'s — the outermost asker's,
   where one asks inside another."
  [who f]
  (fn [& args] (binding [*asking* (or *asking* who)] (apply f args))))

(defn- held-start-read?
  "Whether core request `req` is one of the reads `work/held-start?` makes: the recovery journal of
   each project, and its stamp with those of its archives; the recovery runs, archived or not
   (`work:`); the release the core recorded as running; and which projects are registered, whose
   records those are."
  [{:keys [op ws prefix project what]}]
  (let [is? (fn [re s] (boolean (and s (re-matches re s))))]
    (case op
      :records   (or (is? #"journal:[^/]+/archive/|work:[^/]+/" prefix) (is? #"journal:[^/]+/recovery" ws))
      :stamp     (or (is? #"journal:[^/]+/archive/|work:[^/]+/|journal:[^/]+/recovery" prefix)
                     (= d/release-stream ws))
      :state     (= d/release-stream ws)
      :summaries (is? #"work:[^/]+" project)
      :observed  (= [:nido.coordinator.work/registered-projects] what)
      false)))

(defn- in-queue-read?
  "Whether core request `req` is one of the reads `work/in-queue` makes: which projects are
   registered, and what the core holds of each one's streams, by a project's name alone."
  [{:keys [op project what]}]
  (case op
    :observed                 (= [:nido.coordinator.work/registered-projects] what)
    (:stamps :project-states) (boolean (and project (re-matches #"[^:/]+" project)))
    false))

(defn- known-exception
  "The read no relation declares yet, by name, when `read`, made by relation or reading `by`, is
   one; else nil. :held-start: the board row asks whether a failed start is held on a nido defect.
   :in-queue: it asks where its queued change stands among every project's. L3's layer 12 derives
   both. Only a read made inside that question, and only one of the requests it makes, is it."
  [by read]
  (when (= :board-row by)
    (cond (and (= :held-start (:asked-by read)) (held-start-read? read)) :held-start
          (and (= :in-queue (:asked-by read)) (in-queue-read? read))     :in-queue)))

(defn named
  "Read `what` — a core request or an outside input — as it is recorded when made by relation or
   reading `by`: what names it, the function asking (:asked-by, `asking-as`) and the known exception
   it is (:exception), where it is one."
  [by what]
  (let [read (cond-> (select-keys what [:op :ws :prefix :project :what])
               *asking* (assoc :asked-by *asking*))
        exception (known-exception by read)]
    (cond-> read exception (assoc :exception exception))))
