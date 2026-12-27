(ns tasks.nido-coordinator
  "Bb task entry points for what remains of coordinator control once the core coordinates: the
   status of the supervised services and the sources, and the halt that stops intake.

   Usage:
     bb nido:coordinator:status
     bb nido:halt [:note \"...\"] / bb nido:coordinator:resume"
  (:require
   [clojure.string :as str]
   [nido.coordinator.daemon.breakers :as breakers]
   [nido.coordinator.daemon.halt :as halt]
   [nido.coordinator.daemon.held-fires :as held]
   [nido.coordinator.source.queue :as queue]
   [nido.coordinator.source.state :as sst]
   [nido.coordinator.work.core :as wcore]
   [nido.platform.task-args :as task-args]))

(defn- not-connected
  "What a source holding a connection says while it is not open: its state, since when, and when it
   last was — or nil, open or holding none."
  [{:keys [connection]}]
  (when (and connection (not= :open (:state connection)))
    (let [{:keys [state since last-connected-at]} connection]
      (str "not connected (" (name state) ") since " since
           "; last connected " (or last-connected-at "never")))))

(defn- unanswered
  "What intake status says of a source whose last pass failed: that what it watches could not be
   asked, with the error and the first line of why, or that what came could not be taken in. Nil
   where the pass went well, or none was made."
  [{:keys [last-poll-result]}]
  (when-let [error (when (map? last-poll-result) (:error last-poll-result))]
    (if (= :deliver-failed error)
      "arrivals could not be taken in"
      (str "could not be asked: " (name error)
           (some->> (:detail last-poll-result) str str/split-lines (remove str/blank?) first (str " — "))))))

(defn- source-health
  "One source's health, as intake status prints it. An open breaker, or live messages that do not
   arrive, is said beside a connection that is down, never instead of it."
  [s]
  (cond
    (= :open (:breaker s)) (str "breaker OPEN: "
                                (or (unanswered s) "unknown")
                                (some->> (not-connected s) (str "; ")))
    (:live-messages-missing s)
    (str "live message events are not reaching it — message " (-> s :live-messages-missing :ts)
         " was read back by catch-up while the connection was open; subscribe the Slack app's bot"
         " to message.channels and message.groups"
         (some->> (not-connected s) (str "; ")))
    :else (or (not-empty (str/join "; " (keep #(% s) [unanswered not-connected]))) "OK")))

(defn- refused-dispatch-lines
  "The lines intake status prints for each claimed envelope whose dispatch keeps throwing: its
   source type and source-config — for a direct-target envelope, the project and trigger it is
   aimed at instead — its identity, how often, the last refusal and when. Nobody is asked about
   one; this is where a person sees it. nil (the queue could not be read) is said, not read as
   none refused."
  [refused]
  (cond
    (nil? refused) ["Refused dispatches: the queue could not be read"]
    (seq refused)
    (into [(format "Refused dispatches (%d) — tried again every pass until it retires:" (count refused))]
          (map (fn [{:keys [envelope count refusal at]}]
                 (let [{:keys [broadcast target]} envelope]
                   (format "  %s  %s  ×%d, last %s — %s"
                           (cond broadcast (format "%s %s" (some-> (:type broadcast) name)
                                                   (pr-str (:source-config broadcast)))
                                 target    (format "→ %s/%s" (some-> (:project target) name)
                                                   (some-> (:trigger target) name))
                                 :else     (some-> (:type envelope) name))
                           (or (:id envelope) (:queue/claim envelope)) count at refusal))))
          refused)))

(defn- held-fire-lines
  "The lines intake status prints for each fire a breaker held back that awaits a person's
   decision — :held, or :firing until the intake host released it — with its project and trigger,
   the item's ref, its identity, when it was held and whether its breaker is open. Nobody is
   asked about one; it is decided with bb nido:trigger:held:fire / :discard or on the ops panel.
   nil (the store could not be read) is said, not read as none held."
  [rs]
  (cond
    (nil? rs) ["Held fires: the store could not be read"]
    (seq rs)
    (into [(format "Held fires (%d) — an open breaker held them back; each waits for a person's Fire or Discard (bb nido:trigger:held):" (count rs))]
          (map (fn [{:keys [project trigger ref identity held-at state]}]
                 (format "  %s/%s  %s  %s  held %s  %s  breaker %s"
                         (name project) (name trigger) (or ref "-") identity held-at (name state)
                         (if (breakers/tripped? project trigger) "OPEN" "closed"))))
          rs)))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  status [& _args]
  (println "Core socket:" (if (try (wcore/request! {:op :state :ws "status/probe"}) true
                                   (catch Exception _ false))
                            "answering" "NOT answering"))
  (when-let [h (halt/read-halt-info)]
    (println "Halted:     " (name (:source h)) "—" (or (:note h) "(no note)") "— intake stopped")
    (println "Halted at:  " (:halted-at h)))
  (let [hashes (sst/list-state-hashes)
        states (map (fn [h] [h (sst/read-state h)]) hashes)
        open   (filter (fn [[_ s]] (= :open (:breaker s))) states)]
    (when (seq hashes)
      (when (seq open)
        (println (format "⚠ %d source breaker(s) OPEN — auto-recovers on cooldown; force now: bb nido:coordinator:source:reset"
                         (count open))))
      (println "Sources:")
      (doseq [[h s] states]
        (println (format "  %s %s  (%s, %s)" (name (or (:type s) :unknown)) h (source-health s)
                         (or (:last-polled-at s) "never polled"))))))
  (run! println (refused-dispatch-lines (try (queue/refused) (catch Exception _ nil))))
  (run! println (held-fire-lines (try (held/awaiting) (catch Exception _ nil)))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  halt
  "bb nido:halt [:note \"...\"] — stops intake: no source is polled and no arrival opens anything."
  [& args]
  (let [[_ opts] (task-args/split-args args)]
    (halt/halt! {:source :user :note (some-> (:note opts) str)})
    (println "Coordinator: halted (user). Resume with: bb nido:coordinator:resume")))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  resume
  "bb nido:coordinator:resume — clears halted.edn so intake picks back up."
  [& _args]
  (halt/resume!)
  (println "Coordinator: resumed (halted.edn removed)."))
