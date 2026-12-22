(ns nido.coordinator.record.records-test
  "What the history read asks of the core: the archive and the runs read again only once a stream
   under them moved (`nido.core.replica/derived`), and inside one request read not even that is
   asked twice."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.record.records :as records]
   [nido.coordinator.record.review-queue :as review-queue]
   [nido.coordinator.source.start-failures :as start-failures]
   [nido.coordinator.work :as work]
   [nido.core.client :as client]
   [nido.platform.core :as core]
   [nido.platform.project :as project]
   [nido.test.runs :as test-runs]))

(defn- with-home
  "Call `f` with the nido home pointed at a fresh directory, so the in-process core is its own."
  [f]
  (let [tmp (fs/create-temp-dir)]
    (try
      ;; a clutch holding nido alone: recoveries read every registered project's runs
      (with-redefs [core/nido-root (constantly (str tmp))
                    project/list-projects (constantly {"nido" {}})]
        (f))
      (finally (fs/delete-tree tmp)))))

(defn- counting
  "Call `f` with every core request counted, answering `{:archive n :runs n}`: the archive reads
   and the runs reads made while it ran."
  [f]
  (let [seen (atom {:archive 0 :runs 0})
        real client/request!]
    (with-redefs [client/request!
                  (fn [req]
                    (cond
                      (and (= :records (:op req)) (str/includes? (str (:prefix req)) "/archive"))
                      (swap! seen update :archive inc)
                      (and (= :summaries (:op req)) (str/starts-with? (str (:project req)) "work:"))
                      (swap! seen update :runs inc))
                    (real req))]
      (f))
    @seen))

(defn- archived [holder n]
  {:kind :scratch :at (str "2026-09-0" n "T10:00:00Z")
   :from {:holder holder :seq n :ref {:adapter :review-run :id holder :title holder}}})

(deftest the-archive-is-read-again-only-once-it-moved
  (with-home
    (fn []
      (records/archive! :nido [(archived "ws-old" 1)])
      (let [ids (atom [])]
        (is (= 1 (:archive (counting #(dotimes [_ 3] (swap! ids conj (mapv :id (filter :archived? (records/holders :nido)))))))))
        (is (= [["ws-old"] ["ws-old"] ["ws-old"]] @ids) "each read answers the archive held"))
      (testing "a write moves its stamp, so the next read reads it again and sees it"
        (records/archive! :nido [(archived "ws-older" 2)])
        (let [hs (atom nil)]
          (is (= 1 (:archive (counting #(reset! hs (records/holders :nido))))))
          (is (= #{"ws-old" "ws-older"} (set (map :id (filter :archived? @hs))))))))))

(deftest the-archive-held-is-one-cores-own
  ;; Another home is another core: what one holds never answers a read against the other.
  (with-home #(records/archive! :nido [(archived "ws-mine" 1)]))
  (with-home
    (fn []
      (records/archive! :nido [(archived "ws-theirs" 1)])
      (is (= ["ws-theirs"] (mapv :id (filter :archived? (records/holders :nido))))))))

(deftest one-request-read-reads-the-runs-once
  (with-home
    (fn []
      (test-runs/run! :nido :improvement-claim {:adapter :improvement :id "p/1#0"} :done)
      (testing "every history derivation inside one request read shares one runs read"
        (is (= 1 (:runs (counting
                         #(work/with-request-read
                            (fn []
                              (start-failures/recoveries)
                              (work/refused-sessions)
                              (review-queue/plan-runs :nido)
                              (records/holders :nido))))))))
      (testing "a nested request read shares the outer one; what nothing moved is not read again"
        (is (= 0 (:runs (counting
                         #(work/with-request-read
                            (fn [] (records/runs :nido)
                              (work/with-request-read (fn [] (records/runs :nido))))))))))
      (testing "a run that moved is read again, inside a request read or not"
        (let [before (count (records/runs :nido))]
          (test-runs/run! :nido :improvement-claim {:adapter :improvement :id "p/1#1"} :done)
          (is (= 1 (:runs (counting #(work/with-request-read (fn [] (records/runs :nido)))))))
          (is (= (inc before) (work/with-request-read #(count (records/runs :nido)))))))
      (testing "outside a request read each read asks the stamp, and reads again only when it moved"
        (let [stamps (atom 0) real client/request!]
          (is (= 0 (:runs (counting
                           #(with-redefs [client/request! (fn [req] (when (and (= :stamp (:op req)) (:prefix req)) (swap! stamps inc)) (real req))]
                              (records/runs :nido) (records/runs :nido))))))
          (is (= 2 @stamps)))))))

(deftest a-runs-read-that-fails-is-not-kept
  (with-home
    (fn []
      (let [calls (atom 0)
            real  client/request!]
        (with-redefs [client/request! (fn [req]
                                        (if (and (= :summaries (:op req)) (= 1 (swap! calls inc)))
                                          (client/unavailable "nowhere")
                                          (real req)))]
          (work/with-request-read
            (fn []
              (is (thrown? clojure.lang.ExceptionInfo (records/runs :nido)))
              (is (vector? (records/runs :nido)) "the next ask reads again"))))))))

(deftest a-finished-run-is-never-read-without-the-records-before-its-finish
  ;; The summaries and the records are two reads. A run that appends its last record and finishes
  ;; between them must not read as done without that record.
  (with-home
    (fn []
      (let [id    (test-runs/run! :nido :review-analysis {:id "r" :title "t"} :running)
            k     (client/unit-of-work-key :nido id)
            moved (atom false)
            real  client/request!
            rs    (with-redefs [client/request!
                                (fn [req]
                                  (let [o (real req)]
                                    (when (and (not @moved)
                                               (or (and (= :summaries (:op req))
                                                        (str/starts-with? (str (:project req)) "work:"))
                                                   (and (= :records (:op req))
                                                        (str/starts-with? (str (:prefix req)) "work:"))))
                                      (reset! moved true)
                                      (records/append-to-run! k {:kind :review-analysis :verdict :degraded
                                                                 :run-id "r" :status "clean" :rounds 1
                                                                 :summary "s" :observations []})
                                      (client/command! k (str "end/" id)
                                                       {:command :record-outcome :job (str id " first")
                                                        :outcome :completed}))
                                    o))]
                    (records/runs :nido))
            run   (some #(when (= id (:id %)) %) rs)]
        (is @moved)
        (is (or (not= :done (:status run)) (seq (:records run)))
            "a run read as done carries the record it appended before finishing")
        (testing "and what a commit split is not kept: the next request reads both again"
          (let [run (work/with-request-read
                      (fn [] (some #(when (= id (:id %)) %) (records/runs :nido))))]
            (is (= :done (:status run)))
            (is (= [:review-analysis] (mapv :kind (:records run))))))))))

(deftest a-runs-read-that-fails-after-a-run-moved-never-answers-the-old-runs
  (with-home
    (fn []
      (test-runs/run! :nido :improvement-claim {:adapter :improvement :id "p/2#0"} :done)
      (let [before (count (records/runs :nido))
            calls  (atom 0)
            real   client/request!]
        (test-runs/run! :nido :improvement-claim {:adapter :improvement :id "p/2#1"} :done)
        (with-redefs [client/request! (fn [req]
                                        (if (and (= :summaries (:op req)) (= 1 (swap! calls inc)))
                                          (client/unavailable "nowhere")
                                          (real req)))]
          (work/with-request-read
            (fn []
              (is (thrown? clojure.lang.ExceptionInfo (records/runs :nido)))
              (is (= (inc before) (count (records/runs :nido))) "the next ask reads the moved runs"))))))))
