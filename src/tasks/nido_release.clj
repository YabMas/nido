(ns tasks.nido-release
  "`bb nido:release [:rev <commit>]` — a person cutting a release of nido.

   A release is a commit of nido's main whose full verification (`bb nido:verify`) is green,
   published as a tag `release/<yyyy-mm-dd>-<n>` on origin, where every machine's clutch can read
   it. The mothership's services follow main through its landings; every other clutch upgrades only
   onto releases, so this verb is what moves them. Nothing cuts one on a timer: the nightly
   verification only records verdicts. It is the only code of nido's that makes or pushes a
   release tag [release-tags-only-by-release].

   HIDES how the tag is made and pushed (jj's tag, pushed by name against where jj last saw
   origin's, so the push only creates), and how the next tag's name is read from the release tags
   origin already holds — read again when another release published that name first."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [nido.platform.clutch :as clutch]
            [nido.platform.core :as core]
            [nido.platform.jj :as jj]
            [nido.platform.launch :as launch]
            [nido.platform.task-args :as task-args]
            [nido.platform.project :as project]
            [nido.platform.verdict :as verdict])
  (:import [java.nio ByteBuffer]
           [java.nio.channels FileChannel]
           [java.nio.file OpenOption StandardOpenOption]))

(def ^:private release-tag-re #"^release/(\d{4}-\d{2}-\d{2})-(\d+)$")

(defn ^{:malli/schema [:=> [:cat :string [:sequential :string]] :string]}
  next-tag
  "The name of the next release tag cut on `date` (yyyy-mm-dd), given the release tags that exist:
   `release/<date>-<n>`, n one more than the largest n among that date's tags, 1 when there is
   none — so never one that exists."
  [date existing]
  (let [ns (keep #(when-let [[_ d n] (re-matches release-tag-re (str %))]
                    (when (= d date) (parse-long n)))
                 existing)]
    (str "release/" date "-" (inc (reduce max 0 ns)))))

(defn- say [& parts] (println (apply str "release · " parts)) (flush))

(defn- complain
  "Say a refusal or a failure, on stderr."
  [& parts]
  (binding [*out* *err*] (apply say parts)))

(defn- short-id [c] (subs (str c) 0 (min 12 (count (str c)))))

(defn- origin-tags
  "The release tags checkout `dir` knows from origin, as {name commit}, read without snapshotting
   its working copy; a throw when jj cannot say."
  [dir]
  (let [{:keys [exit out err]} (jj/jj! dir "--ignore-working-copy" "tag" "list" "--remote" "origin" "release/*"
                                       "-T" "if(remote == \"origin\" && normal_target, name ++ \" \" ++ normal_target.commit_id() ++ \"\\n\")")]
    (when-not (zero? exit) (throw (ex-info (str "the release tags could not be read: " err) {})))
    (into {} (keep #(let [[n c] (str/split (str/trim %) #" ")]
                      (when (and c (re-matches release-tag-re n)) [n c])))
          (str/split-lines (str out)))))

(defn- lines [s] (vec (remove str/blank? (str/split-lines (or s "")))))

(defn- jj-out
  "The trimmed output of a jj read in `dir` that does not snapshot its working copy, or nil."
  [dir & args]
  (let [{:keys [exit out]} (apply jj/jj! dir "--ignore-working-copy" args)]
    (when (zero? exit) (str/trim (str out)))))

(defn- nido-checkout
  "The nido project's registered checkout: {:dir} or {:refused why}."
  []
  (let [dir (:directory (project/get-project "nido"))]
    (cond
      (str/blank? (str dir)) {:refused "the nido project is not registered (projects.edn) — no checkout to release from"}
      (not (jj/repo? dir))   {:refused (str "the nido project's checkout " dir " is not a jj repository")}
      :else                  {:dir (str dir)})))

