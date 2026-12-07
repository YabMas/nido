(ns nido.boot.jobs
  "The job port a composition root binds for the Session band (`nido.session.service-job`): a
   Session's service Jobs opened, recorded and failed, and its downs committed, through the
   job-client and the core client. bb.edn's :init installs it, lazily, in every task's process."
  (:require [nido.coordinator.agent :as agent]
            [nido.core.client :as client]))

(defn ^{:malli/schema [:=> [:cat] :map]}
  port
  "The job port, over this process's core client."
  []
  {:session-key client/session-key
   :open        agent/open-handed!
   :recorder    agent/recorder
   :fail        (fn [session job why]
                  (client/command! session (str "outcome/" session "/" job "/1")
                                   {:command :record-outcome :job job :attempt 1 :outcome :failed
                                    :detail {:reason :not-started :because (str why)}}))
   :down        agent/commit-session-down!})
