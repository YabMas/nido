(ns nido.platform.phonehome
  "A fire-and-forget message from a clutch to the mothership — or, on a machine not yet adopted, to
   the legacy home, which holds the nido project.

   How the message travels is this namespace's secret. Today it is a spool in the destination's
   home: send! writes one file under <home>/phonehome/inbox/, whole or not at all, and returns; the
   destination's intake host reads them with pending and, once it has emitted each, acknowledges it
   with ack!, which moves it to received/. So a
   send never waits on, or fails because of, the destination's services, and adoption carries what
   waits into ~/.nido/homes/mothership with the rest of the legacy home. A mothership on another machine
   would want another backing (a GitHub issue, say); send!, pending and ack! are the only things
   that would change."
  (:require
   [babashka.fs :as fs]
   [clojure.edn :as edn]
   [nido.platform.clutch :as clutch]))

(def ^:private kinds
  "The kinds of message the mothership takes up — each has a built-in trigger of the nido project."
  #{:defect :daily-report})

(defn- destination
  "The home messages go to: the mothership's, or the legacy home before adoption."
  []
  (let [[tag v] (clutch/current)]
    (when (= :refused tag) (throw (ex-info (:why v) (assoc v :refused :no-clutch))))
    (if (= :legacy tag)
      v
      (or (some #(when (:mothership? %) (:home %)) (clutch/clutches))
          (throw (ex-info "this machine's clutches.edn names no mothership" {:refused :no-mothership}))))))

(defn ^{:malli/schema [:=> [:cat] :string]}
  origin
  "The clutch a message sent from this process names as its origin: the current clutch's name, or
   \"legacy\" on a machine not yet adopted."
  []
  (let [[tag v] (clutch/current)]
    (case tag :clutch (:name v) :legacy "legacy" :refused (throw (ex-info (:why v) (assoc v :refused :no-clutch))))))

(defn- inbox [home] (str (fs/path home "phonehome" "inbox")))
(defn- received-dir [home] (str (fs/path home "phonehome" "received")))
(defn- rejected-dir
  "Where pending puts a file in the inbox that is no message. Not received/: a message is
   acknowledged only by ack!, after its event, and only received/ answers a hand-off as done."
  [home]
  (str (fs/path home "phonehome" "rejected")))

(defn- publish!
  "Put message `msg` into `home`'s inbox under its id, whole or not at all, unless a message under
   that id was handed off there already — pending or acknowledged. The one way anything is written
   into a spool: each writer writes a temp file of its own, then links it into place, which fails
   rather than replaces when another writer got there first, so two hand-offs of one id at once
   leave one whole message and neither ever exposes a part of one."
  [home {:keys [id] :as msg}]
  (let [dir  (inbox home)
        file (fs/path dir (str id ".edn"))]
    (when-not (or (fs/exists? file) (fs/exists? (fs/path (received-dir home) (str id ".edn"))))
      (fs/create-dirs dir)
      (let [tmp (fs/path dir (str "." id "." (random-uuid) ".tmp"))]
        (try
          (spit (str tmp) (pr-str msg))
          (try (java.nio.file.Files/createLink file tmp)
               (catch java.nio.file.FileAlreadyExistsException _ nil))
          (finally (fs/delete-if-exists tmp)))))))

(defn- parse-message
  "The message `raw` is — {:id :kind :body :origin :sent-at} — or nil when it is not one. The parse
   point for what pending reads."
  [raw]
  (when (and (map? raw) (kinds (:kind raw)) (string? (:id raw)) (string? (:origin raw)))
    (select-keys raw [:id :kind :body :origin :sent-at])))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  send!
  "Hand {:kind :body} from the current clutch to the mothership — the legacy home on a machine not
   yet adopted — and return {:id :kind} once it is handed off, whether or not that home's services
   run. The kind is :defect or :daily-report; any other is refused (ex-data :refused
   :kind-refused) and nothing is sent. Under a given :id — one a caller recorded before sending —
   a message already handed off under it, pending or acknowledged, is not handed off again; without
   one a fresh id is minted."
  [{:keys [kind body id]}]
  (when-not (kinds kind)
    (throw (ex-info (str "phonehome carries :defect and :daily-report, not " (pr-str kind))
                    {:refused :kind-refused :kind kind})))
  (let [home (destination)
        id   (or id (str (System/currentTimeMillis) "-" (subs (str (random-uuid)) 0 8)))
        msg  {:id id :kind kind :body body :origin (origin) :sent-at (str (java.time.Instant/now))}]
    (publish! home msg)
    {:id id :kind kind}))

(defn- dest-home []
  (let [[tag v] (clutch/current)]
    (case tag :clutch (:home v) :legacy v :refused (throw (ex-info (:why v) (assoc v :refused :no-clutch))))))

(defn ^{:malli/schema [:=> [:cat] [:sequential :map]]}
  pending
  "In this clutch's home — the destination — the messages handed off and not yet acknowledged,
   oldest first, each {:id :kind :body :origin :sent-at}. A message stays pending until `ack!`, so
   a reader that emits before it acknowledges loses none to a crash in between. A file that is not
   a message — or not one ack! could find by its id — is moved aside to rejected/, never answered
   and never taken for acknowledged, so a hand-off under its id is made again."
  []
  (let [home (dest-home)
        dir  (inbox home)]
    (if-not (fs/exists? dir)
      []
      (vec
       (for [f (sort-by str (fs/glob dir "*.edn"))
             :let [m (some-> (parse-message (try (edn/read-string (slurp (str f))) (catch Exception _ nil)))
                             (as-> m (when (= (str (:id m) ".edn") (str (fs/file-name f))) m)))
                   _ (when-not m
                       (fs/create-dirs (rejected-dir home))
                       (try (fs/move f (fs/path (rejected-dir home) (str (fs/file-name f) "." (random-uuid)))
                                     {:atomic-move true})
                            (catch Exception _ nil)))]
             :when m]
         m)))))

(defn ^{:malli/schema [:=> [:cat :string] :any]}
  ack!
  "In the destination home, acknowledge the pending message `id`: after it, `pending` no longer
   answers it. Acknowledging one already acknowledged, or none, changes nothing."
  [id]
  (let [home (dest-home)
        f    (fs/path (inbox home) (str id ".edn"))]
    (when (fs/exists? f)
      (fs/create-dirs (received-dir home))
      (try (fs/move f (fs/path (received-dir home) (str id ".edn")) {:atomic-move true})
           (catch java.nio.file.NoSuchFileException _ nil)
           ;; handed off again after it was acknowledged once: it is received already
           (catch java.nio.file.FileAlreadyExistsException _ (fs/delete-if-exists f))))
    nil))
