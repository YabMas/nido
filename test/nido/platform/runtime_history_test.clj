(ns nido.platform.runtime-history-test
  "A cutover's history: exactly the old host home's Attempt and run log trees, read-only in the
   clutch's own role containers alone, kept across every bring-up and upgrade by its label, until
   it is dropped."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.platform.runtime :as runtime]))

(def ^:private image
  "The release as every bring-up, import and upgrade starts a clutch: by its content id."
  (str "sha256:" (apply str (repeat 64 "a"))))

(def ^:private settings
  {:clutch "brian" :image image :release "abc" :user "1000:1000" :port 12800 :zone "Europe/Paris"
   :volumes {:machine "nido-machine" :code "nido-brian-code" :claude "nido-claude" :cache "nido-cache"
             :ctl "nido-brian-ctl" :secrets "nido-brian-secrets"}
   :history {"jobs" "/home/u/.nido/homes/brian/launch/jobs" "runs" "/home/u/.nido/homes/brian/runs"}})

(deftest the-history-label-reads-back-as-the-history-it-names
  (is (= (:history settings) (runtime/history-of-spec (runtime/history-spec (:history settings)))))
  (is (nil? (runtime/history-of-spec "")))
  (is (= {"home" "/h"} (runtime/history-of-spec "home=/h,evil=relative,Bad=/x")) "only absolute paths under plain names"))

(deftest a-role-container-reads-the-history-read-only-and-carries-it-in-its-labels
  (let [argv (runtime/role-argv settings :core)
        s (str/join " " argv)]
    (is (some #{"type=bind,src=/home/u/.nido/homes/brian/launch/jobs,dst=/nido/history/jobs,readonly"} argv))
    (is (some #{"type=bind,src=/home/u/.nido/homes/brian/runs,dst=/nido/history/runs,readonly"} argv))
    (is (str/includes? s "NIDO_HISTORY=/nido/history"))
    (is (some #{"nido.history=jobs=/home/u/.nido/homes/brian/launch/jobs,runs=/home/u/.nido/homes/brian/runs"} argv))
    (testing "so an upgrade, which makes the roles again from the core's labels, keeps it"
      (is (= (:history settings)
             (:history (runtime/settings-of
                        {"Config" {"Image" "sha256:x"
                                   "Labels" (into {} (for [[k v] (partition 2 argv) :when (= "--label" k)]
                                                       (str/split v #"=" 2)))}})))))))

(deftest no-verb-job-or-unhistoried-clutch-gets-a-history-mount
  (is (not (str/includes? (str/join " " (runtime/role-argv (dissoc settings :history) :core)) "/nido/history")))
  (is (not (str/includes? (str/join " " (runtime/verb-argv settings "v1" {:verb "session:up"})) "/nido/history"))
      "a verb container is no role of the clutch's own"))

(deftest the-gate-passes-the-history-binds-the-roles-need
  (let [argv (runtime/gate-argv settings)
        hist (second (drop-while #(not= ":history" %) argv))]
    (is (= "/home/u/.nido/homes/brian/launch/jobs,/home/u/.nido/homes/brian/runs" hist)
        "each root exactly, which the gate passes as a bind source and nothing below it")))

(deftest dropping-history-makes-the-gate-and-roles-again-without-it
  (let [calls (atom [])
        made  (atom #{})
        call  (fn [argv _]
                (swap! calls conj argv)
                (cond
                  (= ["docker" "inspect"] (take 2 argv))
                  (if (@made (last argv)) {:exit 0 :out "[{\"State\":{\"Running\":true},\"Config\":{\"Labels\":{}}}]"}
                      {:exit 1 :err "No such object"})
                  (= ["docker" "run"] (take 2 argv))
                  (do (swap! made conj (second (drop-while #(not= "--name" %) argv))) {:exit 0 :out ""})
                  :else {:exit 0 :out ""}))
        did (with-redefs [runtime/inspect (fn [_ n] (when (@made n) {"State" {"Running" true}}))]
              (runtime/drop-history! call settings ["runs"]))
        runs (filter #(= ["docker" "run"] (take 2 %)) @calls)
        core (some #(when (some #{"nido-brian-core"} %) %) runs)
        gate (some #(when (some #{"nido-brian-gate"} %) %) runs)]
    (is (seq did))
    (is (some #{"type=bind,src=/home/u/.nido/homes/brian/launch/jobs,dst=/nido/history/jobs,readonly"} core) "the rest is kept")
    (is (not (str/includes? (str/join " " core) "/nido/history/runs")) "the dropped one is mounted no more")
    (is (not (str/includes? (str/join " " gate) "brian/runs")) "and the gate binds it no more")))

(deftest dropping-history-takes-the-image-the-core-runs-and-refuses-a-tag-before-it-removes-anything
  (let [labels (into {} (for [[k v] (partition 2 1 (runtime/role-argv settings :core)) :when (= "--label" k)] (str/split v #"=" 2)))
        of     (fn [img] (runtime/settings-of {"Config" {"Image" img "Labels" labels}}))
        calls  (atom [])]
    (is (= image (:image (of (some #{image} (runtime/role-argv settings :core))))) "what the verb reads off a core is what it was started from")
    (with-redefs [runtime/inspect (fn [_ _] {"State" {"Running" true}})]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"never from \"nido:abc\""
                            (runtime/drop-history! (fn [argv _] (swap! calls conj argv) {:exit 0 :out ""}) (of "nido:abc") ["runs"]))))
    (is (empty? @calls) "the clutch runs on as it was")))

(deftest dropping-history-removes-nothing-where-a-container-could-not-be-read
  (doseq [n ["nido-brian-upgrade" "nido-brian-core"]]
    (let [calls (atom [])
          call  (fn [argv _] (swap! calls conj argv)
                  (cond (= ["inspect" n] [(second argv) (last argv)]) {:exit 1 :err "Cannot connect to the Docker daemon"}
                        (= "inspect" (second argv)) {:exit 1 :err "No such container"}
                        :else {:exit 0 :out ""}))]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"inspecting" (runtime/drop-history! call settings ["runs"])) n)
      (is (empty? (filter #(#{"rm" "run" "stop"} (second %)) @calls)) n))))

(deftest dropping-history-is-refused-while-an-upgrade-runs
  ;; r6-cutover N5: the containers it would remove are the upgrade's to replace
  (let [calls (atom [])
        call  (fn [argv _] (swap! calls conj argv) {:exit 0 :out ""})]
    (with-redefs [runtime/inspect (fn [_ n] (when (= "nido-brian-upgrade" n) {"State" {"Running" true}}))]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"an upgrade of clutch brian runs"
                            (runtime/drop-history! call settings ["runs"]))))
    (is (empty? (filter #(#{"rm" "run"} (second %)) @calls)) "nothing removed, nothing made")))
