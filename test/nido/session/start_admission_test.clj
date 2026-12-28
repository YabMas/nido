(ns nido.session.start-admission-test
  "What a session's start holds while it waits for the machine's gate: nothing [no-hold-and-wait]."
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [nido.design.check :as design]
   [nido.platform.admission :as admission]
   [nido.platform.runtime :as runtime]
   [nido.session.container :as csession]
   [nido.session.declared :as declared]
   [nido.session.engine :as engine]
   [nido.session.launcher :as launcher]
   [nido.session.lifecycle :as lifecycle]
   [nido.test.lifecycle :refer [with-session]]))

(def ^:private GiB (* 1024 1024 1024))

(def ^:private cost
  {:peak-bytes (* 3 GiB) :measured {:at "2026-12-22T00:00:00Z" :host "test" :samples 1 :bench "test"}})

(defn- with-gate
  "Call `(f available)` at a gate of its own, on a host whose available memory is `@available`: a
   session's start and a design's render each request 3 GiB, and neither uses any, so what is
   held is owed whole."
  [f]
  (let [d         (fs/create-temp-dir {:prefix "nido-start-admission"})
        available (atom 0)]
    (try
      (with-redefs-fn {#'admission/*root*            (constantly (fs/path d "admission"))
                       #'admission/*log-root*        (constantly (fs/path d "log"))
                       #'admission/*read-host*       (fn [] {:available-bytes @available :pressure 0.0 :processes []
                                                             :load 0.0 :cores 14})
                       #'admission/*read-cost-table* (constantly {:session-start (assoc cost :kind :session-start)
                                                                  :fukan         (assoc cost :kind :fukan)})
                       #'admission/*inherited-lease* (constantly nil)
                       #'admission/*own-cgroup*      (constantly nil)
                       #'admission/*own-tag*         (constantly nil)
                       #'admission/*own-host*        (constantly nil)
                       #'admission/*cgroup-of*       (constantly nil)
                       #'admission/*terminal?*       (constantly false)
                       ;; each start stands for a process of its own, inside no allocation
                       #'admission/enclosing         (constantly nil)
                       #'admission/poll-ms           20}
        #(f available))
      (finally (fs/delete-tree d)))))

(defn- render!
  "A design's render as nido makes it: a fukan Job the gate admits as a start of its own, waited
   for by whoever asked, with no backstop here."
  [& _]
  (let [l (admission/admit! :fukan {:nest? false})]
    (Thread/sleep 50)
    (admission/release! l)
    {:status :described :document "(Band x)"}))

