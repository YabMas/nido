(ns nido.platform.verdict
  "The verdicts of commits of nido's main: what the full verification of each found (`bb
   nido:verify`), one per commit, the newest verification's, kept under the home of the clutch that
   verified it. A later verification of the same commit replaces its verdict whole. A release reads
   them, and so can the nightly scheduled job.

   HIDES where a verdict is kept — one EDN file per commit under the home's verdicts/ — and how it
   is written so that a reader never sees half of one: a temp file renamed into place. A commit is
   named by its full id; a prefix names nothing."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [malli.core :as m]
            [nido.platform.clutch :as clutch]))

(def ^:private FailingTest
  [:map
   [:ns :string]
   [:test [:maybe :string]]
   [:first-failing {:optional true} [:maybe :string]]
   [:unbisected {:optional true} :string]])

(def ^:private Verdict
  [:map {:closed true}
   [:commit :string]
   [:at :int]
   [:verdict [:enum :green :red :undecided]]
   [:suite [:map {:closed true} [:exit [:maybe :int]] [:wall-ms [:maybe :int]]]]
   [:design [:map {:closed true} [:exit [:maybe :int]]]]
   [:failing [:vector FailingTest]]
   [:green-base [:maybe :string]]
   [:why {:optional true} :string]])

(def ^:private verdict? (m/validator Verdict))

(defn- home
  "The current clutch's home: the clutch's, or the legacy home on a machine not yet adopted."
  []
  (let [[tag v] (clutch/current)]
    (case tag
      :clutch  (:home v)
      :legacy  v
      (throw (ex-info (:why v) (assoc v :refused :no-clutch))))))

(defn- full-id? [commit] (boolean (and (string? commit) (re-matches #"[0-9a-f]{40,64}" commit))))

(defn- verdict-file [commit] (str (fs/path (home) "verdicts" (str commit ".edn"))))

(defn ^{:malli/schema [:=> [:cat :Verdict] :Verdict]}
  record!
  "Keep `verdict` as the verdict of its commit in the current clutch's home, replacing any earlier
   one, and answer it. Written to a temp file renamed over the commit's, so a reader sees the old
   verdict or the new, never part of either. Throws on a value that is not a Verdict, or one whose
   :commit is not a full commit id."
  [verdict]
  (when-not (verdict? verdict)
    (throw (ex-info (str "not a Verdict: " (pr-str (m/explain Verdict verdict))) {:verdict verdict})))
  (when-not (full-id? (:commit verdict))
    (throw (ex-info (str "a verdict is kept by a full commit id, not " (pr-str (:commit verdict))) {})))
  (let [f   (verdict-file (:commit verdict))
        tmp (str f "." (random-uuid) ".tmp")]
    (fs/create-dirs (fs/parent f))
    (spit tmp (pr-str verdict))
    (fs/move tmp f {:replace-existing true :atomic-move true})
    verdict))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :Verdict]]}
  verdict-of
  "The verdict kept for full commit id `commit` in the current clutch's home, or nil when it has
   none, `commit` is no full id, or what is kept does not read as a Verdict for that commit."
  [commit]
  (when (full-id? commit)
    (let [f (verdict-file commit)]
      (when (fs/regular-file? f)
        (let [v (try (edn/read-string (slurp f)) (catch Exception _ nil))]
          (when (and (verdict? v) (= commit (:commit v))) v))))))
