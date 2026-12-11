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

(deftest a-value-derived-from-a-prefix-is-derived-again-only-once-a-stream-under-it-moved
  (open! "p/a" "u")
  (let [calls (atom 0)
        f     #(do (swap! calls inc) (count (client/value! (client/states "p/") :states)))]
    (is (= 1 (replica/derived "p/" f)))
    (is (= 1 (replica/derived "p/" f)) "nothing moved: the value held")
    (is (= 1 @calls))
    (local/put! "q/x" identity)
    (is (= 1 (replica/derived "p/" f)) "a commit under another prefix moves nothing here")
    (is (= 1 @calls))
    (replica/within
     (fn []
       (replica/derived "p/" f)
       (local/put! "p/b" identity)
       (is (= [1 0] (counting #(replica/derived "p/" f))) "inside a view, asked once and held")))
    (is (= 2 (replica/derived "p/" f)) "another's commit under it moves its stamp: derived again")
    (is (= 2 @calls))
    (open! "p/c" "u")
    (replica/within
     (fn [] (is (= 3 (replica/derived "p/" f)) "this process's own write is read, view or not")))))

(deftest a-derived-value-never-goes-back-and-a-view-keeps-its-moment
  (open! "p/a" "u")
  (let [f #(count (client/value! (client/states "p/") :states))]
    (replica/within
     (fn []
       (is (= 1 (replica/derived "p/" f)))
       (local/put! "p/b" identity)
       (is (= 1 (replica/derived "p/" f)) "the view answers the moment it first read")))
    (is (= 2 (replica/derived "p/" f)))
    (let [core (client/core-identity)]
      (swap! @#'replica/copies assoc-in [core :derived "p/"] {:stamp 999 :value :newer})
      (local/put! "p/c" identity)
      (is (= :newer (replica/derived "p/" f)) "an older value never replaces a newer one held"))))

(def ^:private outside-value (atom 1))
(replica/outside! ::outside-value (fn [] @outside-value))

(deftest a-trace-moves-when-anything-it-read-moves
  (open! "p/a" "u")
  (let [[v reads] (replica/traced #(do (replica/state "p/a") (replica/state "p/none")
                                       (replica/observed [::outside-value])))]
    (is (= 1 v))
    (is (= #{"p/a" "p/none" [:outside [::outside-value]] [:core]} (set (keys reads))))
    (is (not (replica/moved? reads)) "nothing moved")
    (local/put! "p/b" identity)
    (is (not (replica/moved? reads)) "a stream it never read moves nothing")
    (local/put! "p/none" identity)
    (is (replica/moved? reads) "a stream it read as absent now exists"))
  (let [[_ reads] (replica/traced #(replica/observed [::outside-value]))]
    (reset! outside-value 2)
    (is (replica/moved? reads) "an outside input that reads otherwise")
    (is (replica/moved? {[:outside [::nobody]] 1}) "one this process cannot read again counts as moved"))
  (testing "inside a view an outside input is read once"
    (let [n (atom 0)]
      (replica/outside! ::counted (fn [] (swap! n inc)))
      (replica/within #(dotimes [_ 3] (replica/observed [::counted])))
      (is (= 1 @n)))))

(deftest a-trace-keeps-the-first-read-and-a-read-that-failed
  (open! "p/a" "u")
  (testing "a commit between two reads of one stream leaves the trace at the first"
    (let [[_ reads] (replica/traced #(do (replica/state "p/a")
                                         (local/put! "p/a" identity)
                                         (replica/state "p/a")))]
      (is (replica/moved? reads) "the value was derived partly from before the commit")))
  (testing "a read that threw is moved until it is read"
    (let [real client/request!
          [_ reads] (replica/traced
                     #(try (with-redefs [client/request! (fn [r] (if (= :stamp (:op r)) (client/unavailable "x") (real r)))]
                             (replica/state "p/other"))
                           (catch Exception _ nil)))]
      (is (= ::replica/unread (get reads "p/other")))
      (is (replica/moved? reads))))
  (testing "a stamp answered for a state that was not read is moved too"
    (local/put! "p/a" identity)
    (let [real client/request!
          [_ reads] (replica/traced
                     #(try (with-redefs [client/request! (fn [r] (if (= :state (:op r)) (client/unavailable "x") (real r)))]
                             (replica/state "p/a"))
                           (catch Exception _ nil)))]
      (is (= ::replica/unread (get reads "p/a")))
      (is (replica/moved? reads))))
  (testing "a trace from another core has moved"
    (let [[_ reads] (replica/traced #(replica/state "p/a"))]
      (is (not (replica/moved? reads)))
      (is (replica/moved? (assoc reads [:core] "elsewhere"))))))

(deftest a-view-begun-on-a-live-feed-reads-one-moment
  (open! "p/a" "u")
  (open! "p/b" "u")
  (let [core (client/core-identity)
        feed! (fn [k] (replica/receive! {:ws k :pos (client/value! (client/stamp k) :stamp)
                                         :state (client/value! (client/state k) :state)}
                                        {:core core} true))]
    (try
      (swap! @#'replica/feed assoc :core core :current? true)
      (feed! "p/a") (feed! "p/b")
      (replica/within
       (fn []
         (is (= #{"u"} (units (replica/state "p/a"))))
         (testing "a commit the feed delivers mid-view waits for the next view"
           ;; another's commit, delivered on the feed's thread — which conveys no view
           (doto (Thread. (fn []
                            (local/put! "p/b" #(assoc-in % [:units "late"] {:id "late" :status :open}))
                            (feed! "p/b")))
             (.start) (.join))
           (let [[st n] (counting #(replica/state "p/b"))]
             (is (= #{"u"} (units st)) "as it stood when the view began")
             (is (zero? n) "without asking"))
           (is (= #{"u"} (units (get-in (replica/project "p" []) [:states "p/b"])))
               "a project read in the view is the same moment"))
         (testing "a value derived in the view is held beside the stamp it read"
           (let [[v reads] (replica/traced #(replica/derived "p/" (fn [] (units (client/value! (client/state "p/b") :state)))))]
             (is (= #{"u" "late"} v) "a derived value reads the core itself, as new as its stamp")
             (is (not (replica/moved? reads)) "inside the view nothing moved")))
         (testing "this process's own write stands over the moment"
           (open! "p/a" "mine")
           (is (contains? (units (replica/state "p/a")) "mine")))))
      (testing "the next view reads the delivered commit"
        (replica/within #(is (contains? (units (replica/state "p/b")) "late"))))
      (testing "a derived value read after this process's own write holds it, frozen view or not"
        (let [n (atom 0)]
          (replica/within #(replica/derived "p/" (fn [] (swap! n inc))))
          (open! "p/b" "own")
          (replica/within #(replica/derived "p/" (fn [] (swap! n inc))))
          (is (= 2 @n) "derived again: the write moved the prefix")))
      (testing "a project read across two moments is traced as unread"
        (replica/within
         (fn []
           (replica/state "p/a")
           (open! "p/a" "again")
           (replica/state "p/a")
           (let [[_ reads] (replica/traced #(replica/project "p" []))]
             (is (= ::replica/unread (get reads [:project "p"])))))))
      (testing "a derived value read in a view is not moved there"
        (let [[_ reads] (replica/within #(replica/traced (fn [] (replica/derived "p/" (fn [] 1)))))]
          (is (not (replica/moved? reads)))))
      (finally (swap! @#'replica/feed assoc :core nil :current? false)))))

(deftest a-commit-touches-what-a-trace-read-and-nothing-else
  (let [reads {"p/a" 3 [:project "q"] 7 [:prefix "r/x-"] 9 [:outside [:k]] :v [:core] [:local "/"]}]
    (is (replica/touches? reads #{"p/a"}) "a stream it read")
    (is (replica/touches? reads #{"q/anything"}) "any stream of a project it read whole")
    (is (replica/touches? reads #{"r/x-1"}) "a stream under a prefix it derived over")
    (is (not (replica/touches? reads #{"p/b" "r/y" "s/a"})) "streams it never read")
    (is (not (replica/touches? reads #{})) "nothing committed")
    (is (replica/touches? {"p/a" :nido.core.replica/unread} #{"z/z"}) "a read that never answered")
    (is (replica/touches? reads #{[:outside :k]}) "an outside input of a kind it read, announced")
    (is (not (replica/touches? reads #{[:outside :other]})) "another kind")))

(deftest the-feed-tells-each-live-commit-and-each-end-of-a-catch-up
  (let [told (atom [])]
    (replica/on-commit! ::t #(swap! told conj %))
    (try
      (replica/receive! {:ws "p/a" :pos 1 :state {}} {:core [:test]} false)
      (is (= [] @told) "a commit in the catch-up is not told one by one")
      (replica/receive! {:caught-up true} {:core [:test]} false)
      (replica/receive! {:ws "p/b" :pos 2 :state {}} {:core [:test]} true)
      (is (= [nil "p/b"] @told) "the catch-up's end, then each live commit")
      (finally (replica/on-commit! ::t nil)
               (swap! @#'replica/feed assoc :core nil :current? false :pos 0)))))
