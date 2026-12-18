(ns nido.proto.readings.fact-select
  "L2a's first step: a `:select` on the stream key upstream of the `:fact` union (`fact-select`), so
   that the facts of a stream no reading reads —
   `operator:clutch`, whose Jobs no L3 reading reads — reach neither the union nor the `:ws-state`
   fold. Measured alone (`measure :variant fact-select`) before anything else is built.

   A select groups by its input's key, so it keeps one group per input row whether its predicate
   holds or not (a row the predicate refuses leaves a group with no output); what it saves is the
   union's group and the fold's accumulator for each refused fact, not the select's own group."
  (:require [clojure.string :as str]
            [nido.core.vocab :as cv]
            [nido.libraries.murmur.engine :as engine]
            [nido.libraries.murmur.vocab :as mv]))

(defn unread-stream?
  "Whether no declared reading reads the stream `ws`: the operator streams, whose Jobs no L3
   reading reads (r5 §3.2)."
  [ws]
  (and (string? ws) (str/starts-with? ws "operator:")))

(defn fact-read?
  "The select's predicate: a fact of a stream some reading reads. It reads the row's stream key
   alone — what every fact carries — never a derived relation."
  [row]
  (not (unread-stream? (:ws row))))

(defn read-rel
  "The select of family `f`'s facts that reach the union."
  [f]
  (keyword (str "read-" (name f))))

(defn fact-select
  "Declaration `decl` with `:fact` the union of one select per family, each keeping the facts of
   streams some reading reads (`fact-read?`). Every other relation is as declared."
  [decl]
  (let [fams (sort (keys cv/families))]
    (update decl :derived merge
            (into {:fact {:union (mapv read-rel fams) :key [:ws :tx :i]}}
                  (map (fn [f] [(read-rel f) {:select {:from f :where `fact-read?}}]))
                  fams))))

;; ── the vocabulary ─────────────────────────────────────────────────────────

(defn checked
  "`decl` checked as `murmur.vocab/vocabulary` checks it. A :select over an append-only input is
   append-only there (L2b), so `:ws-state`, an ordered fold keeping no rows, may read `fact-select`'s
   union."
  [decl]
  (let [r (mv/vocabulary decl)]
    (or (:ok r) (throw (ex-info (str "the vocabulary is refused: " (pr-str r)) r)))))

;; ── reading what the engine holds ────────────────────────────────────────────

(defn group-counts
  "Per derived relation, how many groups engine `e` holds, and how many of them hold no output."
  [e]
  (let [rels (get-in (engine/value e) [:state :rels])]
    (into (sorted-map)
          (for [[rel gs] rels]
            [rel {:groups (count gs) :empty (count (filter #(empty? (:out %)) (vals gs)))}]))))

