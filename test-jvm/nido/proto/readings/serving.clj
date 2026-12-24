(ns nido.proto.readings.serving
  "Which of a Session's service Jobs serve, on a copy: every stream of its log folded by the core's
   own rules (`nido.core.store/history`), and after every fact the `:serving` a Session's state holds,
   with who it says is up, compared with a scan of the Session's Jobs written out here
   [a-session-keeps-which-jobs-serve up-is-read-from-what-serves]."
  (:require [nido.core.domain :as d]
            [nido.core.fold :as fold]
            [nido.core.store :as store]))

(defn- serving-scan
  "The ids of the Jobs of Session state `st` that serve, worked out of them all: the rule before the
   fold kept it, sharing nothing with the fold."
  [st]
  (set (for [[id t] (:jobs st)
             :when (and (not (#{:completed :failed :cancelled} (:status t)))
                        (not= "pg" (str (get-in t [:spec :service])))
                        (> (or (get-in t [:machine :opened-at]) 0) (or (:down-at st) 0)))]
         id)))

(defn- up-scan
  "Who of Session state `st` is up, by `serving-scan`; `probe` answers for a Session with no Job."
  [st probe]
  (set (for [[n m] (:members st)
             :when (cond (:lite? m)       true
                         (seq (:jobs st)) (seq (serving-scan st))
                         probe            (probe m)
                         :else            false)]
         n)))

(defn- wrong
  "What state `st` gets wrong, or nil: a Session's `:serving` or who is up against the scan, or any
   other stream's state holding `:serving`."
  [st]
  (if-not (:session-stream st)
    (when (contains? st :serving) {:not-a-session true :serving (:serving st)})
    (let [scan (serving-scan st)
          ups  (for [[said probe] {:none nil :yes (constantly true) :no (constantly false)}
                     :let [today (up-scan st probe) now (d/session-members-up st probe)]
                     :when (not= today now)]
                 {:probe said :today today :now now})]
      (when (or (not= scan (:serving st)) (seq ups))
        {:serving (:serving st) :scan scan :up (vec ups)}))))

(defn on-copy
  "Every stream of the copy at `home`, already held apart from every live home (`bench/use-home!`),
   compared after each fact: {:ok :sessions :facts :session-facts :downs :job-ends :disagreements
   :first}. Not :ok when anything disagrees, nor when the copy held no down or no Job's end of a
   Session, since it would then have shown nothing."
  [home]
  (let [seen  (volatile! {:facts 0 :session-facts 0 :disagreements 0 :first []})
        apply-row fold/apply-row
        totals (with-redefs [fold/apply-row
                             (fn [acc r]
                               (let [acc (apply-row acc r)
                                     st  (:state acc)
                                     bad (wrong st)]
                                 (vswap! seen #(cond-> (update % :facts inc)
                                                 (:session-stream st) (update :session-facts inc)
                                                 bad (update :disagreements inc)
                                                 (and bad (< (count (:first %)) 10))
                                                 (update :first conj (assoc bad :ws (:ws r) :tx (:tx r) :i (:i r)))))
                                 acc))]
                 (store/history (str home "/core/core.db") ""
                                (fn [out {:keys [ws events state]}]
                                  (let [n (fn [kind] (count (filter #(= kind (:event %)) events)))
                                        bad (wrong state)]
                                    (when bad
                                      (vswap! seen #(cond-> (update % :disagreements inc)
                                                      (< (count (:first %)) 10)
                                                      (update :first conj (assoc bad :ws ws :at-end-of-tx true)))))
                                    (cond-> out
                                      (:session-stream state) (-> (update :sessions conj ws)
                                                                  (update :downs + (n :session-down))
                                                                  (update :job-ends + (n :job-ended))))))
                                {:sessions #{} :downs 0 :job-ends 0}))
        {:keys [downs job-ends]} totals
        r (merge @seen (update totals :sessions count))]
    (assoc r :ok (and (zero? (:disagreements r)) (pos? downs) (pos? job-ends)))))
