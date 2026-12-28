(ns nido.platform.lock
  "A clutch-wide mutex, keyed by name.

   nido runs many sessions on one laptop, and some of the things a session does
   size themselves as if they owned it — a full Dockerized CI suite is eight
   containers before anything else starts. Two at once do not take twice as
   long; they take longer than that AND come back unreadable, because every job
   trips its own wall-clock timeout at the same moment. A named lock lets a
   project declare that one of its commands is machine-exclusive, without
   either caller having to know the other exists.

   A name is held by the thread that took it, which may take it again; every other
   thread of its process waits for it as another process does.

   HIDES what says that a name is held: an OS lock on the name's file, which the
   holding process keeps for as long as it holds the name. The kernel gives it up as
   that process ends, however it ends, so a killed holder's claim is free at once and
   nothing is judged by a pid, which repeats between containers, or by a clock, which
   jumps as a laptop wakes. What the file says — who holds it, since when — is for
   people to read and decides nothing: a claim torn as it was written wedges nobody.

   Taking, dropping and looking at names is done one at a time, under one more OS lock,
   held for no longer than that takes. So a claim appears with its holder's record or
   not at all, and a file is only ever deleted by its holder or while nobody holds it."
  (:require
   [babashka.fs :as fs]
   [clojure.edn :as edn]
   [clojure.string :as str]
   [nido.platform.clutch :as clutch]
   [nido.platform.io :as io])
  (:import
   [java.nio ByteBuffer]
   [java.nio.channels FileChannel]
   [java.nio.file OpenOption StandardOpenOption]))

(defn ^{:malli/schema [:=> [:cat] :Path]}
  locks-dir
  "Where locks live. Under the current clutch's home, which it asks platform-clutch for as
   nido-home does, so a lock outlives any one session and is visible to every session of the
   clutch."
  []
  (fs/path (let [[tag v] (clutch/current)]
             (case tag :clutch (:home v) :legacy v :refused (throw (ex-info (:why v) (assoc v :refused :no-clutch)))))
           "locks"))

