(ns nido.core.streams
  "Which streams the core's log holds, by their keys, and which of them the readings keep: the one
   place a stream's kind is read off its key, and what nido's vocabulary (`nido.core.vocab`) declares
   its admission and residency with — the streams derived (`read?`), the facts that end one
   (`ends`), and the log's clock (`clock`).

   HIDES how a key spells its stream's kind, and which facts end a stream of each kind.

   It requires nothing of the core. A store cut under other code of `ends` or `clock` is folded
   again whole, so what this namespace reaches is what such an edit costs."
  (:require [clojure.string :as str]))

;; ── the keys ─────────────────────────────────────────────────────────────────

(def ^{:malli/schema :string} unit-of-work-prefix
  "What the key of every UnitOfWork with no workstream starts with." "work:")
(def ^{:malli/schema :string} journal-prefix
  "What every journal's key starts with." "journal:")
(def ^{:malli/schema :string} loop-prefix
  "What every review loop's key starts with." "loop:")
(def ^{:malli/schema :string} session-prefix
  "What every Session's key starts with." "session:")
(def ^{:malli/schema :string} operator-stream
  "The key of the clutch's operator, one per store." "operator:clutch")
(def ^{:malli/schema :string} release-stream
  "The key of the core's own record of the release it runs." "core:release")
(def ^{:malli/schema :string} triggers-stream
  "The key of the stream holding every project's triggers as the intake host loaded them."
  "core:triggers")

(def ^:private kind-of-prefix
  {"work" :unit-of-work "journal" :journal "loop" :loop "session" :session
   "operator" :operator "core" :core})

(defn ^{:malli/schema [:=> [:cat :any] :keyword]} kind
  "The kind of stream `k` names: :workstream (`<project>/<ws-id>`, no kind before its project),
   :unit-of-work, :journal, :loop, :session, :operator, :core (the core's own records), or :other."
  [k]
  (if-not (string? k)
    :other
    (let [colon (str/index-of k ":")
          slash (str/index-of k "/")]
      (cond
        (and colon (or (nil? slash) (< colon slash))) (get kind-of-prefix (subs k 0 colon) :other)
        (and slash (pos? slash))                      :workstream
        :else                                         :other))))

;; ── what the readings keep ───────────────────────────────────────────────────

(def ^:private read-kinds #{:workstream :unit-of-work :loop :journal :session})

(def ^:private read-by-name
  "The core's own streams a reading reads."
  #{release-stream triggers-stream})

(defn ^{:malli/schema [:=> [:cat :any] :boolean]} read?
  "Whether the readings derive stream `k`: the vocabulary's admission. The operator's stream and the
   running sources' are left out — no reading reads them — so a whole read of a relation keyed by
   stream answers the admitted streams only."
  [k]
  (or (contains? read-kinds (kind k)) (contains? read-by-name k)))

(defn ^{:malli/schema [:=> [:cat :keyword :map] [:maybe [:enum :end :reopen]]]} ends
  "What fact `row` of family `family` says of its stream's life, read off that row alone: :end,
   :reopen, or nil — the vocabulary's residency.

   Nothing records a UnitOfWork's end as such: it is over once its Job ended or expired, or its
   session never came up (`nido.core.domain/evolve`), so on its stream those facts are its end. A
   client Job's end there reads the same, since a row does not say whose Job it is: the stream may
   then leave memory before its unit is over, and is loaded again when next written or read.
   A :unit-end is a workstream's unit ending, which ends no stream."
  [family row]
  (case family
    :ws-lifecycle    (case (:how row) (:closed :discarded) :end :reopened :reopen nil)
    :loop-ended      :end
    :job-step        (when (and (#{:ended :expired} (:op row)) (= :unit-of-work (kind (:ws row)))) :end)
    :session-outcome (when (and (= :up (:want row)) (= :failed (:outcome row))
                                (= :unit-of-work (kind (:ws row))))
                       :end)
    nil))

(defn ^{:malli/schema [:=> [:cat [:sequential :map]] [:maybe :int]]} clock
  "When the transaction holding `changes` committed, as its :tx-meta says; nil where it does not."
  [changes]
  (some #(when (= :tx-meta (:rel %)) (get-in % [:row :at])) changes))
