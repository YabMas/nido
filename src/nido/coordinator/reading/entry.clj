(ns nido.coordinator.reading.entry
  "A ledger entry as a reading over the log is handed it: the digest its content is kept under, read
   as the entry it says. Pure over what is bound to `*read*`, which is all a reading knows of where
   contents and their parses are kept."
  (:require [clojure.edn :as edn]
            [nido.coordinator.report :as report]))

(def ^:dynamic *read*
  "How the content kept under a digest is read as a `kind`: (fn [kind digest parse]) answers what
   `(parse text)` answers for that content, its paths resolved, now or whenever it was first asked.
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
