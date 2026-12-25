(ns nido.coordinator.reading.entry
  "A ledger entry as a reading over the log is handed it: the digest its content is kept under, read
   as the entry it says. Pure over what is bound to `*read*`, which is all a reading knows of where
   contents and their parses are kept."
  (:require [clojure.edn :as edn]
            [nido.coordinator.report :as report]))

(def ^:dynamic *read*
  "How the content kept under a digest is read as a `kind`: (fn [kind digest parse]) answers what
   `(parse content)` answers for that content, its paths resolved, now or whenever it was first asked.
   Bound by whoever steps or reads the relations; unbound, a reading of an entry refuses."
  (fn [kind digest _] (throw (ex-info "a reading read an entry with nothing bound to read it by" {:kind kind :digest digest}))))

(defn- parse
  "The entry of `kind` the text `text` says, by the read contract, or nil when it says none."
  [kind text]
  (try (when text (report/parse-event kind (edn/read-string text)))
       (catch Exception _ nil)))

(defn ^{:malli/schema [:=> [:cat :keyword [:maybe :string]] [:maybe :map]]} parsed
  "The entry of `kind` whose content is kept under `digest`, parsed by the read contract; nil where
   there is no content, or it does not parse. A content that cannot be fetched throws: a reading must
   not take it for one that says nothing."
  [kind digest]
  (when digest (*read* kind digest #(parse kind %))))

(defn ^{:malli/schema [:=> [:cat [:maybe :string]] [:maybe :string]]} text
  "The content kept under `digest` as it was written, its paths resolved; nil where there is none."
  [digest]
  (when digest (*read* ::text digest identity)))

(defn ^{:malli/schema [:=> [:cat [:maybe :string]] :any]} progress
  "The :progress of the loop's record whose body is kept under `digest`, as it was appended: a progress
   record has no read contract. nil where it says none."
  [digest]
  (when digest (*read* ::progress digest :progress)))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :map]]} record-read
  "Record `r` of a run or a journal read against its kind's read contract, as an entry is, with its :at
   and its :from; nil when it does not read, being of a kind this reader is too old or too new for. :at
   is absent on a record appended before records carried it."
  [{:keys [kind at from] :as r}]
  (try (when-let [e (report/parse-event kind (-> r (dissoc :kind :seq :at :from) (assoc :format kind)))]
         (cond-> (-> e (dissoc :format) (assoc :kind (:format e))) at (assoc :at at) from (assoc :from from)))
       (catch Exception _ nil)))

(defn ^{:malli/schema [:=> [:cat [:maybe :string]] [:maybe :map]]} record
  "The record whose body is kept under `digest`, as `record-read` reads it; nil where it does not read."
  [digest]
  (when digest (*read* ::record digest record-read)))

(defn ^{:malli/schema [:=> [:cat [:maybe :string]] :any]} value
  "The value kept under `digest` as it was recorded, its paths resolved; nil where there is none."
  [digest]
  (when digest (*read* ::value digest identity)))
