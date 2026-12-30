(ns nido.session.fleet-test
  "The rules that decide what gets offered as a candidate.

   These are the tests the removed idle-watchdog needed and did not have. Its
   failure was never in the primitives — it was that a signal gap read as
   idleness, and nothing pinned down which way each signal is allowed to fail."
  (:require
   [babashka.fs :as fs]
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
                           sut/transcripts            (constantly {})
                            sut/codex-last-seen        (constantly {})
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
                            sut/transcripts            (constantly {})
                            sut/codex-last-seen        (constantly {})
                            sut/agent-last-seen        (constantly nil)]
                (sut/snapshot {"nido-c-brian-a" gb}))]
    (is (= [["a" true] ["b" false]] (mapv (juxt :instance-id :candidate?) rows))
        "nothing says what stopping it frees, or that it is there")
    (is (not (sut/signals-ok? rows)) "so the page that shows them says not every probe answered")))

(defn- rollout!
  "A Codex rollout under `root` of a conversation run in `cwd`, last written `ago-ms` ago."
  [root day id cwd ago-ms]
  (let [f (fs/path (fs/create-dirs (fs/path root "sessions" "2026" "12" day)) (str "rollout-" id ".jsonl"))]
    (spit (str f) (str "{\"timestamp\":\"t\",\"type\":\"session_meta\",\"payload\":{\"id\":\"" id "\",\"cwd\":\"" cwd
                       "\",\"base_instructions\":\"" (apply str (repeat 9000 "x")) "\"}}\n{}\n"))
    (fs/set-last-modified-time f (- (System/currentTimeMillis) ago-ms))
    f))

