(ns nido.session.fleet-test
  "The rules that decide what gets offered as a candidate.

   These are the tests the removed idle-watchdog needed and did not have. Its
   failure was never in the primitives — it was that a signal gap read as
   idleness, and nothing pinned down which way each signal is allowed to fail."
  (:require
   [clojure.test :refer [deftest is testing]]
   [nido.session.fleet :as sut]
   [nido.session.state]))

(def ^:private hour (* 60 60 1000))

(def ^:private all-answered
  "Every signal answered. The state a candidate must be judged in."
  {:transcripts? true :usage? true})

(defn- row
  "A snapshot row. Defaults describe a session nobody is driving and whose
   agent last spoke two days ago — the one shape that should be a candidate."
  [& kvs]
  (merge {:agent-seen-ms 1 :idle-ms (* 48 hour)}
         (apply hash-map kvs)))

;; ---------------------------------------------------------------------------
;; candidate? — every signal is a veto; only the clock promotes
;; ---------------------------------------------------------------------------

(deftest candidate-requires-a-long-silence
  (is (sut/candidate? (row) all-answered)
      "48h since the agent last spoke, nothing attached — a candidate")

  (testing "the threshold is a day, not the half-hour that got the watchdog removed"
    (is (not (sut/candidate? (row :idle-ms (* 2 hour)) all-answered))
        "two hours idle is an ordinary gap in a session being worked on")
    (is (not (sut/candidate? (row :idle-ms (* 23 hour)) all-answered))
        "still inside the window at 23h")
    (is (sut/candidate? (row :idle-ms (* 25 hour)) all-answered)
        "past a full day it qualifies")))

(deftest a-blind-signal-yields-no-candidates
  ;; The dangerous direction. If Claude Code moves where it writes transcripts,
  ;; every session reads as never-driven; that must produce silence, not a list
  ;; naming the whole fleet.
  (is (not (sut/candidate? (row) (assoc all-answered :transcripts? false)))
      "unreadable transcript signal disqualifies every row")
  (is (not (sut/candidate? (row :agent-seen-ms nil :idle-ms nil) (assoc all-answered :transcripts? false)))
      "including the rows that look most abandoned"))

(deftest a-blind-usage-reading-yields-no-candidates
  ;; A usage reading that could not be read would make every session look free to stop: that must
  ;; produce silence too, not a list naming the whole fleet.
  (is (not (sut/candidate? (row) (assoc all-answered :usage? false))))
  (is (not (sut/candidate? (row :idle-ms (* 200 hour)) (assoc all-answered :usage? false)))
      "a row that LOOKS idle is exactly the row this must refuse"))

(deftest signals-ok?-reports-snapshot-wide-probe-health
  (is (sut/signals-ok? [{:signals-ok? true} {:signals-ok? true}]))
  (is (not (sut/signals-ok? [{:signals-ok? true} {:signals-ok? false}])))
  (is (sut/signals-ok? []) "an empty fleet is not a broken probe"))

(deftest a-session-no-agent-ever-touched-is-a-candidate
  (is (sut/candidate? (row :agent-seen-ms nil :idle-ms nil) all-answered)
      "signal readable and this session has no transcript at all"))

;; ---------------------------------------------------------------------------
;; totals / over-budget?
;; ---------------------------------------------------------------------------

(def ^:private gb (* 1024 1024 1024))

(deftest typical-is-the-median-of-the-same-project
  (let [rows [{:instance-id "a" :project "brian" :runtime-bytes (* 2 gb)}
              {:instance-id "b" :project "brian" :runtime-bytes (* 4 gb)}
              {:instance-id "c" :project "brian" :runtime-bytes (* 3 gb)}
              {:instance-id "d" :project "nido"  :runtime-bytes (* 30 1024 1024)}]]
    (is (= (* 3 gb) (:typical (sut/totals rows "brian")))
        "median of brian's rows, unaffected by the tiny nido session")
    (is (= 4 (:sessions (sut/totals rows "brian"))))
    (is (= (+ (* 9 gb) (* 30 1024 1024)) (:fleet (sut/totals rows "brian")))
        "fleet total spans every project")))

(deftest typical-is-nil-below-two-samples
  (is (nil? (:typical (sut/totals [{:instance-id "a" :project "brian" :runtime-bytes (* 2 gb)}] "brian")))
      "one sample is not a median")
  (is (nil? (:typical (sut/totals [] "brian")))))

