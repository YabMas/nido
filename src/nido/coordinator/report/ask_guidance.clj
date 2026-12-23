(ns nido.coordinator.report.ask-guidance
  "How an author of a question for the person is told to word it, read from resources/asking/.

   Its own namespace because it reads files: `nido.coordinator.report.ask`, which builds the Ask a
   card shows, reads nothing, and so may be reached by a reading."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [nido.coordinator.report.ask :as ask]
   [nido.platform.core :as core]))

(defn- asking-file [n]
  (str (fs/path (core/loaded-root) "resources" "asking" (str n ".md"))))

(defn ^{:malli/schema [:=> [:cat :keyword] :string]}
  guidance
  "The guidance an author of a `kind` question is briefed with: the generic asking guidance, then
   the kind's addendum when it has one (`ask/addendum`)."
  [kind]
  (let [addendum (ask/addendum kind)]
    (str/join "\n\n"
              (cond-> [(str/trim (slurp (asking-file "ask")))]
                (and addendum (fs/exists? (asking-file addendum)))
                (conj (str/trim (slurp (asking-file addendum))))))))
