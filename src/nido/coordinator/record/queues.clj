(ns nido.coordinator.record.queues
  "What waits now, and on what: the catalogue's resources as the core's dispatcher counts them —
   each with its capacity, the Jobs, units and streams holding it, and the Jobs waiting on it in the
   order they will be admitted — and the machine's gate, its memory and its CPU, which every clutch
   on the machine shares and the core does not count.

   HIDES that the catalogue is read through core-client from the streams the core's store holds a
   live Job or an open unit on, and the gate from Platform's lease files. A reader gets the two as
   they stand at one read, never a store or a lease file."
  (:require [nido.core.client :as client]
            [nido.platform.admission :as admission]))

(defn ^{:malli/schema [:=> [:cat [:? :map]]
                       [:map {:closed true}
                        [:queues {:optional true} [:vector :map]]
                        [:unreadable {:optional true} :string]
                        [:gate :map]]]}
  now
  "The queues now: {:queues [queue …] :gate status}, each queue as `nido.core.buffer/queues` reads
   it and the gate as `gate`, the GateStatus the caller read, or with none given as
   `nido.platform.admission/status` answers it — or :unreadable, saying why, in place of :queues
   when the core could not be read. The gate is read either way: it lives in files on the machine,
   not in the core."
  ([] (now (admission/status)))
  ([gate]
   (let [r (client/queues)]
     (cond
       (client/unavailable? r) {:unreadable (str "the core did not answer: " (get-in r [:unavailable :message]))
                                :gate gate}
       (:error r)              {:unreadable (str "the core refused the read: " (pr-str (:error r))) :gate gate}
       :else                   {:queues (:queues r) :gate gate}))))
