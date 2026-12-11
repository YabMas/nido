(ns sim.fixture
  "A small codebase several workstreams share: a run store, a board, a queue."
  (:require [sim.h2 :as h]))

(def store "(ns sim.store \"The run store.\")
(defn- keep? [r] (some? (:id r)))
(defn- normalize [r] (assoc r :status (or (:status r) :new)))
(defn ^{:malli/schema [:=> [:cat :map] [:sequential :map]]} runs \"Every run kept.\" [db] (filter keep? (:runs db)))
(defn ^{:malli/schema [:=> [:cat :map :map] :map]} add \"Add a run.\" [db r] (update db :runs conj (normalize r)))
")
(def board "(ns sim.board \"The board.\")\n(defn render [runs] (map :id runs))\n")
(def queue "(ns sim.queue \"The dispatch queue.\")\n(defn- ready? [r] (= :new (:status r)))\n(defn next-run [runs] (first (filter ready? runs)))\n")

(defn code! []
  (h/code! "sim/store.clj" store) (h/code! "sim/board.clj" board) (h/code! "sim/queue.clj" queue))

;; What a designer writes when it establishes a module's design from its code: the element, and
;; the claims the module's behaviour must keep. Keyed by namespace.
(def survey
  {"sim.store" {:elements {"store" {:doc "The run store." :code "sim.store" :children ["store-runs" "store-add"]}
                           "store-runs" {:doc "runs: the runs the store keeps." :code "sim.store/runs"}
                           "store-add" {:doc "add: keep a new run." :code "sim.store/add"}}
                :claims {"runs-ids" {:doc "runs never returns a run without an id." :owner "store" :reads ["store-runs"]}
                         "add-new"  {:doc "add stores a run as :new unless it says otherwise." :owner "store" :reads ["store-add"]}}}
   "sim.board" {:elements {"board" {:doc "The board." :code "sim.board"}}
                :claims {"board-lists" {:doc "The board lists every run it is given." :owner "board" :reads ["board"]}}}
   "sim.queue" {:elements {"queue" {:doc "The dispatch queue." :code "sim.queue"}}
                :claims {"queue-fifo" {:doc "The queue hands out the oldest ready run first." :owner "queue" :reads ["queue"]}}}})

(defn affirm!
  "Step 1 of the design stage: the fabric says which of `scope` the design covers; the designer
   establishes the rest from the code (the survey). Returns the namespaces established."
  [ws scope]
  (h/build! ws)
  (let [gap (for [[n el] (h/coverage scope) :when (nil? el)] n)]
    (doseq [n gap] (h/design! (survey n)))
    (swap! h/st update-in [:cost ws :established] (fnil + 0) (count gap))
    (vec gap)))
