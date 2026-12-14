(ns nido.platform.phonehome
  "A fire-and-forget message from a clutch to the mothership — or, on a machine not yet adopted, to
   the legacy home, which holds the nido project.

   How the message travels is this namespace's secret. It is a spool in the destination's home:
   send! writes one file under <home>/phonehome/inbox/, whole or not at all, and returns; the
   destination's intake host reads them with pending and, once it has emitted each, acknowledges it
   with ack!, which moves it to received/. So a send never waits on, or fails because of, the
   destination's services, and adoption carries what waits into ~/.nido/homes/mothership with the
   rest of the legacy home.

   Where the mothership lives on another machine (platform-clutch's `mothership` answers
   [:remote …]), send! writes the file into the sending clutch's own <home>/phonehome/outbox/
   instead, and the mothership fetches it: its pending first reads, over ssh, the outbox of every
   clutch of each machine clutches.edn lists as a remote, publishes each message into its own
   inbox — skipped when its id is there or in received/ already — and only then deletes it from
   the outbox. The mothership's machine reaches the others, never the reverse, so a clutch needs
   no way to its mothership: a send is still a local write, and a message lost to a crash
   between the publish and the delete is fetched again and skipped by its id."
  (:require
   [babashka.fs :as fs]
   [clojure.edn :as edn]
   [clojure.string :as str]
   [nido.platform.clutch :as clutch]
   [nido.platform.launch :as launch]))

