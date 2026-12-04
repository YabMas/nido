(ns nido.coordinator.record.session-events
  "What a Claude Code session reported about itself through nido's hooks, one append-only log
   per claude session id.

   The entries are FACTS — a session started, a prompt was submitted, a turn stopped, a
   permission was denied, a session ended — never decisions. Whether a prompt was nido's or a person's, and what a
   stop means for a run, is read off them by the driver; nothing here knows."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [nido.coordinator.record.clock :as clock]
            [nido.coordinator.record.state :as cstate]
            [nido.platform.clutch :as clutch]
            [nido.platform.io :as io]))

(def kinds
  "The events a session reports, by the hook that reports each."
  #{:session-start :prompt :stop :permission-denied :notification :session-end})

(def SessionEvent
  [:map
   [:event (into [:enum] kinds)]
   [:at string?]
   [:cwd {:optional true} [:maybe string?]]
   [:permission-mode {:optional true} [:maybe string?]]])

(defn ^{:malli/schema [:=> [:cat :string :map] :boolean]}
  append!
  "Record one event for the claude session `session-id`, stamped with the time it was recorded
   when it carries none. Answers whether it was recorded.

   Never throws: its caller is a hook, and a hook that cannot record must still let the session
   proceed — a nido fault may cost an event, never a person's turn. Appends are serialised per
   session, so two hooks firing at once each land whole."
  [session-id event]
  (try
    (let [path (cstate/session-events-path session-id)
          ;; A path under this home is written relative to it, so a log adopt or split carries
          ;; into another home names that home's files (`clutch/home-refs`).
          line (str (pr-str (clutch/home-refs (str (cstate/nido-root)) (merge {:at (clock/now-iso)} event))) "\n")]
      (io/with-file-lock (io/lock-path-for path)
        (fn []
          (fs/create-dirs (fs/parent path))
          ;; A writer killed mid-append leaves a torn last line; end it first, so this event
          ;; lands on a line of its own instead of fusing with the torn one.
          (let [torn? (and (fs/exists? path) (pos? (fs/size path))
                           (with-open [f (java.io.RandomAccessFile. (str path) "r")]
                             (.seek f (dec (.length f)))
                             (not= (int \newline) (.read f))))]
            (spit path (if torn? (str "\n" line) line) :append true))))
      true)
    (catch Throwable _ false)))

(defn- read-log
  "`events-since`'s answer for `session-id` after `cursor`, with :unparsed — how many of the lines
   it read did not parse and were skipped — so a reader that must name what it could not read can."
  [session-id cursor]
  (let [home  (str (cstate/nido-root))
        path  (cstate/session-events-path session-id)
        text  (if (fs/exists? path) (slurp path) "")
        whole (subs text 0 (or (some-> (str/last-index-of text "\n") inc) 0))
        lines (if (= "" whole) [] (str/split-lines whole))
        from  (or cursor 0)
        read  (mapv #(try (edn/read-string %) (catch Exception _ ::unparsed)) (drop from lines))]
    {:events   (into [] (comp (remove #{::unparsed}) (map #(clutch/resolve-home-refs home %))) read)
     :cursor   (max from (count lines))
     :unparsed (count (filter #{::unparsed} read))}))

(defn ^{:malli/schema [:=> [:cat :string [:maybe :int]] :map]}
  events-since
  "The events recorded for `session-id` after `cursor`, oldest first, as {:events [...] :cursor n}.
   A nil cursor reads from the start; the returned cursor is what to pass next. A session with no
   log has no events. A line that does not parse is skipped — and still counted, so a cursor never
   points back into it. Only lines ended by their newline are read or counted: this reads without
   the writers' lock, and a line still being appended is read whole on a later call, not skipped.
   An event names its home's files relative to the home it was written in, and they are read
   under this one (`clutch/resolve-home-refs`): a log adopt or split carried here still names the
   session it ran in. A :cwd written before that encoding, wholly a path under a home this
   clutch's records can have been carried from, is rebased whole."
  [session-id cursor]
  (select-keys (read-log session-id cursor) [:events :cursor]))

(defn- written-since
  "The conversation ids whose logs were written at or after `since-ms`."
  [since-ms]
  (let [dir (fs/parent (cstate/session-events-path "_"))]
    (if-not (fs/directory? dir)
      []
      (for [^java.io.File f (.listFiles (fs/file dir))
            :when (and (str/ends-with? (.getName f) ".edn") (>= (.lastModified f) since-ms))]
        (str/replace (.getName f) #"\.edn$" "")))))

(defn ^{:malli/schema [:=> [:cat :int] [:vector :map]]}
  prompts-since
  "Every prompt recorded at or after `since-ms`, epoch milliseconds, in any conversation, as
   {:at :cwd :prompt}, oldest first. Only logs written to since then are read, so the cost follows
   recent activity, not every conversation ever recorded. A prompt whose time does not parse is
   left out."
  [since-ms]
  (->> (for [id (written-since since-ms)
             ev (:events (events-since id nil))
             :when (= :prompt (:event ev))
             :let  [ms (try (.toEpochMilli (java.time.Instant/parse (str (:at ev))))
                            (catch Exception _ nil))]
             :when (and ms (>= ms since-ms))]
         (select-keys ev [:at :cwd :prompt]))
       (sort-by :at)
       vec))

(defn ^{:malli/schema [:=> [:cat [:? :int]] [:vector :map]]}
  conversations
  "Every recorded conversation with the cwd and time of its last event that carried a cwd, as
   {:id :cwd :last-at-ms} — what ties a conversation to the session it ran in. Given `since-ms`,
   epoch milliseconds, only the logs written to at or after it are read, so the cost follows
   recent activity. A log with no such event, or whose time does not parse, names no
   conversation."
  ([] (conversations nil))
  ([since-ms]
   (let [dir (fs/parent (cstate/session-events-path "_"))]
     (if-not (fs/directory? dir)
       []
       (vec (for [id   (if since-ms
                         (written-since since-ms)
                         (for [^java.io.File f (.listFiles (fs/file dir))
                               :when (str/ends-with? (.getName f) ".edn")]
                           (str/replace (.getName f) #"\.edn$" "")))
                  :let  [ev   (->> (:events (events-since id nil)) (filter :cwd) last)
                         ms   (try (.toEpochMilli (java.time.Instant/parse (:at ev)))
                                   (catch Exception _ nil))]
                  :when ms]
              {:id id :cwd (:cwd ev) :last-at-ms ms}))))))

(defn ^{:malli/schema [:=> [:cat] [:vector :map]]}
  conversation-logs
  "Every recorded conversation's whole log, for a reader that must name what it could not read:
   {:id :cwd :events :unparsed :untimed-cwd?} — its events as `events-since` answers them from the
   start, how many of its lines did not parse, the cwd of its last event that carried one (nil
   when none did), and whether that event's time does not parse, which `conversations` answers by
   naming no conversation."
  []
  (let [dir (fs/parent (cstate/session-events-path "_"))]
    (if-not (fs/directory? dir)
      []
      (vec (for [^java.io.File f (.listFiles (fs/file dir))
                 :when (str/ends-with? (.getName f) ".edn")
                 :let [id (str/replace (.getName f) #"\.edn$" "")
                       {:keys [events unparsed]} (read-log id nil)
                       ev (->> events (filter :cwd) last)]]
             {:id id :cwd (:cwd ev) :events events :unparsed unparsed
              :untimed-cwd? (boolean (and ev (nil? (try (java.time.Instant/parse (str (:at ev)))
                                                         (catch Exception _ nil)))))})))))

(defn ^{:malli/schema [:=> [:cat] [:vector :map]]}
  chat-conversations
  "Every conversation a dashboard chat recorded running, as {:id :cwd} — what ties an
   operator's conversation, which reports no session events, to the directory it ran in. Read from
   each chat's own directory under side-chats/: its conversation.edn names the conversation and
   its cwd. A chat whose file is absent names none; one whose file exists but does not read, or
   names no conversation, answers {:unreadable <path> :why …} in its place, so a reader can say
   which chat's owner it could not tell."
  []
  (let [dir (fs/path (cstate/nido-root) "side-chats")]
    (if-not (fs/directory? dir)
      []
      (vec (for [chat (fs/list-dir dir)
                 :let [f (fs/path chat "conversation.edn")]
                 :when (fs/exists? f)
                 :let [[c why] (try [(edn/read-string (slurp (str f))) nil]
                                    (catch Exception e [nil (or (ex-message e) (.getSimpleName (class e)))]))]]
             (if (and (map? c) (string? (:acp-session-id c)))
               {:id (:acp-session-id c) :cwd (:cwd c)}
               {:unreadable (str f) :why (or why "it names no :acp-session-id")}))))))