(defn- resolve-main-commit
  "Revision `rev` (main@origin when nil) resolved in checkout `dir` to a full commit id, as
   {:commit id}, only when it is main@origin or an ancestor of it; otherwise {:refused why}."
  [dir rev]
  (let [rev (if (str/blank? rev) "main@origin" (str/trim rev))
        ids (some-> (jj-out dir "log" "--no-graph" "-r" rev "-T" "commit_id ++ \"\\n\"") lines)]
    (cond
      (nil? ids)           {:refused (str rev " does not resolve in " dir)}
      (not= 1 (count ids)) {:refused (str rev " names " (count ids) " commits, not one")}
      :else
      (let [c (first ids)]
        (if (seq (jj-out dir "log" "--no-graph" "-r" (str c " & ::main@origin") "-T" "commit_id"))
          {:commit c}
          {:refused (str rev " (" (short-id c) ") is not origin's main or an ancestor of it")})))))

(defn- not-the-mothership
  "nil when this process acts for the mothership or the legacy home, else why it may not release."
  []
  (let [[tag c] (clutch/current)]
    (case tag
      :legacy  nil
      :refused (:why c)
      (when-not (:mothership? c)
        (str "nido releases only from the mothership, and this is clutch " (:name c))))))

(defn- verify-child!
  "Run `bb nido:verify :rev <commit>` as a child, from nido's own checkout, acting for this
   process's clutch, its output passed through; its exit code."
  [commit]
  (let [src (core/nido-source-dir)]
    (:exit (launch/sh! {:dir src :env (clutch/child-env) :out :inherit :err :inherit
                        :timeout-ms (* 6 60 60 1000)}
                       "bb" "--config" (str src "/bb.edn") "nido:verify" ":rev" commit))))

(defn- local-tag-target
  "The commit checkout `dir`'s own tag `tag` names, or nil when it has none."
  [dir tag]
  (some-> (jj-out dir "tag" "list" (str "exact:" tag) "-T" "if(!remote && normal_target, normal_target.commit_id() ++ \"\\n\")")
          lines first))

(defn- forget-local-tag!
  "Leave checkout `dir`'s own tag `tag` as origin holds it, so that nothing pushed from `dir` later
   moves or deletes origin's: on the commit origin's tag names when origin holds one (the local tag
   is set back to it), deleted when origin holds none."
  [dir tag]
  (if-let [held (try (get (origin-tags dir) tag) (catch Exception _ nil))]
    (when (not= held (local-tag-target dir tag))
      (jj/jj! dir "--ignore-working-copy" "tag" "set" tag "-r" held "--allow-move"))
    (when (local-tag-target dir tag)
      (jj/jj! dir "--ignore-working-copy" "tag" "delete" (str "exact:" tag)))))

(defn- nothing-pushed?
  "Whether jj push result `push` says it pushed nothing: it saw origin already holding what it
   would push."
  [{:keys [out err]}]
  (str/includes? (str out err) "Nothing changed"))

(defn- publish-tag!
  "Make tag `tag` on `commit` in checkout `dir`, push it to origin and fetch. `tag` is a name origin
   held when `dir` last read it, so the push only creates: jj pushes a tag against where it last
   saw origin's, and origin refuses it when it gained that name since. {} once origin holds `tag` on
   `commit` by this push; {:released-as name} when origin holds a release tag on `commit` that this
   push did not place there, which another release published meanwhile; {:taken held} when origin
   holds `tag` on another commit, which another release published first; else {:failed why}. A
   local tag of that name origin does not hold is what an earlier release whose push failed left,
   and is replaced; one this push did not place on origin is left as origin holds it
   (`forget-local-tag!`)."
  [dir tag commit]
  (jj/fetch-origin! dir {:ignore-working-copy? true})
  (let [before (try (origin-tags dir) (catch Exception _ nil))
        named  (some (fn [[n c]] (when (= c commit) n)) before)]
    (cond
      named             {:released-as named}
      (get before tag)  (do (forget-local-tag! dir tag) {:taken (get before tag)})
      :else
      (let [left (local-tag-target dir tag)
            _    (when left (forget-local-tag! dir tag))
            set  (jj/jj! dir "--ignore-working-copy" "tag" "set" tag "-r" commit)
            push (when (zero? (:exit set))
                   (jj/jj! dir "--ignore-working-copy" "git" "push" "--remote" "origin" "--tag" (str "exact:" tag)))
            _    (jj/fetch-origin! dir {:ignore-working-copy? true})
            held (try (get (origin-tags dir) tag) (catch Exception _ nil))]
        (cond
          ;; origin holds it on the commit by this push only when the push succeeded and pushed
          (and (= commit held) push (zero? (:exit push)) (not (nothing-pushed? push))) {}

          ;; on the commit, but not by this push: another release published it meanwhile
          (= commit held) {:released-as tag}

          ;; Origin holding the name on another commit is a collision whether or not the local tag
          ;; could be set: a tag another release published from this same checkout is kept as origin
          ;; holds it, and setting it to `commit` without moving it fails.
          held
          (do (forget-local-tag! dir tag)
              {:taken held})

          (not (zero? (:exit set)))
          {:failed (str "the tag " tag " could not be made: " (:err set))}

          :else
          (do (forget-local-tag! dir tag)
              {:failed (str "origin does not hold " tag " on " (short-id commit)
                            (when (and push (not (zero? (:exit push)))) (str ": " (:err push))))}))))))

