(ns nido.proto.readings.fact-select
  "L2a's first step, with no library change but one vocabulary rule: a `:select` on the stream key
   upstream of the `:fact` union (`fact-select`), so that the facts of a stream no reading reads —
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

;; ── the vocabulary, with a select of an append-only input read as append-only ──

(def ^:private append-only-var #'mv/append-only?)

(defn- append-only-with-selects
  "The library's `append-only?` (an :append-only base relation, or a union of such), extended by
   one rule: a :select over an append-only input is append-only. Its predicate is a function of the
   row alone and a row of its input never leaves or changes, so nothing it passes on leaves it."
  [orig]
  (fn self [decl rel]
    (or (orig decl rel)
        (when-let [from (get-in decl [:derived rel :select :from])]
          (self decl from))
        (let [u (get-in decl [:derived rel :union])]
          (boolean (and (vector? u) (seq u) (every? #(self decl %) u)))))))

(defn checked
  "`decl` checked as `murmur.vocab/vocabulary` checks it, with one rule the library lacks: a
   :select over an append-only input is append-only (`append-only-with-selects`). The vocabulary
   refuses an ordered fold that keeps no rows over anything else, and `:ws-state` is one, so
   `fact-select` cannot be declared today without it. SIMULATED: the bench applies the rule by
   redefining the library's private `append-only?` while the vocabulary is checked — the library
   change it stands for is that one rule (L2b). The engine never reads it while stepping."
  [decl]
  (let [orig @append-only-var
        r (with-redefs-fn {append-only-var (append-only-with-selects orig)}
            #(mv/vocabulary decl))]
    (or (:ok r) (throw (ex-info (str "the vocabulary is refused: " (pr-str r)) r)))))

;; ── reading what the engine holds ────────────────────────────────────────────

(defn group-counts
  "Per derived relation, how many groups engine `e` holds, and how many of them hold no output."
  [e]
  (let [rels (get-in (engine/value e) [:state :rels])]
    (into (sorted-map)
          (for [[rel gs] rels]
            [rel {:groups (count gs) :empty (count (filter #(empty? (:out %)) (vals gs)))}]))))

