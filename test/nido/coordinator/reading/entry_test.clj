(ns nido.coordinator.reading.entry-test
  "An entry read by its content's digest, over a reader bound here."
  (:require
   [clojure.test :refer [deftest is]]
   [nido.coordinator.reading.entry :as entry]))

(def ^:private answer {:format :blocker-answered :blocker-seq 1 :session nil :summary "yes"})

(defn- over
  "Call `f` with entries read out of `texts`, digest to content."
  [texts f]
  (binding [entry/*read* (fn [_ digest parse]
                           (parse (or (get texts digest) (throw (ex-info "not held" {:digest digest})))))]
    (f)))

(deftest an-entry-that-says-nothing-is-nil-and-one-not-held-throws
  (over {"a" (pr-str answer) "b" "{:format :blocker-answered}" "c" "{:not"}
        (fn []
          (is (= answer (entry/parsed :blocker-answered "a")))
          (is (nil? (entry/parsed :blocker-answered "b")) "the read contract refuses it")
          (is (nil? (entry/parsed :blocker-answered "c")) "not EDN")
          (is (nil? (entry/parsed :blocker-answered nil)) "no content")
          (is (thrown? Exception (entry/parsed :blocker-answered "d")) "a content not held")))
  (is (thrown? Exception (entry/parsed :blocker-answered "a")) "nothing bound to read by"))