(def ^:private kinds
  "The kinds of message the mothership takes up — each has a built-in trigger of the nido project."
  #{:defect})

(def ^:private retired-kinds
  "Kinds of message no release sends any more, which a clutch still running an older release may
   phone home: a :daily-report, which carried review-loop analyses to an improvement sweep that is
   retired. `pending` acknowledges each as it finds it and answers none, so such a message is
   dropped — never emitted, never rejected as malformed, and fetched from a remote outbox once."
  #{:daily-report})

(defn- inbox [home] (str (fs/path home "phonehome" "inbox")))
(defn- outbox [home] (str (fs/path home "phonehome" "outbox")))
(defn- received-dir [home] (str (fs/path home "phonehome" "received")))

(defn- destination
  "The spool directory a message is written into, and the directories whose holding its id means
   it was handed off already: the mothership's inbox, or the legacy home's before adoption — or,
   where the mothership lives on another machine, the current clutch's outbox, which it fetches."
  []
  (let [[tag v] (clutch/current)]
    (when (= :refused tag) (throw (ex-info (:why v) (assoc v :refused :no-clutch))))
    (if (= :legacy tag)
      {:dir (inbox v) :seen [(received-dir v)]}
      (if (= :remote (first (clutch/mothership)))
        {:dir (outbox (:home v)) :seen []}
        (let [h (or (some #(when (:mothership? %) (:home %)) (clutch/clutches))
                    (throw (ex-info "this machine's clutches.edn names no mothership" {:refused :no-mothership})))]
          {:dir (inbox h) :seen [(received-dir h)]})))))

(defn ^{:malli/schema [:=> [:cat] :string]}
  origin
  "The clutch a message sent from this process names as its origin: the current clutch's name, or
   \"legacy\" on a machine not yet adopted."
  []
  (let [[tag v] (clutch/current)]
    (case tag :clutch (:name v) :legacy "legacy" :refused (throw (ex-info (:why v) (assoc v :refused :no-clutch))))))

(defn- rejected-dir
  "Where pending puts a file in the inbox that is no message. Not received/: a message is
   acknowledged only by ack!, after its event, and only received/ answers a hand-off as done."
  [home]
  (str (fs/path home "phonehome" "rejected")))

(defn- publish!
  "Put message `msg` into spool directory `dir` under its id, whole or not at all, unless a message
   under that id is there already or in one of `seen` — pending or acknowledged. The one way
   anything is written into a spool: each writer writes a temp file of its own, then links it into
   place, which fails rather than replaces when another writer got there first, so two hand-offs of
   one id at once leave one whole message and neither ever exposes a part of one."
  [{:keys [dir seen]} {:keys [id] :as msg}]
  (let [file (fs/path dir (str id ".edn"))]
    (when-not (or (fs/exists? file) (some #(fs/exists? (fs/path % (str id ".edn"))) seen))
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
  (when (and (map? raw) (or (kinds (:kind raw)) (retired-kinds (:kind raw)))
             (string? (:id raw)) (string? (:origin raw)))
    (select-keys raw [:id :kind :body :origin :sent-at])))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  send!
  "Hand {:kind :body} from the current clutch to the mothership — the legacy home on a machine not
   yet adopted — and return {:id :kind} once it is handed off, whether or not that home's services
   run. The kind is :defect; any other is refused (ex-data :refused
   :kind-refused) and nothing is sent. Under a given :id — one a caller recorded before sending —
   a message already handed off under it, pending or acknowledged, is not handed off again; without
   one a fresh id is minted."
  [{:keys [kind body id]}]
  (when-not (kinds kind)
    (throw (ex-info (str "phonehome carries :defect, not " (pr-str kind))
                    {:refused :kind-refused :kind kind})))
  (let [dest (destination)
        id   (or id (str (System/currentTimeMillis) "-" (subs (str (random-uuid)) 0 8)))
        msg  {:id id :kind kind :body body :origin (origin) :sent-at (str (java.time.Instant/now))}]
    (publish! dest msg)
    {:id id :kind kind}))

(defn- dest-home []
  (let [[tag v] (clutch/current)]
    (case tag :clutch (:home v) :legacy v :refused (throw (ex-info (:why v) (assoc v :refused :no-clutch))))))

(defn- sh-quote [s] (str "'" (str/replace (str s) "'" "'\\''") "'"))

(def ^:private ssh-ms
  "The deadline of one ssh command against a remote's outbox."
  300000)

(defn- ssh!
  "Run the command line `command` on ssh host `host` — in that user's login shell, whichever it is —
   answering {:exit :out :err}. Never prompts: a host that would ask for a password or an unknown
   key answers a non-zero exit instead."
  [host command]
  (launch/sh! {:timeout-ms ssh-ms :in ""}
              "ssh" "-o" "BatchMode=yes" "-o" "ConnectTimeout=15" host command))

(defn- remote-sh!
  "Run POSIX shell `script` on ssh host `host`, answering {:exit :out :err}. The script is handed to
   sh rather than to the login shell ssh runs it in: under zsh's default nomatch, a glob matching no
   outbox file is an error, where sh leaves it as written for the script to skip."
  [host script]
  (ssh! host (str "sh -c " (sh-quote script))))

(defn- warn! [& parts]
  (binding [*out* *err*] (println (apply str "[phonehome] " parts))))

(defn- fetch-remote!
  "Fetch into `home`'s inbox every message waiting in an outbox of a clutch of `remote`, a machine
   {:host :machine} whose clutches phone this mothership: read them in one ssh call, publish each
   (skipped where its id is pending or received here already), then, in a second, delete what was
   published or skipped and move aside to the outbox's rejected/ what is no message. A machine that
   cannot be reached is warned of and left for the next pass; nothing is deleted there that is not
   held here first."
  [home {:keys [host machine]}]
  (let [m      (sh-quote (str/replace machine #"/+$" ""))
        listed (remote-sh! host (str "for f in " m "/homes/*/phonehome/outbox/*.edn; do "
                                     "[ -f \"$f\" ] || continue; printf '%s\\t' \"$f\"; tr -d '\\n' < \"$f\"; echo; done"))]
    (if-not (zero? (:exit listed))
      (warn! "could not read the outboxes on " host ": " (str/trim (str (:err listed))))
      (let [dest  {:dir (inbox home) :seen [(received-dir home)]}
            lines (remove str/blank? (str/split-lines (:out listed)))
            done  (for [l lines
                        :let [[path raw] (str/split l #"\t" 2)
                              m (some-> (try (edn/read-string raw) (catch Exception _ nil)) parse-message)
                              m (when (and m (= (str (:id m) ".edn") (str (fs/file-name path)))) m)]]
                    (if m
                      (do (fs/create-dirs (:dir dest)) (publish! dest m) [:held path])
                      [:rejected path]))
            done  (vec done)]
        (when (seq done)
          (let [script (str/join "; "
                                 (for [[what path] done]
                                   (if (= :held what)
                                     (str "rm -f -- " (sh-quote path))
                                     (let [rej (str (fs/parent (fs/parent path)) "/rejected")]
                                       (str "mkdir -p " (sh-quote rej) " && mv -f -- " (sh-quote path) " "
                                            (sh-quote (str rej "/" (fs/file-name path) "." (random-uuid))))))))
                r (remote-sh! host script)]
            (when-not (zero? (:exit r))
              (warn! "fetched from " host " but could not clear its outboxes (fetched again and skipped next pass): "
                     (str/trim (str (:err r)))))))))))

(declare ack!)

(defn ^{:malli/schema [:=> [:cat] [:sequential :map]]}
  pending
  "In this clutch's home — the destination — the messages handed off and not yet acknowledged,
   oldest first, each {:id :kind :body :origin :sent-at}. A message stays pending until `ack!`, so
   a reader that emits before it acknowledges loses none to a crash in between. A file that is not
   a message — or not one ack! could find by its id — is moved aside to rejected/, never answered
   and never taken for acknowledged, so a hand-off under its id is made again. A message of a
   retired kind (`retired-kinds`) is acknowledged here and not answered: it is dropped. In the
   mothership it first fetches what the clutches of every remote machine clutches.edn lists wait
   to hand off (`fetch-remote!`)."
  []
  (let [home (dest-home)
        dir  (inbox home)]
    (doseq [r (clutch/remotes)]
      (try (fetch-remote! home r)
           (catch Exception e (warn! "fetching from " (:host r) " failed: " (ex-message e)))))
    (if-not (fs/exists? dir)
      []
      (into []
       (remove #(when (retired-kinds (:kind %)) (ack! (:id %)) true))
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
