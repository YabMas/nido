(ns nido.core.vocab-test
  "What an edit of the core's code costs a store of derived state: nido's vocabulary hashed with
   every namespace's code key, over nido's own tree."
  (:require [clojure.set :as set]
            [clojure.test :refer [deftest is testing]]
            [nido.core.code-key :as code-key]
            [nido.core.vocab :as vocab]
            [nido.libraries.murmur.vocab :as mvocab]))

(def ^:private root (System/getProperty "user.dir"))

(defn- checked [sources]
  (let [r (mvocab/vocabulary (assoc vocab/declaration :code (code-key/code-keys sources "pins")))]
    (or (:ok r) (throw (ex-info "nido's vocabulary is refused" r)))))

(defn- moved
  "The relations whose definition differs between two checked vocabularies, as {:base :derived}."
  [a b]
  (let [ms (into #{} (filter #(not= (get-in a [:hashes %]) (get-in b [:hashes %]))) (keys (:hashes a)))
        base (set (:base a))]
    {:base (set/intersection ms base) :derived (set/difference ms base)}))

(deftest an-edit-of-the-domain-moves-no-base-relation
  (let [sources (select-keys (code-key/sources root "libraries" "resources" "src")
                             (code-key/closure (code-key/graph (code-key/sources root "libraries" "resources" "src"))
                                               'nido.core.vocab))
        now (checked sources)
        edited (fn [n] (moved now (checked (update sources n str "\n(def edited 1)\n"))))]
    (testing "nothing edited, nothing moved"
      (is (= {:base #{} :derived #{}} (moved now (checked sources)))))
    (testing "the fold and the domain are in what is hashed"
      (is (set/subset? '#{nido.core.fold nido.core.domain nido.core.job nido.core.policy nido.core.rebase
                          nido.core.path}
                       (set (keys sources)))))
    (testing "an edit of any namespace the vocabulary reaches, but how a path is read, leaves every base relation"
      (doseq [n (sort (keys (dissoc sources 'nido.core.path)))]
        (is (= #{} (:base (edited n))) n)))
    (testing "an edit of the domain rebuilds the stream states and what is read of them"
      (is (= #{:ws-state :ws-view :ws-aspect :ws-live :ws-record :ws-sessions :ws-units :ws-core} (:derived (edited 'nido.core.domain)))))
    (testing "an edit of how a path is read moves the relations holding one"
      (is (contains? (:base (edited 'nido.core.path)) :job)))))
