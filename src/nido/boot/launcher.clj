(ns nido.boot.launcher
  "The launcher's own ports, as a composition root binds them for an owned process that is no Job's
   Attempt: the recorder that confirms its Owner durable in the core store, and its clutch's
   operator Enclosure [owned-before-it-exists] [operator-enclosure].

   bb.edn's :init binds them in every task's process (`bind!`), and so does the admission wrapper
   (`tasks.nido-admission`), which runs from a bare classpath — a core release carries no bb.edn —
   so every Enclosure a wrapper makes is owned by an Owner the recorder confirms. That is why this
   namespace reaches only the core client, the Enclosure port and the core's release record, all of
   which load without nido's library dependencies."
  (:require [nido.core.client :as client]
            [nido.core.release :as release]
            [nido.platform.enclosure :as enclosure]
            [nido.platform.launch :as launch]))

(def ^:private operator-ms
  "How long the core has to say its clutch's operator is recorded before the store's own record is
   read instead. A core may take the connection and say nothing, and the recovery that replaces such a
   core asks this before its first command."
  10000)

(defn- operator-recorded
  "The core's word on the operator `owner` (`client/owner-recorded`), or :unreachable where it gave
   none within `operator-ms`: asked on a thread of its own, which holds no process open."
  [owner]
  (let [said (promise)
        ask  (bound-fn [] (deliver said (try (client/owner-recorded owner) (catch Throwable t t))))]
    (doto (Thread. ^Runnable ask) (.setDaemon true) (.setName "nido-operator-recorded") (.start))
    (let [a (deref said operator-ms {:recorded :unreachable
                                     :cause (str "the core did not say within " (quot operator-ms 1000) "s")})]
      (if (instance? Throwable a) (throw a) a))))

(defn- operator-in-store
  "Whether its clutch's operator `owner` is durable in the core store when no core answers — a
   verb run while the core is stopped (its start, an upgrade, a split): read in this process from
   the record the core writes once its store holds that Owner (`release/operator-of`), so nothing
   is started to learn it; refused, naming the setup command, where the store holds none yet — a
   clutch set up by no one [owned-before-it-exists] [operator-enclosure]."
  [{:keys [id]} _unreached]
  (let [home (release/nido-home)
        op   (release/operator-of home)]
    (cond
      (nil? op)          {:recorded :refused :reason :clutch-not-set-up
                          :cause (str "no core answers, and the store under " home " records no operator: "
                                      "set the clutch up first — `clojure -M -m nido.core.release setup` "
                                      "from nido's checkout, with NIDO_HOME naming its home")}
      (= id (:id op))    {:recorded :committed :position 0 :committed-at (:at op)}
      :else              {:recorded :refused :reason :owner-not-held})))

(defn ^{:malli/schema [:=> [:cat] :map]}
  operator-enclosure
  "Its clutch's operator Enclosure: the :operator-class Enclosure owned by the :operator Owner its
   clutch's core store records [operator-enclosure], in which a person's verb, or what the
   dashboard keeps past itself, starts an owned process."
  []
  (enclosure/make {:kind :operator :id (client/operator-key)} :operator {}))

(defn ^{:malli/schema [:=> [:cat] :map]}
  launcher-ports
  "platform-launch's ports in a process that reaches the core through its client: :recorder, which
   commits no Attempt and confirms an Owner durable in the core store (`client/owner-recorded`) —
   its clutch's operator, when no core answers, confirmed by its store instead
   (`operator-in-store`) — and :operator, its clutch's operator Enclosure."
  []
  {:recorder {:attempt (fn [_] {:recorded :refused :reason :not-a-job-attempt})
              :owner   (fn [owner]
                         (if (= :operator (:kind owner))
                           (let [a (operator-recorded owner)]
                             (if (= :unreachable (:recorded a)) (operator-in-store owner a) a))
                           (client/owner-recorded owner)))}
   :operator operator-enclosure})

(defn ^{:malli/schema [:=> [:cat] :nil]}
  bind!
  "Bind platform-launch's ports in this process, lazily: its recorder (`launcher-ports`), its
   operator port, and the Enclosure its bounded calls run in when it was started inside none — its
   clutch's operator Enclosure, made at its first call. What a composition root does once, before
   it starts or calls anything."
  []
  (let [ports (delay (launcher-ports))]
    (alter-var-root #'launch/*recorder* (constantly (delay (:recorder @ports))))
    (alter-var-root #'launch/*operator* (constantly (fn [] ((:operator @ports)))))
    (alter-var-root #'launch/*enclosure* (constantly (delay ((:operator @ports))))))
  nil)