(defn- withdraw-tag!
  "Delete tag `tag` from origin and from checkout `dir`, by a push that deletes it only while origin
   holds it where `dir` last saw it — on the commit this release pushed it to. nil once origin holds
   no `tag`, else why it still does."
  [dir tag]
  (let [del  (jj/jj! dir "--ignore-working-copy" "tag" "delete" (str "exact:" tag))
        push (when (zero? (:exit del))
               (jj/jj! dir "--ignore-working-copy" "git" "push" "--remote" "origin" "--tag" (str "exact:" tag)))
        _    (jj/fetch-origin! dir {:ignore-working-copy? true})
        held (try (get (origin-tags dir) tag) (catch Exception _ ::unread))]
    (when held
      (str "origin still holds " tag
           (cond (not (zero? (:exit del))) (str ": the local tag could not be deleted: " (:err del))
                 (and push (not (zero? (:exit push)))) (str ": " (:err push))
                 (= ::unread held) ": its tags could not be read again")))))

(defn- one-release-per-commit!
  "Having published `tag` on `commit` from checkout `dir`, read origin's tags again: another release
   that published the commit under another name at the same time — a checkout of its own, a date of
   its own — went unseen by every check made before the push. {:tag tag} when no other release tag
   names the commit; otherwise `tag` is withdrawn from origin, so the commit is never left released
   twice: {:released-as other :withdrawn tag}, or {:failed why} when `tag` could not be withdrawn,
   when origin's tags could not be read again, or when the other was withdrawn meanwhile too and the
   commit is left untagged."
  [dir tag commit]
  (jj/fetch-origin! dir {:ignore-working-copy? true})
  (let [tags (try (origin-tags dir) (catch Exception e {::unread (ex-message e)}))]
    (if-let [why (get tags ::unread)]
      {:failed (str tag " was published on " (short-id commit) ", but origin's tags could not be read again to see "
                    "that no other release tag names it: " why)}
      (let [others (sort (keep (fn [[n c]] (when (and (= c commit) (not= n tag)) n)) tags))]
        (if (empty? others)
          {:tag tag}
          (if-let [why (withdraw-tag! dir tag)]
            {:failed (str (short-id commit) " was released by another release as " (str/join ", " others)
                          " while this one published " tag ", which could not be withdrawn — " why)}
            (let [left (try (filter #(= commit (get (origin-tags dir) %)) others) (catch Exception _ others))]
              (if (seq left)
                {:released-as (first left) :withdrawn tag}
                {:failed (str "another release published " (short-id commit) " as " (str/join ", " others)
                              " at the same time as this one published " tag ", and both withdrew theirs: "
                              (short-id commit) " is left untagged until the release is run again")}))))))))

(def ^:private max-publish-attempts 10)

(defn- publish-release!
  "Publish `commit` as a release tag of `date` in checkout `dir`, given `tags`, the release tags
   origin held when `dir` last read them ({name commit}): {:tag name} once origin holds it on the
   commit; {:released-as name} when another release published the commit meanwhile; else
   {:failed why}. A name another release published first is left as origin holds it, and the next
   one is taken, read from origin's tags again. Once published, the tag is withdrawn again when
   another release published the commit under another name at the same time
   (`one-release-per-commit!`): {:released-as name :withdrawn tag}."
  [dir commit date tags]
  (loop [tags tags attempt 1]
    (let [tag (next-tag date (keys tags))
          {:keys [taken failed released-as]} (publish-tag! dir tag commit)]
      (cond
        failed {:failed failed}
        released-as {:released-as released-as}
        (nil? taken) (one-release-per-commit! dir tag commit)
        :else
        (let [tags  (try (origin-tags dir) (catch Exception _ (assoc tags tag taken)))
              named (some (fn [[n c]] (when (= c commit) n)) tags)]
          (cond
            named {:released-as named}
            (>= attempt max-publish-attempts)
            {:failed (str "no free release tag name could be found: another release published each of the "
                          attempt " names tried, last " tag " — " (short-id commit) " stays untagged until the release is run again")}
            :else
            (do (say tag " was published by another release on " (short-id taken) " — taking the next name")
                (recur (assoc tags tag taken) (inc attempt)))))))))

(defn- failing-words [{:keys [failing why]}]
  (str (when why (str " — " why))
       (when (seq failing)
         (str " — failing: " (str/join ", " (map (fn [{:keys [ns test]}] (str ns (when test (str "/" test)))) failing))))))

(defn- checkout-lock
  "The file a release holds locked on checkout `dir` while it runs: one per checkout, kept in the
   checkout's own repository directory (`.jj`, else `.git`, else the checkout itself), so every
   release on that checkout locks the one same file whichever home it runs from. It is never
   deleted."
  [dir]
  (let [root (fs/canonicalize dir)
        repo (some #(let [d (fs/path root %)] (when (fs/directory? d) d)) [".jj" ".git"])]
    (fs/path (or repo root) "nido-release.lock")))

(defn- holder-path
  "The file naming the release that holds lock file `path`: written whole, locked by its writer and
   only then put in place, so whoever finds it locked has read the record of the run locking it."
  [path]
  (fs/path (str path ".holder")))

(defn- read-record
  "The holder record channel `ch` reads, as {:pid :label :since}, or nil."
  [^FileChannel ch]
  (let [buf (ByteBuffer/allocate (int (.size ch)))]
    (loop [] (when (and (.hasRemaining buf) (pos? (.read ch buf (long (.position buf))))) (recur)))
    (let [owner (try (edn/read-string (String. (.array buf) "UTF-8")) (catch Exception _ nil))]
      (when (and (map? owner) (int? (:pid owner))) owner))))

(defn- lock-holder
  "The release that last took lock file `path`, as {:pid :label :since}, read from its holder file;
   nil when none ever did. What a holder wrote stays once it lets go, until the next holder's
   record replaces it."
  [path]
  (let [hp (holder-path path)]
    (when (fs/exists? hp)
      (try (with-open [ch (FileChannel/open hp (into-array OpenOption [StandardOpenOption/READ]))]
             (read-record ch))
           (catch Exception _ nil)))))

(defn- holder-now
  "Whether another process holds lock file `path`'s holder record locked now, and if so its record:
   {:held? true :holder rec} or {:held? false}. The record is read and its lock tried through the one
   open file, so the record is the one its locker wrote. Takes nothing: a lock it could take is let
   go at once, by closing the file."
  [path]
  (let [hp (holder-path path)
        ch (try (FileChannel/open hp (into-array OpenOption [StandardOpenOption/READ StandardOpenOption/WRITE]))
                (catch java.nio.file.NoSuchFileException _ nil))]
    (if-not ch
      {:held? false}
      (try (let [rec (read-record ch)
                 lk  (try (.tryLock ch) (catch IllegalStateException _ nil))]
             (if lk {:held? false} {:held? true :holder (or rec {})}))
           (finally (.close ch))))))

(defn- gate-path
  "The file whose lock is held, briefly, around taking the release lock `path` and writing its
   holder, so that no two releases take it at once."
  [path]
  (fs/path (str path ".gate")))

(defn- open-rw ^FileChannel [path]
  (fs/create-dirs (fs/parent path))
  (FileChannel/open (fs/path path) (into-array OpenOption [StandardOpenOption/CREATE
                                                           StandardOpenOption/WRITE
                                                           StandardOpenOption/READ])))

(defn- with-gate
  "Run `(f)` holding the gate of lock file `path` (waiting the moment another holds it), and answer
   what it answers. The gate is the operating system's lock, let go when its holder's process ends."
  [path f]
  (let [g (open-rw (gate-path path))]
    (try (.lock g) (f) (finally (.close g)))))

(defn- write-holder!
  "Write this process's holder record for lock file `path`, lock it and put it in place: the locked
   record file's channel. The record is complete and locked before any release can open it."
  ^FileChannel [path]
  (let [hp  (holder-path path)
        _   (fs/create-dirs (fs/parent hp))
        tmp (fs/create-temp-file {:dir (fs/parent hp) :prefix "nido-release.holder-"})
        ch  (open-rw tmp)]
    (try
      (.write ch (ByteBuffer/wrap (.getBytes (pr-str {:pid   (.pid (java.lang.ProcessHandle/current))
                                                      :label "bb nido:release"
                                                      :since (str (java.time.Instant/now))})
                                             "UTF-8")))
      (.force ch true)
      (when-not (.tryLock ch) (throw (ex-info (str "the release's holder record " tmp " could not be locked") {})))
      (fs/move tmp hp {:replace-existing true :atomic-move true})
      ch
      (catch Exception e (.close ch) (fs/delete-if-exists tmp) (throw e)))))

(defn- try-lock!*
  "Take lock file `path` for this process: [{:lock ch :holder ch} nil], or, when another holds it,
   [nil holder-record]. Run under the gate."
  [path]
  (let [{:keys [held? holder]} (holder-now path)]
    (if held?
      [nil holder]
      (let [ch (open-rw path)
            lk (try (.tryLock ch) (catch IllegalStateException _ nil))]
        (if-not lk
          ;; its holder is letting go: its record is the last one written
          (do (.close ch) [nil (or (lock-holder path) {})])
          (try [{:lock ch :holder (write-holder! path)} nil]
               (catch Exception e (.close ch) (throw e))))))))

(defn- try-lock!
  "Lock file `path` for this process, or nil when another holds it. The lock is the operating
   system's on the open file: taking it is atomic, and it is let go when its holder's process ends,
   however it ends, so a killed release leaves nothing locked and no live holder's lock is ever
   broken. The holder's record is a file of its own, locked by it before it is put in place, so a
   release refused reads the record of the run that refused it."
  [path]
  (first (with-gate path #(try-lock!* path))))

(defn- unlock!
  "Let go of the lock `held` holds on lock file `path`. The holder record stays, so a release it
   refused still reads who that was."
  [_path {:keys [^FileChannel lock ^FileChannel holder]}]
  (try (.close holder) (finally (.close lock))))

(defn- with-checkout-lock
  "Run `(f)` holding the release lock of checkout `dir`, released however `f` leaves, and answer
   what it answers; when another release holds it, take nothing, wait for nothing and answer 2,
   naming it. Whether another holds it is read first, waiting on nothing, from the holder record
   and its lock read through one open file, so the run named is the one holding the lock. Otherwise
   taking the lock, or being refused it and reading its holder, is one step under the gate."
  [dir f]
  (let [path (checkout-lock dir)
        {:keys [held? holder]} (holder-now path)
        [held refused] (if held? [nil holder] (with-gate path #(try-lock!* path)))]
    (if held
      (try (f) (finally (unlock! path held)))
      (let [{:keys [pid since label]} refused]
        (complain "REFUSED — another release is running in " dir
                  (if pid
                    (str " (" (or label "bb nido:release") ", pid " pid ", since " since ")")
                    " (it has not said which)")
                  "; run this one again once it has finished")
        2))))

(defn- release-locked
  "The release of `rev` (main@origin when nil) from checkout `dir`, run under its release lock:
   its exit code."
  [dir rev]
  (let [{:keys [exit err]} (jj/fetch-origin! dir {:ignore-working-copy? true})]
    (if-not (zero? exit)
      (do (complain "REFUSED — origin could not be fetched in " dir ": " err) 2)
      (let [{:keys [commit refused]} (resolve-main-commit dir rev)]
        (if refused
          (do (complain "REFUSED — " refused) 2)
          (let [v (or (verdict/verdict-of commit)
                      (do (say "no verdict is kept for " (short-id commit) " — verifying it first")
                          (verify-child! commit)
                          (verdict/verdict-of commit)))]
            (cond
              (nil? v)
              (do (complain "REFUSED — " (short-id commit) " has no verdict: its verification recorded none") 2)

              (not= :green (:verdict v))
              (do (complain "REFUSED — " (short-id commit) " is " (name (:verdict v)) (failing-words v)) 1)

              :else
              (let [tags  (origin-tags dir)
                    named (some (fn [[n c]] (when (= c commit) n)) tags)]
                (if named
                  (do (complain "REFUSED — " (short-id commit) " is released already as " named) 2)
                  (let [{:keys [tag released-as withdrawn failed]}
                        (publish-release! dir commit (str (java.time.LocalDate/now)) tags)]
                    (cond
                      failed      (do (complain "FAILED — " failed) 1)
                      released-as (do (complain "REFUSED — " (short-id commit) " was released meanwhile as " released-as
                                                (when withdrawn (str "; the tag " withdrawn " this release pushed is withdrawn")))
                                      2)
                      :else       (do (say "released " (short-id commit) " as " tag) 0))))))))))))

(defn- release*
  "The release of `rev` (main@origin when nil): its exit code."
  [rev]
  (if-let [why (not-the-mothership)]
    (do (complain "REFUSED — " why) 2)
    (let [{:keys [dir refused]} (nido-checkout)]
      (if refused
        (do (complain "REFUSED — " refused) 2)
        (with-checkout-lock dir #(release-locked dir rev))))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  release
  "`bb nido:release [:rev <commit>]`: refuse, exit 2, outside the mothership (or the legacy home).
   Run the rest holding the release lock of the nido project's registered checkout, so no two
   releases there overlap: while another release holds it, refuse, exit 2, naming that release,
   having fetched, read and published nothing. Fetch origin in that checkout; resolve :rev (main@origin when not
   given) to a full commit id, refusing one that is not main@origin or an ancestor of it. Read its
   verdict; when it has none, run `bb nido:verify :rev <commit>` as a child and read the verdict it
   recorded. Refuse, naming the verdict and its failing tests or why, unless that verdict is green.
   Refuse a commit a release tag already names — also when another release publishes it while this
   one runs, before or under the name this one was about to take. Otherwise publish the tag `next-tag` names on the
   commit by a push that only creates, so no tag origin holds is moved or deleted; a release that
   lost the name to another reads origin's tags again and takes the next one, up to ten names; when
   all ten were taken, fail, exit 1, saying on stderr that no free name could be found, the commit
   left untagged. Once the tag is published, read origin's tags again: when another release tag
   names the commit — another release, from another checkout and on another date, published it at
   the same time — withdraw the tag this one pushed and refuse, exit 2, naming the tag that released
   the commit. Print the tag; exit 0 only once origin holds it, and no other release tag, on the
   commit. Refusals and failures are said on stderr."
  [& args]
  (let [[_ opts] (task-args/split-args args #{:rev})
        code (try (release* (some-> (:rev opts) str))
                  (catch Exception e
                    (complain "FAILED — " (or (ex-message e) (str (class e))))
                    1))]
    (System/exit code)))