(defn- lock-path [lock-name]
  (fs/path (locks-dir)
           (str (str/replace (str lock-name) #"[^A-Za-z0-9._-]" "_") ".lock")))

(defonce ^:private held
  ;; lock file -> {:thread :holds :channel :record}: the names this process holds. The OS lock is the
  ;; process's and is lost when it closes any channel on the file, so no file named here is opened.
  (atom {}))

(defn- one-at-a-time
  "Run `f` on lock `lock-name`'s file while no other thread or process looks at, takes or drops a name.
   An interrupt never keeps `f` from being run — a drop that was not made would hold the name for as
   long as this process lives — and is kept for the caller."
  [lock-name f]
  (let [path         (str (lock-path lock-name))
        guard        (str (fs/path (locks-dir) ".guard"))
        interrupted? (volatile! false)
        started?     (volatile! false)]
    (try
      (loop []
        (when (Thread/interrupted) (vreset! interrupted? true))
        (let [r (try (io/with-file-lock guard #(do (vreset! started? true) (f path)))
                     ;; an interrupt while the guard is waited for closes its file
                     (catch Exception e
                       (if (and (not @started?) (Thread/interrupted))
                         (do (vreset! interrupted? true) ::again)
                         (throw e))))]
          (if (= ::again r) (recur) r)))
      (finally (when @interrupted? (.interrupt (Thread/currentThread)))))))

(defn- open-locked
  "A channel on `path`, which `options` open, that holds its OS lock; nil where another process does."
  ^FileChannel [path & options]
  (let [ch (FileChannel/open (fs/path path) (into-array OpenOption options))
        ok (volatile! false)]
    (try (when (.tryLock ch) (vreset! ok true) ch)
         (finally (when-not @ok (.close ch))))))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :map]]}
  holder
  "Who holds `lock-name`, as its claim says — {:pid :host :label :since}, empty where the claim does
   not read — or nil if nobody does. A lock whose owner is gone reads as free — callers never have to
   reason about staleness themselves."
  [lock-name]
  (one-at-a-time lock-name
    (fn [path]
      (or (:record (get @held path))
          (when (fs/exists? path)
            (if-let [ch (open-locked path StandardOpenOption/WRITE)]
              (.close ch)
              (let [r (try (edn/read-string (slurp path)) (catch Exception _ nil))]
                (if (map? r) r {}))))))))

(defn- write-record! [^FileChannel ch record]
  (let [bytes (ByteBuffer/wrap (.getBytes (pr-str record) "UTF-8"))]
    (.truncate ch 0)
    (while (.hasRemaining bytes) (.write ch bytes))))

(defn- claim!
  "One attempt. True if this thread now holds the lock, once more where it held it already: a
   command may be composed by another command."
  [lock-name label]
  (one-at-a-time lock-name
    (fn [path]
      (if-let [mine (get @held path)]
        (when (= (Thread/currentThread) (:thread mine))
          (swap! held update-in [path :holds] inc)
          true)
        (when-let [ch (open-locked path StandardOpenOption/CREATE StandardOpenOption/WRITE)]
          (let [record {:pid   (.pid (java.lang.ProcessHandle/current))
                        :host  (or (not-empty (System/getenv "HOSTNAME"))
                                   (try (.getHostName (java.net.InetAddress/getLocalHost)) (catch Exception _ "host")))
                        :label label
                        :since (str (java.time.Instant/now))}]
            (try (write-record! ch record)
                 (catch Throwable t (.close ch) (throw t)))
            (swap! held assoc path {:thread (Thread/currentThread) :holds 1 :channel ch :record record})
            true))))))

(defn ^{:malli/schema [:=> [:cat :string] :boolean]}
  release!
  "Drop this thread's hold on `lock-name` — free once each of its takings was dropped — or clear away
   the claim of a holder that is gone. One that another thread or process holds is left to it. Whether
   the lock was freed or cleared away."
  [lock-name]
  (one-at-a-time lock-name
    (fn [path]
      (if-let [{:keys [thread holds channel]} (get @held path)]
        (cond
          (not= (Thread/currentThread) thread) false
          (< 1 holds) (do (swap! held update-in [path :holds] dec) false)
          :else (try (fs/delete-if-exists path) true
                     (finally (swap! held dissoc path) (.close ^FileChannel channel))))
        (if-let [ch (when (fs/exists? path) (open-locked path StandardOpenOption/WRITE))]
          (try (fs/delete-if-exists path) true (finally (.close ch)))
          false)))))

(defn ^{:malli/schema [:=> [:cat :string :string :map] :boolean]}
  acquire!
  "Take `lock-name`, waiting up to `:wait-ms` for the current holder to finish.
   Returns true if acquired. `:on-wait` is called once with the holder map when
   the caller starts waiting, so a CLI can say who it is waiting for rather
   than appearing to hang."
  [lock-name label {:keys [wait-ms poll-ms on-wait] :or {wait-ms 0 poll-ms 2000}}]
  (or (claim! lock-name label)
      (let [deadline (+ (System/currentTimeMillis) (long wait-ms))]
        (when (and on-wait (pos? wait-ms))
          (on-wait (holder lock-name)))
        (loop []
          (cond
            (claim! lock-name label) true
            (> (System/currentTimeMillis) deadline) false
            :else (do (Thread/sleep (long poll-ms)) (recur)))))))

(defn ^{:malli/schema [:=> [:cat :string :string :map [:=> [:cat] :any]] :any]}
  with-lock*
  "Run `f` holding `lock-name`, releasing it however `f` leaves. Throws if the
   lock cannot be taken within `:wait-ms`, naming the holder — a caller that
   silently ran anyway would be the bug this namespace exists to prevent."
  [lock-name label opts f]
  (if (acquire! lock-name label opts)
    (try (f) (finally (release! lock-name)))
    (throw (ex-info (str "Could not acquire lock: " lock-name)
                    {:lock lock-name
                     :holder (holder lock-name)
                     :waited-ms (:wait-ms opts 0)}))))
