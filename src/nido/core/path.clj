(ns nido.core.path
  "How a path the core's log keeps is read: what nido's vocabulary (`nido.core.vocab`) names as its
   :path-resolver.

   It requires nothing of nido. The code this namespace reaches is part of the definition of every
   base relation holding a path, and a store cut under another definition of a base relation is
   folded again from the whole log: reaching the domain from here would make every edit of it cost
   that fold."
  (:require [clojure.string :as str]))

(defn ^{:malli/schema [:=> [:cat :map :string] :string]} path-under
  "Path `p` as the log keeps it, read by a reader of the clutch whose home is (:home ctx): a
   relative path under that home (\".\" the home itself), an absolute one as written."
  [{:keys [home]} p]
  (cond (str/starts-with? p "/") p
        (= "." p) (str home)
        :else (str home "/" p)))