(deftest a-session-codex-drives-is-touched
  (fs/with-temp-dir [root {}]
    (let [entry (fn [i] {:instance-id i :project-name "brian" :project-dir (str "/w/" i)
                         :session-name i :container i})
          snap  #(with-redefs [nido.session.state/read-registry    (constantly (into {} (map (juxt identity entry)) ["a" "b" "c" "d"]))
                               nido.session.state/container-alive? (constantly true)
                               sut/codex-root             root
                               sut/transcript-root        (fs/create-dirs (fs/path root "claude"))
                               sut/session-homes          (constantly {"/w/b" "/h/b"})]
                   (sut/snapshot {"a" 1 "b" 1 "c" 1 "d" 1}))
          by    #(into {} (map (juxt :session identity)) %)]
      (rollout! root "27" "1" "/w/a" hour)
      (rollout! root "20" "2" "/w/a" (* 90 hour))
      (rollout! root "27" "3" "/h/b" hour)
      (rollout! root "20" "4" "/w/c" (* 50 hour))
      (let [rows (by (snap))]
        (is (= {"a" false "b" false "c" true "d" true} (update-vals rows :candidate?))
            "in its worktree or its home, by its newest rollout; one it left two days ago, or never ran in, is offered")
        (is (= 50 (quot (:idle-ms (rows "c")) hour)))
        (is (nil? (:idle-ms (rows "d")))))
      (testing "a rollout written lately that does not say where it ran could be any session's"
        (spit (str (rollout! root "28" "5" "/w/x" 0)) "{\"type\":\"sess")
        (is (not-any? :candidate? (snap)))
        (is (not (sut/signals-ok? (snap)))))
      (testing "an old one is nobody's activity"
        (fs/set-last-modified-time (fs/path root "sessions/2026/12/28/rollout-5.jsonl")
                                   (- (System/currentTimeMillis) (* 30 hour)))
        (is (= 2 (count (sut/candidates (snap))))))
      (testing "with Codex's directory not there to read, nothing is offered"
        (with-redefs [sut/codex-root (fs/path root "none") sut/transcript-root (fs/path root "claude")]
          (is (nil? (#'sut/agents-last-seen))))))))

(defn- transcript!
  "A Claude transcript under `root`, in the directory named `project`, of a conversation begun in
   `cwd` (none named where nil), last written `ago-ms` ago."
  [root project id cwd ago-ms]
  (let [f (fs/path (fs/create-dirs (fs/path root project)) (str id ".jsonl"))]
    (spit (str f) (str "{\"type\":\"summary\"}\n" (when cwd (str "{\"type\":\"user\",\"cwd\":\"" cwd "\"}\n"))))
    (fs/set-last-modified-time f (- (System/currentTimeMillis) ago-ms))))

(defn- idle-h
  "Hours since an agent wrote for the session at `worktree` and `home`, nil for never."
  [root worktree home]
  (with-redefs [sut/codex-root      (fs/path root "codex")
                sut/transcript-root (fs/path root "claude")]
    (when-let [ms (sut/agent-last-seen worktree home (#'sut/agents-last-seen))]
      (quot (- (System/currentTimeMillis) ms) hour))))

(defn- idle-h* [seen worktree]
  (when-let [ms (sut/agent-last-seen worktree nil seen)] (quot (- (System/currentTimeMillis) ms) hour)))

(deftest an-agent-below-the-worktree-or-the-home-is-the-session-s
  (fs/with-temp-dir [root {}]
    (let [claude (fs/create-dirs (fs/path root "claude")) codex (fs/create-dirs (fs/path root "codex"))]
      (testing "Codex, by the parts of the cwd its rollout names"
        (rollout! codex "20" "1" "/w/feat/src/nido" (* 3 hour))
        (rollout! codex "20" "2" "/w/feat-2" hour)
        (is (= [3 1 nil] (map #(idle-h root % nil) ["/w/feat" "/w/feat-2" "/w/fea"])))
        (is (= 3 (idle-h root "/none" "/w/feat")) "a home as a worktree"))
      (testing "Claude, whose one name is a subdirectory's and a sibling's, by the cwd its transcript names"
        (transcript! claude "-w-my-session-1-src" "a" "/w/my_session.1/src" (* 5 hour))
        (transcript! claude "-w-my-session-1-src" "b" "/w/my_session.1-src" (* 2 hour))
        (is (= [5 2] (map #(idle-h root % nil) ["/w/my_session.1" "/w/my_session.1-src"]))))
      (testing "one that names no cwd, or whose directory a move renamed, counts"
        (transcript! claude "-w-bare-src" "c" nil (* 4 hour))
        (transcript! claude "-w-moved" "d" "/old/place" (* 6 hour))
        (is (= [4 6] (map #(idle-h root % nil) ["/w/bare" "/w/moved"])))))))

(deftest a-directory-that-does-not-list-is-no-silence
  ;; a glob answers empty for a directory it may not read, which would read as no activity
  (fs/with-temp-dir [root {}]
    (let [claude (fs/create-dirs (fs/path root "claude")) codex (fs/create-dirs (fs/path root "codex"))
          seen   #(with-redefs [sut/codex-root codex sut/transcript-root claude] (#'sut/agents-last-seen))]
      (is (some? (seen)) "an agent that never ran has nothing to read, and that is an answer")
      (transcript! claude "-w-feat" "a" "/w/feat" hour)
      (rollout! codex "20" "1" "/w/feat" hour)
      (is (some? (seen)))
      (doseq [d [claude (fs/path claude "-w-feat") codex (fs/path codex "sessions") (fs/path codex "sessions/2026/12/20")]
              mode ["-wx------" "rw-------"]]
        (fs/set-posix-file-permissions d mode)
        (try (is (nil? (seen)) (str d " " mode))
             (finally (fs/set-posix-file-permissions d "rwx------"))))
      (testing "a conversation that does not read counts by its time: lately for whom it may be, long ago for nobody"
        (transcript! claude "-w-feat" "a" nil (* 90 hour))
        (fs/set-posix-file-permissions (fs/path claude "-w-feat" "a.jsonl") "---------")
        (fs/set-last-modified-time (fs/path codex "sessions/2026/12/20/rollout-1.jsonl")
                                   (- (System/currentTimeMillis) (* 90 hour)))
        (fs/set-posix-file-permissions (fs/path codex "sessions/2026/12/20/rollout-1.jsonl") "---------")
        (reset! @#'sut/transcript-cwds {}) (reset! @#'sut/rollout-dirs {})
        (is (= 90 (idle-h* (seen) "/w/feat")))))))

(deftest an-agent-started-through-a-link-is-the-session-s
  (fs/with-temp-dir [tmp {}]
    (let [root (fs/real-path tmp)
          wt   (str (fs/create-dirs (fs/path root "wt")))
          home (str (fs/create-dirs (fs/path root "home")))
          lite (str (fs/create-sym-link (fs/path root "lite") wt))
          _    (fs/create-sym-link (fs/path home "worktree") wt)
          codex (fs/create-dirs (fs/path root "codex"))]
      (fs/create-dirs (fs/path root "claude"))
      (rollout! codex "20" "1" (str home "/worktree/src") (* 2 hour))
      (is (= 2 (idle-h root wt home)) "recorded as it was typed, through the home's worktree/ link")
      (rollout! codex "20" "2" (str wt "/src") hour)
      (is (= 1 (idle-h root wt home)) "or with the link resolved")
      (is (= 1 (idle-h root lite nil)) "a worktree that is a link, by where it points"))))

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