(deftest each-session-s-container-is-counted-on-its-own
  ;; r2-sessions 4: unit sessions of one workstream share a runtime key, but each is a container of
  ;; its own — three 4 GB containers hold 12 GB, and stopping one releases its 4
  (let [entry (fn [dir session] {:instance-id "brian-ws" :project-name "brian" :project-dir dir
                                 :session-name session :container (str "nido-c-brian-" session)})
        rows  (with-redefs [nido.session.state/read-registry
                            (constantly {"/w/a" (entry "/w/a" "a")
                                         "/w/b" (entry "/w/b" "b")
                                         "/w/c" (entry "/w/c" "c")})
                            nido.session.state/container-alive? (constantly true)
                            sut/session-homes          (constantly {})
                            sut/transcripts-available? (constantly false)]
                (sut/snapshot {"nido-c-brian-a" (* 4 gb) "nido-c-brian-b" (* 4 gb) "nido-c-brian-c" (* 4 gb)}))]
    (is (= (* 12 gb) (:fleet (sut/totals rows "brian"))))
    (is (= 3 (:sessions (sut/totals rows "brian"))))
    (is (every? #(= (* 4 gb) %) (map :bytes rows)) "stopping any one releases its container's")))

(deftest a-stopped-session-container-is-not-up
  ;; r2-sessions 11: a crash or a reboot leaves the registry naming a stopped container
  (let [rows (with-redefs [nido.session.state/read-registry
                           (constantly {"/w/a" {:instance-id "a" :project-name "brian" :project-dir "/w/a"
                                                :session-name "a" :container "nido-c-brian-a"}
                                        "/w/b" {:instance-id "b" :project-name "brian" :project-dir "/w/b"
                                                :session-name "b" :container "nido-c-brian-b"}})
                           nido.session.state/container-alive? #(= "a" (:session-name %))
                           sut/session-homes          (constantly {})
                           sut/transcripts-available? (constantly false)]
               [(sut/snapshot {"nido-c-brian-a" gb "nido-c-brian-b" gb})
                (sut/snapshot nil #(= "b" (:session-name %)))])]
    (is (= [["a"] ["b"]] (mapv #(mapv :session %) rows)) "or by whom it is handed to ask")))

(deftest a-session-is-up-while-the-registry-names-its-container
  (let [rows (with-redefs [nido.session.state/read-registry
                           (constantly {"/w/a" {:instance-id "a" :project-name "brian" :project-dir "/w/a"
                                                :session-name "a" :container "nido-c-brian-a"}
                                        "/w/b" {:instance-id "b" :project-name "brian" :project-dir "/w/b"
                                                :session-name "b"}})
                           nido.session.state/container-alive? (constantly true)
                           sut/session-homes          (constantly {})
                           sut/transcripts-available? (constantly true)
                           sut/agent-last-seen        (constantly nil)]
               [(sut/snapshot {"nido-c-brian-a" (* 2 gb)}) (sut/snapshot)])]
    (is (= [["a" (* 2 gb) true]] (mapv (juxt :instance-id :bytes :candidate?) (first rows)))
        "one with no container is not up; one no agent ever touched is a candidate")
    (is (= [["a" nil false false]] (mapv (juxt :instance-id :bytes :candidate? :signals-ok?) (second rows)))
        "with no usage reading its memory is unknown, and nothing is offered")))

(deftest a-session-whose-own-containers-memory-did-not-read-is-not-offered
  (let [entry (fn [i] {:instance-id i :project-name "brian" :project-dir (str "/w/" i)
                       :session-name i :container (str "nido-c-brian-" i)})
        rows  (with-redefs [nido.session.state/read-registry   (constantly {"/w/a" (entry "a") "/w/b" (entry "b")})
                            nido.session.state/container-alive? (constantly true)
                            sut/session-homes          (constantly {})
                            sut/transcripts-available? (constantly true)
                            sut/agent-last-seen        (constantly nil)]
                (sut/snapshot {"nido-c-brian-a" gb}))]
    (is (= [["a" true] ["b" false]] (mapv (juxt :instance-id :candidate?) rows))
        "nothing says what stopping it frees, or that it is there")
    (is (not (sut/signals-ok? rows)) "so the page that shows them says not every probe answered")))

(deftest over-budget-projects-the-incoming-session
  (let [machine (* 48 gb)]
    (is (not (sut/over-budget? {:in-use (* 20 gb) :machine machine :typical (* 3 gb)}))
        "23 of 48 GB projected is well under the line")
    (is (sut/over-budget? {:in-use (* 32 gb) :machine machine :typical (* 3 gb)})
        "35 of 48 GB crosses 70%")
    (testing "the incoming session is what tips it — that is the whole point"
      (is (not (sut/over-budget? {:in-use (* 33 gb) :machine machine :typical nil}))
          "33 GB alone is under")
      (is (sut/over-budget? {:in-use (* 33 gb) :machine machine :typical (* 2 gb)})
          "the same machine with one more session is over"))))

(deftest memory-that-cannot-be-read-is-no-figure
  (doseq [[memory figures] [[nil [nil nil]]
                            [{:total-bytes 10} [nil 10]]
                            [{:total-bytes 10 :available-bytes 4} [6 10]]]]
    (with-redefs-fn {#'sut/*read-memory* (constantly memory)}
      #(is (= figures [(sut/in-use-bytes) (sut/machine-bytes)])))))

(deftest unreadable-machine-facts-never-warn
  ;; /proc/meminfo unreadable must not manufacture a question in front of work.
  (is (not (sut/over-budget? {:in-use nil :machine (* 48 gb) :typical (* 3 gb)})))
  (is (not (sut/over-budget? {:in-use (* 40 gb) :machine nil :typical (* 3 gb)})))
  (is (not (sut/over-budget? {:in-use (* 40 gb) :machine 0 :typical (* 3 gb)}))))

(deftest candidates-are-ordered-by-what-they-free
  (let [rows [{:candidate? true  :bytes (* 1 gb) :instance-id "small"}
              {:candidate? false :bytes (* 9 gb) :instance-id "busy"}
              {:candidate? true  :bytes (* 4 gb) :instance-id "big"}]]
    (is (= ["big" "small"] (mapv :instance-id (sut/candidates rows)))
        "dearest first, and the non-candidate is absent whatever it holds")))
