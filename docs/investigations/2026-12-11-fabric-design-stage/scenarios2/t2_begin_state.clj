;; T2 — the same two workstreams on a project whose design is checked in (canvas, judged by earlier
;; work) and on one with no design at all (a project not on fukan: nido holds what it establishes).
;; No flag says which: step 1 (affirm) asks the fabric what the scope's design covers and
;; establishes only the rest. The second workstream reuses what the first established.
(require '[sim.h2 :as h] '[sim.fixture :as f])
(def home (keyword (or (System/getenv "SIM_HOME") "canvas")))
(def mature? (= home :canvas))
(h/start! "t2-begin-state" (first *command-line-args*) home)
(f/code!)
(when mature?
  ;; earlier work: the design is checked in and each claim has standing evidence
  (doseq [n ["sim.store" "sim.board" "sim.queue"]] (h/design! (f/survey n)))
  (h/intent! "w0" {:goal-doc "Earlier work" :done-when ["the store" "the board" "the queue"]
                   :serves {"store" [1] "board" [2] "queue" [3]}
                   :argue {["store" 1] ["runs-ids" "add-new"] ["board" 2] ["board-lists"] ["queue" 3] ["queue-fifo"]}})
  (h/round! "w0")
  (swap! h/st assoc :cost {}))

(h/intent! "w1" {:goal-doc "A person sees the runs nido holds"
                 :done-when ["runs without an id never show" "the board lists runs"]})
(def gap1 (f/affirm! "w1" ["sim.store" "sim.board"]))
(h/intent! "w1" {:serves {"store" [1] "board" [2]} :argue {["store" 1] ["runs-ids"] ["board" 2] ["board-lists"]}})
(h/step! "w1" (str "affirmed; established " gap1)
         {:judge-truth (if mature? [] ["board-lists" "runs-ids"])
          :judge-just ["w1:fulfils-board-2" "w1:fulfils-store-1"]})
(h/round! "w1")
(h/step! "w1" "cleared" {:judge [] :cleared? true})

(h/intent! "w2" {:goal-doc "Queued runs are dispatched in order and shown"
                 :done-when ["the oldest ready run goes first" "the board lists runs"]})
(def gap2 (f/affirm! "w2" ["sim.board" "sim.queue"]))
(h/intent! "w2" {:serves {"queue" [1] "board" [2]} :argue {["queue" 1] ["queue-fifo"] ["board" 2] ["board-lists"]}})
(h/step! "w2" (str "affirmed; established " gap2 " — the board is reused")
         {:judge-truth (if mature? [] ["queue-fifo"])
          :judge-just ["w2:fulfils-board-2" "w2:fulfils-queue-1"]})
(h/round! "w2")
(h/step! "w2" "cleared" {:judge [] :cleared? true})
(println "established:" {:w1 gap1 :w2 gap2})
(h/report! (str (first *command-line-args*) "/report.edn"))
