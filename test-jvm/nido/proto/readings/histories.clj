(ns nido.proto.readings.histories
  "A history of commands walked through a small store of its own and the bench's engine together: each
   command is decided and committed as the core's writer does, the engine is stepped over what it
   wrote, and the caller compares the two after every commit. The store's home is made for the walk
   and removed with it; no live home is read or written."
  (:require [nido.core.domain :as d]
            [nido.core.fold :as fold]
            [nido.core.store :as store]
            [nido.libraries.murmur.engine :as engine]
            [nido.proto.readings.across :as across]
            [nido.proto.readings.bench :as bench]
            [nido.proto.readings.group :as group]
            [nido.proto.readings.vocab :as rv])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn as-sent
  "Command `c` as the writer is sent it against stream state `before`: an {:command :append-entry
   :kind :entry} numbers itself past what the stream holds and carries its entry as text; any other
   is sent as it is."
  [before {:keys [command kind entry] :as c}]
  (if (= :append-entry command)
    {:command :append-entry :after (d/latest-seq before) :content (pr-str entry)
     :row {:kind kind :at "2026-01-01T00:00:00Z" :ext "edn"}}
    c))

(defn decided
  "`d/step` of a history's `n`th command, for stream `k` in state `before` (nil where it has none):
   [state events refused]. Pure: what `walk` commits, and what a generator that chooses each command
   by where the last one left the stream reads."
  [before n [k command]]
  (let [before (or before d/empty-state)]
    (d/step before (assoc (as-sent before command) :now (+ 1000 n) :stream k))))

(defn- commit!
  "Decide `command` for stream `k` of store `s`, the `n`th of its history, and commit it as the
   writer does. Answers whether it was admitted."
  [s n [k _ :as command]]
  (let [[state events refused] (decided (store/state s k) n command)]
    (when-not refused
      (store/commit! s [{:key (str "k" n) :ws k :events (vec events) :state state :outcome {:events (vec events)}}]))
    (not refused)))

(defn- in-home
  "Call `(f store home)` over a new store in a home of its own, this process pointed at it."
  [f]
  (let [home (bench/use-home! (str (Files/createTempDirectory "nido-histories-" (make-array FileAttribute 0))))
        s (store/open (str home "/core/core.db"))]
    (try (f s home)
         (finally (store/close s)
                  (run! #(.delete ^java.io.File %) (reverse (file-seq (java.io.File. ^String home))))))))

(defn walk
  "Commit `history` — [stream command] pairs — one command at a time over a new store, stepping one
   engine of the bench's declaration after each, and reduce `f` from `out` over what was admitted:
   `(f out {:n :command :store :engine :changes})`, :changes the transaction's as the log holds them.
   Answers the result with :commits, :refused and :undeclared, every read an engine group made that
   no relation declares."
  [history out f]
  (in-home
   (fn [s home]
     (reset! rv/parse-cache {})
     (let [vocab (@#'bench/checked across/declaration)
           cap (atom 0) last-tx (atom [])
           {:keys [log blobs]} (bench/open-log home vocab cap (atom nil) (atom {}) (atom nil) last-tx)
           fetch (@#'bench/home-fetch home blobs)
           e (engine/engine {:log log :vocab vocab :policies {}})
           undeclared (atom {})]
       (binding [fold/*fetch* fetch rv/*fetch* fetch group/*undeclared* undeclared]
         (loop [[c & more] history n 1 commits 0 refused 0 out out]
           (cond
             (nil? c) (assoc out :commits commits :refused refused :undeclared (vec (keys @undeclared)))
             (not (commit! s n c)) (recur more (inc n) commits (inc refused) out)
             :else
             (let [head (@#'bench/last-pos home)]
               (while (< @cap head)
                 (swap! cap inc)
                 (when-let [failed (:failed (engine/step! e))]
                   (throw (ex-info "the step failed" {:failed failed}))))
               (recur more (inc n) (inc commits) refused
                      (f out {:n n :command c :store s :engine e :changes @last-tx}))))))))))
