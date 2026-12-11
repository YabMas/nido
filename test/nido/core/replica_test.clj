(ns nido.core.replica-test
  "This process's copy of the core, read by its one rule: a state held at a stamp answers unless
   this process wrote past it, and the feed is live or a view already asked."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [nido.core.client :as client]
            [nido.core.local :as local]
            [nido.core.replica :as replica]
            [nido.platform.core :as core])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn- fresh-core
  "Each test speaks to an in-process core of a nido home of its own, so it starts from nothing."
  [f]
  (let [root (str (Files/createTempDirectory "nido-replica-" (make-array FileAttribute 0)))]
    (with-redefs [core/nido-root (constantly root)] (f))))

(use-fixtures :each fresh-core)

(defn- open! [k unit]
  (client/command! k (str "open/" k "/" unit) {:command :open-unit :unit unit :project "p" :goal "g"}))

(defn- units [st] (set (keys (:units st))))

(defn- counting
  "Call `f` counting the requests this process makes; answers [result count]."
  [f]
  (let [n (atom 0) req client/request!]
    (with-redefs [client/request! (fn [r] (swap! n inc) (req r))]
      [(f) @n])))

(deftest a-stream-is-read-again-only-when-its-stamp-moved
  (open! "p/a" "u")
  (is (= #{"u"} (units (replica/state "p/a"))))
  (let [[st n] (counting #(replica/state "p/a"))]
    (is (= #{"u"} (units st)))
    (is (= 1 n) "a stamp that has not moved is the one request"))
  (local/put! "p/a" #(assoc-in % [:units "w"] {:id "w" :status :open}))
  (is (= #{"u" "w"} (units (replica/state "p/a"))) "another's commit moves the stamp, and is read")
  (is (nil? (replica/state "p/none")) "a stream the core does not hold is none"))

(deftest a-view-answers-from-what-it-asked-and-reads-its-own-writes
  (open! "p/a" "u")
  (open! "p/b" "u")
  (replica/within
   (fn []
     (is (= #{"p/a" "p/b"} (set (keys (:states (replica/project "p" []))))))
     (local/put! "p/a" #(assoc-in % [:units "x"] {:id "x" :status :open}))
     (let [[st n] (counting #(replica/state "p/a"))]
       (is (= #{"u"} (units st)) "a view answers from what it asked, whatever moved since")
       (is (zero? n) "without asking the core"))
     (open! "p/b" "v")
     (is (= #{"u" "v"} (units (replica/state "p/b"))) "what this process wrote is read back")))
  (is (= #{"u" "x"} (units (replica/state "p/a"))) "outside the view, the core is asked again"))

(deftest a-project-is-brought-to-the-cores-stamps
  (open! "p/a" "u")
  (is (= #{"p/a"} (set (keys (:states (replica/project "p" []))))))
  (open! "p/b" "u")
  (let [[r n] (counting #(replica/project "p" []))]
    (is (= #{"p/a" "p/b"} (set (keys (:states r)))))
    (is (= 2 n) "one stamps request, then the one stream that moved"))
  (testing "a stream the core no longer holds leaves the copy"
    (with-redefs [client/stamps (fn [_] {:stamps {"p/a" (client/value! (client/stamp "p/a") :stamp)}})]
      (is (= #{"p/a"} (set (keys (:states (replica/project "p" [])))))))))

(deftest a-catch-up-is-applied-whole-before-anything-is-called
  (let [core (client/core-identity) called (atom []) caught (atom 0)
        opts {:core core :on-message #(swap! called conj (:ws %)) :on-caught-up #(swap! caught inc)}
        msg  (fn [ws pos] {:ws ws :pos pos :state {:units {"f" {:id "f" :status :open}}}})]
    (is (false? (replica/receive! (msg "p/a" 1) opts false)))
    (is (false? (replica/receive! (msg "p/b" 2) opts false)))
    (is (= [] @called) "nothing is called a message at a time during the catch-up")
    (is (true? (replica/receive! {:caught-up true :pos 2} opts false)))
    (is (= 1 @caught) "the end of the catch-up is called once")
    (is (true? (replica/receive! (msg "p/a" 3) opts true)))
    (is (= ["p/a"] @called) "a live message is")))

(deftest a-live-feed-answers-without-asking-but-never-past-a-write
  (open! "p/a" "u")
  (let [core (client/core-identity)
        pos  (client/value! (client/stamp "p/a") :stamp)
        opts {:core core}]
    (try
      (swap! @#'replica/feed assoc :core core :current? true)
      (replica/receive! {:ws "p/a" :pos pos :state {:units {"fed" {:id "fed" :status :open}}}} opts true)
      (let [[st n] (counting #(replica/state "p/a"))]
        (is (= #{"fed"} (units st)) "what the feed delivered")
        (is (zero? n) "without asking the core"))
      (open! "p/a" "mine")
      (is (contains? (units (replica/state "p/a")) "mine")
          "a stream this process wrote past what the feed delivered is asked again")
      (finally (swap! @#'replica/feed assoc :core nil :current? false)))))

(deftest a-live-copy-of-a-project-holds-a-stream-this-process-just-created
  (open! "p/a" "u")
  (let [core (client/core-identity)]
    (try
      (swap! @#'replica/feed assoc :core core :current? true)
      (replica/receive! {:ws "p/a" :pos (client/value! (client/stamp "p/a") :stamp)
                         :state (replica/state "p/a")} {:core core} true)
      (open! "p/new" "u")
      (is (contains? (:states (replica/project "p" [])) "p/new")
          "created here and not yet delivered by the feed, it is asked of the core")
      (finally (swap! @#'replica/feed assoc :core nil :current? false)))))

(deftest a-catch-up-replaces-what-it-delivers-whatever-was-held
  (let [core (client/core-identity) opts {:core core}]
    (replica/receive! {:ws "p/z" :pos 50 :state {:units {"old" {}}}} opts true)
    (replica/receive! {:ws "p/z" :pos 3 :state {:units {"live" {}}}} opts true)
    (is (= #{"old"} (units (get-in @@#'replica/copies [core :streams "p/z" :state])))
        "a live message never moves a stream back")
    (replica/receive! {:ws "p/z" :pos 3 :state {:units {"new" {}}}} opts false)
    (is (= #{"new"} (units (get-in @@#'replica/copies [core :streams "p/z" :state])))
        "a catch-up says what the core holds now, even where its positions began again")))
