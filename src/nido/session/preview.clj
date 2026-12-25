(ns nido.session.preview
  "A session's code served as a dashboard, by a process of its own: how a person sees what an
   agent changed before it lands.

   HIDES how a preview is built and kept: its classpath — the `src`, the `resources`
   and the libraries of the session's runtime checkout, then the dependencies of the process asking
   from outside nido's own tree — the port it holds for as long as this process lives, and that a
   refresh is a sync of the checkout followed by a restart of the process. A caller that frames the preview inside a page of its own reaches it by
   `forward!`, so that page keeps one origin; a caller that opens a whole page of the preview asks
   for its loopback `url`, so the page and every request it makes — its stream, its links — are
   the preview's own. A preview's own process is a dashboard that drives no side chat
   (`previewing?`).

   A restart rather than a reload: a fresh process reads the checkout as it is, so what the preview
   shows never depends on what an earlier version of the code left loaded. It costs under a second,
   and it is why the preview cannot hold anything that must outlive a turn — a conversation lives
   in `nido.session.chat`, in the long-lived process, for exactly that reason.

   Only nido can be previewed this way: the process runs nido's own dashboard task out of the
   checkout. A preview whose process dies is started again by the next `forward!` or `url`. Its pid and
   port are written under nido's home, so a process left by a dashboard that has since restarted is
   stopped rather than leaked; its port is never reused from the record — every start takes the
   port platform-process picks for the preview."
  (:require [babashka.classpath :as cp]
            [org.httpkit.client :as http]
            [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [nido.platform.clutch :as clutch]
            [nido.platform.core :as core]
            [nido.platform.launch :as launch]
            [nido.platform.process :as proc]
            [nido.session.lifecycle :as lifecycle])
  (:import (java.net Socket)))

(defonce ^:private previews
  ;; [project session] -> {:port int :proc process :code dir}
  (atom {}))

(def ^:private start-timeout-ms 20000)

(def ^:private preview-env
  "Set in a preview's own process. A preview is a dashboard, so without it the catalog it serves
   would forward to a preview of its own."
  "NIDO_PREVIEW")

(defn- port-owner [[project session]] (str "preview:" project "/" session))

(defn- free-port
  "A port for preview `k`, which platform-process picks in the clutch's band and holds in the port
   ledger for the preview until it stops, so nothing else is handed it between the pick and the
   bind."
  [k]
  (binding [proc/*port-owner* (port-owner k)]
    (proc/find-available-port (proc/deterministic-port (port-owner k) 20000 30000) 200)))

(defn- listening? [port]
  (try (with-open [_ (Socket. "127.0.0.1" (int port))] true) (catch Exception _ false)))

(defn- in-tree
  "Where `entry`, a classpath entry, lies in the tree at `root`, relative to it (\"\" for the root
   itself); nil for one outside it. The two may spell the tree differently: a dashboard runs its
   release through a link (`core/dashboard`), so its own paths name the link, while a library's
   are resolved to the release itself."
  [root entry]
  (some (fn [spell]
          (let [root (spell root) entry (spell entry)]
            (when (fs/starts-with? entry root) (str (fs/relativize root entry)))))
        [(comp fs/normalize fs/absolutize) fs/canonicalize]))

(defn- classpath
  "The checkout's own `src` and `resources`, then every other entry of this process's classpath: one
   in the tree this process runs (`core/loaded-root`, a release's copy in a dashboard running
   one) — a library nido keeps beside its own code — as the checkout has it, and every dependency
   from outside it, jar or directory, as it is. The checkout shares those unless it changed
   `bb.edn`."
  [code-dir]
  (let [root (core/loaded-root)]
    (->> (str/split (or (cp/get-classpath) "") #":")
         (remove str/blank?)
         (map #(if-let [path (in-tree root %)] (str (fs/path code-dir path)) %))
         (concat [(str (fs/path code-dir "src")) (str (fs/path code-dir "resources"))])
         distinct
         (str/join ":"))))

(defn- code-dir
  "Where a session's code is read from: its runtime's checkout after a sync, or its worktree when
   the runtime runs out of one — or when no runtime is up for it at all, since a session that is
   down still has its code in its worktree. A sync that refuses for any other reason (the members'
   working copies conflict) throws."
  [project session]
  (let [opts {:project (name project)}
        wt   (:wt-path (lifecycle/session-coords session opts))]
    (try (or (lifecycle/sync! wt) wt)
         (catch clojure.lang.ExceptionInfo e
           (if (= :no-session (:reason (ex-data e))) wt (throw e))))))

(defn- pid-file [[project session]]
  (str (fs/path (core/nido-home) "previews" (str project "--" session ".edn"))))

(defn- stop-recorded!
  "Stop the process a previous dashboard recorded for `k`, if it is still running, and forget the
   record. Its port is never reused from it: a start takes the port platform-process picks, which
   a record carried from another band — or let go of since — is not."
  [k]
  (let [f (pid-file k)]
    (when (fs/exists? f)
      (let [{:keys [pid]} (try (edn/read-string (slurp f)) (catch Exception _ nil))]
        (when-let [h (some-> pid long java.lang.ProcessHandle/of (.orElse nil))]
          (when (.isAlive h) (.destroy h)))
        (fs/delete-if-exists f)
        nil))))

(defn- handle ^java.lang.ProcessHandle [pid]
  (some-> pid long java.lang.ProcessHandle/of (.orElse nil)))

(defn- alive? [pid] (boolean (some-> (handle pid) .isAlive)))

(defn- end-tree!
  "End process `pid` and every process below it, and wait up to 5 s for it to exit."
  [pid]
  (when-let [h (handle pid)]
    (doseq [^java.lang.ProcessHandle d (cons h (iterator-seq (.iterator (.descendants h))))]
      (.destroy d))
    (deref (.onExit h) 5000 nil)))

(defn- start!
  "Start the preview of `k` from `dir` on `port`: an owned process in its clutch's operator
   Enclosure, outliving this dashboard — the next one finds it by its record."
  [k dir port]
  (let [sp (launch/start-owned! (launch/operator-enclosure)
                                (launch/argv-in dir (assoc (clutch/child-env) preview-env "1")
                                                ["bb" "--classpath" (classpath dir) "-e"
                                                 (str "(require 'tasks.nido-ui) (tasks.nido-ui/start \":port\" \"" port
                                                      "\" \":owner\" " (pr-str (pr-str (port-owner k))) ")")])
                                {:in :kept :out :kept :err :kept} :enclosure)
        _  (when-not (:started sp)
             (throw (ex-info (str "The preview could not be started: " (:because sp)) {:dir dir :port port})))
        pid (:pid sp)
        deadline (+ (System/currentTimeMillis) start-timeout-ms)]
    (loop []
      (cond
        (listening? port) nil
        (not (alive? pid)) (throw (ex-info "The preview process exited while starting"
                                           {:dir dir :port port}))
        (> (System/currentTimeMillis) deadline) (do (end-tree! pid)
                                                    (throw (ex-info "The preview did not start"
                                                                    {:dir dir :port port})))
        :else (do (Thread/sleep 100) (recur))))
    (swap! previews assoc k {:port port :pid pid :code dir})
    (fs/create-dirs (fs/parent (pid-file k)))
    (spit (pid-file k) (pr-str {:pid pid :port port}))
    (str "http://localhost:" port)))

(defn- stop-running! [k]
  (some-> (:pid (get @previews k)) end-tree!))

(defn ^{:malli/schema [:=> [:cat] :boolean]}
  previewing?
  "Whether this process is a preview: a dashboard serving a session's code, which drives no side
   chat and forwards to no preview of its own."
  []
  (boolean (System/getenv preview-env)))

(defn- release!
  "Give up preview `k`'s port: stop its process — the one cached here, which a start that threw
   after caching it has recorded nowhere else, and the one a previous dashboard recorded — and
   forget every copy of the port kept here, the cached entry and the recorded one, before the
   ledger lets it go, so no later start binds a port another owner may since have picked."
  [k]
  (stop-running! k)
  (stop-recorded! k)
  (swap! previews dissoc k)
  (proc/release-ports! (port-owner k)))

(defn- running-url
  "The URL `session`'s preview answers on, starting it — after a sync of its runtime checkout —
   when it is not running."
  [project session]
  (let [k [(name project) session]
        {:keys [port pid]} (get @previews k)]
    (locking previews
      (if (and pid (alive? pid) (listening? port))
        (str "http://localhost:" port)
        (let [dir (do (stop-recorded! k) (code-dir project session))]
          ;; a start that throws leaves no preview running, so its port goes back to the ledger
          (try (start! k dir (free-port k))
               (catch Exception e (release! k) (throw e))))))))

(def ^:private forwarded-headers ["content-type" "accept" "datastar-request"])

(defn ^{:malli/schema [:=> [:cat :any :string :map] [:maybe :map]]}
  forward!
  "Answer ring request `req` as `session`'s preview answers it, starting the preview when it is not
   running: its status, its content type and its whole body. nil in a preview's own process, where
   there is nothing further to forward to and the caller answers itself. A preview that will not
   start, or does not answer, is a 502 saying why — never the caller's own answer, which would show
   the dashboard's code as if it were the session's."
  [project session {:keys [request-method uri query-string headers body]}]
  (when-not (previewing?)
    (try
      (let [resp @(http/request {:method  request-method
                                 :url     (str (running-url project session) uri
                                               (when query-string (str "?" query-string)))
                                 :headers (select-keys headers forwarded-headers)
                                 :body    (some-> body slurp)
                                 :as      :text
                                 :timeout 15000})]
        (if-let [e (:error resp)]
          {:status 502 :headers {"Content-Type" "text/plain; charset=utf-8"}
           :body (str "The preview did not answer: " (ex-message e))}
          {:status  (:status resp)
           :headers (cond-> {}
                      (get-in resp [:headers :content-type])
                      (assoc "Content-Type" (get-in resp [:headers :content-type])))
           :body    (:body resp)}))
      (catch Exception e
        {:status 502 :headers {"Content-Type" "text/plain; charset=utf-8"}
         :body (str "The preview did not start: " (ex-message e))}))))

(defn ^{:malli/schema [:=> [:cat :any :string] :any]}
  refresh!
  "Sync `session`'s runtime checkout and restart its preview on the port platform-process picks for
   it — the one it held, while that is still free — returning once the new process answers. Throws when the sync refuses — the members' working copies conflict —
   leaving the running preview as it was, since nothing is stopped before the sync; and throws
   when the new process does not start, leaving none running."
  [project session]
  (let [k [(name project) session]]
    (locking previews
      (let [dir (code-dir project session)]
        (stop-running! k)
        (try (start! k dir (free-port k))
             (catch Exception e (release! k) (throw e)))
        nil))))

(defn ^{:malli/schema [:=> [:cat :any :string] [:maybe :string]]}
  url
  "The loopback URL `session`'s preview answers on, for a page opened whole in a tab of its own —
   its every request then the preview's — starting the preview when it is not running. nil in a
   preview's own process. Throws when the preview will not start."
  [project session]
  (when-not (previewing?)
    (let [port (some->> (running-url project session) (re-find #":(\d+)$") second)]
      (str "http://127.0.0.1:" port))))

(defn ^{:malli/schema [:=> [:cat :any :string] :any]}
  stop!
  "Stop `session`'s preview — the process this dashboard started, or one an earlier dashboard
   left recorded — and give its port back to the ledger, so none serves it until the next
   `forward!` or `url` starts one on a port picked then."
  [project session]
  (let [k [(name project) session]]
    (locking previews
      (release! k)
      nil)))