(defn- start!
  "Bring session `name` up as a verb container of its own does, its lease held until it is up."
  [name]
  (future
    (let [lease (atom nil)]
      (binding [lifecycle/*admit* (delay (reset! lease (admission/admit! :session-start {:nest? false})))]
        (lifecycle/up! name {:project "brian" :wait true}))
      (admission/release! @lease)
      :up)))

(defn- starting-two
  "Call `(f available homes)` with two sessions' worktrees made and their starts' collaborators
   stubbed but the gate, the start's order and the render; `homes` collects the design each home
   written carries."
  [f]
  (with-gate
    (fn [available]
      (with-session {}
        (fn [wt _]
          (let [homes (atom [])
                root  (fs/parent wt)]
            (doseq [n ["one" "two"]] (fs/create-dirs (fs/path root n)))
            (with-redefs [lifecycle/worktree-path   (fn [_ _ n] (str (fs/path root n)))
                          design/describe           render!
                          launcher/write-artifacts! (fn [ctx _]
                                                      (swap! homes conj
                                                             (:section (or launcher/*design-section*
                                                                           (launcher/design-section
                                                                            "brian" (get-in ctx [:session :project-dir]))))))]
              (f available homes))))))))

(deftest a-bring-up-in-a-verb-container-answers-that-containers-memory-peak
  ;; what the :session-start bench adds to the session container's own peak
  (let [d    (fs/create-temp-dir {:prefix "nido-verb-peak"})
        peak (fs/file d "memory.peak")
        up   #(with-session {} (fn [_ _]
                                 (with-redefs [design/describe           (constantly {:status :described :document ""})
                                               launcher/write-artifacts! (constantly nil)]
                                   (lifecycle/up! "s1" {:project "brian" :wait true}))))]
    (try
      (with-redefs-fn {#'lifecycle/verb-id           (constantly "0123456789ab")
                       #'lifecycle/*own-memory-peak* (str peak)}
        (fn []
          (spit peak "300000000\n")
          (is (= 300000000 (:verb-memory-peak (up))))
          (testing "a peak the kernel gives none of is not said"
            (fs/delete peak)
            (let [r (up)]
              (is (map? r))
              (is (not (contains? r :verb-memory-peak)))))))
      (testing "outside a verb container the process's cgroup is not the bring-up's own"
        (with-redefs-fn {#'lifecycle/*own-memory-peak* (str peak)}
          (fn []
            (spit peak "300000000\n")
            (is (not (contains? (up) :verb-memory-peak))))))
      (finally (fs/delete-tree d)))))

(deftest two-starts-at-a-gate-with-room-for-one-both-finish
  (starting-two
   (fn [available homes]
     (reset! available (+ (* 3 GiB) @#'admission/headroom-bytes))
     (let [a (start! "one") b (start! "two")]
       (is (= [:up :up] [(deref a 30000 :stuck) (deref b 30000 :stuck)]))
       (is (= 2 (count @homes)))
       (is (every? #(re-find #"\(Band x\)" (str %)) @homes) "each briefed with its design"))))
  (testing "rendered while its start holds its lease, the design waits for room that lease owes"
    (starting-two
     (fn [available _]
       (reset! available (+ (* 3 GiB) @#'admission/headroom-bytes))
       (with-redefs [nido.session.lifecycle/before-admission! (constantly nil)]
         (let [a (start! "one")]
           (is (= :stuck (deref a 1500 :stuck)))
           (reset! available (* 64 GiB))
           (is (= :up (deref a 30000 :stuck)))))))))

(deftest a-start-has-its-project-s-built-services-before-it-asks-for-admission
  (let [order (atom [])
        up!   (fn [services]
                (reset! order [])
                (with-session {:up (fn [_] (swap! order conj :container) {:container "c" :route "r"})}
                  (fn [_ _]
                    (with-redefs [engine/load-session-edn (constantly {:services services})
                                  declared/services-up!   (fn [_ where _] (swap! order conj [:services (:project where)]) [])
                                  design/describe         (fn [& _] (swap! order conj :design) {:status :unmodelled})]
                      (binding [lifecycle/*admit* (delay (swap! order conj :admitted))]
                        (lifecycle/up! "feat" {:project "brian" :wait true})))))
                @order)]
    (is (= [[:services "brian"] :design :admitted :container]
           (up! [{:name :docs :scope :project :build {:context "."}}])))
    (is (= [:design :admitted :container] (up! [{:name :pg :scope :project :image "postgres"}]))
        "one that is only pulled opens no Job, and comes up with the container")))

(deftest a-briefing-says-when-its-design-s-render-was-given-up-for-want-of-room
  (with-redefs [design/describe (constantly {:status :undecidable
                                             :error "the design was not rendered: the machine had no room"})]
    (let [{:keys [section]} (launcher/design-section "brian" "/wt")]
      (is (re-find #"NOT SHOWN" section))
      (is (re-find #"the machine had no room" section)))))

(deftest a-refresh-builds-a-missing-session-image-in-its-turn
  ;; [no-start-around-the-gate]: a refresh asked before any bring-up builds the project's session
  ;; image itself, and holds nothing once its Jobs ask for room of their own [no-hold-and-wait]
  (with-gate
    (fn [available]
      (let [dir    (fs/create-temp-dir {:prefix "nido-refresh-image-"})
            held   #(count (filter (comp #{:admitted} :state) (#'admission/read-records)))
            stored (atom nil)
            builds (atom [])
            jobs   (atom [])
            logged (atom [])
            ctx    {:project "p" :project-dir "/nido/code/p" :config-dir (str dir) :release-image "nido:1"
                    :log #(swap! logged conj %)
                    :run-job (fn [_ _] (swap! jobs conj (held)) {:exit 0 :out "" :err ""})}
            decl   {:image {:dockerfile "Dockerfile"}
                    :services [{:name :pg :scope :project :refresh ["echo one"]}]}
            id     (str "sha256:" (apply str (repeat 64 "c")))
            go     #(csession/refresh! (fn [_ _] {:exit 0 :out ""}) ctx decl "pg")]
        (try
          (spit (str (fs/path dir "Dockerfile")) "ARG BASE\nFROM $BASE\n")
          (with-redefs [runtime/recorded-image (fn [_ _] @stored)
                        runtime/classic-build! (fn [_ _] (swap! builds conj (held)) id)
                        runtime/record-image!  (fn [_ i] (reset! stored i))
                        runtime/image-id       (fn [_ i] i)]
            (let [r (future (go))]
              (is (= :waits (deref r 400 :waits)) "no room: the refresh waits")
              (is (= [] @builds) "and builds nothing meanwhile")
              (is (some #(re-find #"waiting" %) @logged) "saying what it waits for")
              (reset! available (* 64 GiB))
              (is (= ["echo one"] (deref r 5000 :stuck)))
              (is (= [1] @builds) "built once, under a lease")
              (is (= [0] @jobs) "which is given back before a step's Job asks for its own room"))
            (reset! available 0)
            (is (= ["echo one"] (deref (future (go)) 5000 :stuck)) "with its image built it asks the gate for nothing")
            (reset! stored nil)
            (let [r (future (go))]
              (is (= :waits (deref r 400 :waits)))
              (reset! stored id)
              (reset! available (* 64 GiB))
              (is (= ["echo one"] (deref r 5000 :stuck)))
              (is (= [1] @builds) "one a bring-up built while it waited is not built again")))
          (finally (fs/delete-tree dir)))))))
