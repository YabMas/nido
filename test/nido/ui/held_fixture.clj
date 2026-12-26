(ns nido.ui.held-fixture
  "The dashboard's held readings, as a test drives them: emptied around it, waited for, and aged."
  (:require [nido.ui.held :as held]))

(def ^:private readings @#'held/readings)

(defn- await-renewals!
  "Wait for the running renewal of each reading `ks` answers to come to something; throws where one
   has not in 20 s."
  [ks]
  (let [deadline (+ (System/currentTimeMillis) 20000)]
    (while (some #(:renewing (get @readings %)) (ks))
      (when (> (System/currentTimeMillis) deadline)
        (throw (ex-info (str "a renewal did not settle: " (pr-str (filterv #(:renewing (get @readings %)) (ks)))) {})))
      (Thread/sleep 5))))

(defn with-nothing-held
  "Run `f` with no reading held before or after it. What it started renewing is waited for: a read
   still running would reach whatever the next test puts in its place."
  [f]
  (reset! readings {})
  (try (f)
       (await-renewals! #(keys @readings))
       (finally (reset! readings {}))))

(defn settled!
  "Wait for reading `k`'s running renewal to come to something; throws where it has not in 20 s."
  [k]
  (await-renewals! (constantly [k])))

(defn aged!
  "Make reading `k` `ms` older: its value and its newest attempt."
  [k ms]
  (let [older #(-> % (update :ms - ms) (update :ns - (* ms 1000000)))]
    (swap! readings update k #(cond-> % (:at %) (update :at older) (:asked %) (update :asked older)))))

(defn hold!
  "Hold `value` as reading `k`, taken now."
  [k value]
  (let [now {:ms (System/currentTimeMillis) :ns (System/nanoTime)}]
    (swap! readings assoc k {:value value :at now :asked now})))
