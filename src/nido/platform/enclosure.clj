(ns nido.platform.enclosure
  "The Enclosure port — nido's own abstraction of containment (the factory design,
   ws-20261205-0d3cbd). An Enclosure is where an Attempt's or a Session's processes live: it is
   made for an Owner, every process started in it can be found again, all of them can be ended
   together, and what they use can be measured. How strongly it is enforced is its driver's, and
   each driver says so in the Capabilities it gives the Enclosure.

   HIDES which platform mechanism contains a process. A caller makes an Enclosure value, has the
   launcher start processes in it (the launcher wraps their argv through `wrap`), and lists, ends,
   samples and enumerates enclosures through the operations below.

   No driver starts a process. `wrap` only builds an argv; every command a driver runs to list,
   end, sample, adopt or enumerate (`ps`, `systemctl`, `busctl`, the container runtime's CLI) is
   made through the bounded call its caller hands it as `call` — platform-launch's call! — so no
   driver needs an edge back to the launcher. A reading a driver could not make answers
   Unavailable, never an empty reading; an end answers Ended, confirmed or not."
  (:require [nido.platform.enclosure.container :as container]
            [nido.platform.enclosure.darwin :as darwin]
            [nido.platform.enclosure.systemd :as systemd]))

(def ^:private drivers
  {:systemd   systemd/driver
   :darwin    darwin/driver
   :container container/driver})

(defn- driver-of
  "The driver an Enclosure id was made by: each driver names its ids in a form only it uses."
  [id]
  (or (some (fn [[k d]] (when ((:owns? d) id) k)) drivers)
      (throw (ex-info (str "No Enclosure driver made the id " (pr-str id)) {:enclosure id}))))

(defonce ^:private call-port
  ;; The bounded call the host's probe runs through: platform-launch's call!, handed over when the
  ;; launcher loads (`bind-call!`), so no driver and not this port needs an edge back to it.
  (atom nil))

(defn ^{:malli/schema [:=> [:cat fn?] :nil]}
  bind-call!
  "Hand the port the bounded call its host probe runs through — platform-launch's call!, which the
   launcher hands over as it loads."
  [call]
  (reset! call-port call)
  nil)

(def aggregate-slices
  "The slices a driver places Enclosures under, each one holding every Enclosure of its class — a
   unit of its own to measure, but no Enclosure: systemd's per class. The darwin and container
   drivers place none."
  systemd/class-slices)

(defn- systemd-host?
  "Whether systemd's driver may have enclosed on this host, whether or not it can be asked now."
  []
  (boolean ((:may-have-enclosed? systemd/driver))))

(defn- decide-host
  "Which driver encloses on this host, probed once per process through `call`: systemd's only
   where its probe scope ran (`no-manager-no-scope`), the userland one everywhere else. Logs one
   line naming the driver it chose, and, where systemd's was declined, why."
  [call]
  (let [{:keys [encloses why]} (if call ((:probe! systemd/driver) call) {:why "no bounded call to probe with"})
        k (if encloses :systemd :darwin)]
    (binding [*out* *err*]
      (println (str "nido launcher: encloses with " (name k) " ("
                    (name (get-in drivers [k :capabilities :enforcement] :none)) " enforcement)"
                    (when (and why (systemd-host?)) (str "; systemd declined: " why))))
      (flush))
    k))

(defonce ^:private host (atom nil))

(defn- host-driver
  "The driver that encloses on this host, decided once per process by `decide-host` once the
   launcher has handed over its bounded call: systemd's where a user manager runs a probe scope,
   the userland one everywhere else. Before that nothing can be probed, so it is the userland one,
   and not kept."
  []
  (or @host
      (if-let [c @call-port]
        (locking host (or @host (reset! host (decide-host c))))
        :darwin)))

(defn- impl [driver op]
  (or (get-in drivers [driver op])
      (throw (ex-info (str "The " (name driver) " Enclosure driver has no " (name op)) {:driver driver}))))

(defn ^{:malli/schema [:=> [:cat :map [:enum :job :session :operator] :map] :Enclosure]}
  make
  "The Enclosure of `class` for `owner` on this host — an id of its own, which is also the unit
   name its usage is recorded under; the host's driver, or the container driver where `opts` names
   `:driver :container` (never for a :session Enclosure, which no container encloses, and the only
   driver a caller may name: which of the others encloses is the host's to answer); the caps
   its class takes (`opts` :caps overriding them); and the Capabilities that driver gives it.
   Builds a value; runs no command."
  [owner class opts]
  (let [named  (:driver opts)
        _      (when-not (contains? #{nil :container} named)
                 (throw (ex-info (str "An Enclosure names no driver but the container one, not " (pr-str named)
                                      ": the host decides which encloses otherwise")
                                 {:driver named})))
        driver (or named (host-driver))]
    (when (and (= :container driver) (= :session class))
      (throw (ex-info "A Session's Enclosure never runs under the container driver"
                      {:owner owner :class class})))
    (let [d (get drivers driver)]
      {:id           ((:new-id d) owner class)
       :owner        owner
       :class        class
       :driver       driver
       :caps         (merge ((:default-caps d) class) (:caps opts))
       :capabilities (:capabilities d)})))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe [:map [:class [:enum :job :session :operator]]
                                                     [:owner [:map [:kind :keyword] [:id :string]]]
                                                     [:truncated {:optional true} :boolean]]]]}
  owner-of
  "The class and Owner an Enclosure id names, read from the id alone — {:class :owner}, with
   :truncated where the driver cut the owner's id to fit its name — or nil for an id that names
   none: an id no driver made, or one whose driver names its Enclosures by a nonce (macOS's, a
   container's). Metrology records an Enclosure's usage under its id and knows no work; a reader
   joins it to work through this."
  [id]
  (when-let [k (some (fn [[k d]] (when ((:owns? d) (str id)) k)) drivers)]
    (when-let [f (get-in drivers [k :owner-of])] (f (str id)))))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe [:enum :job :session :operator]]]}
  class-of
  "The class an Enclosure id names, or nil for an id no driver made: read from its Owner where
   the id names one (`owner-of`), else from the id alone where its driver tells its class from it
   (macOS's, a container's)."
  [id]
  (or (:class (owner-of id))
      (when-let [k (some (fn [[k d]] (when ((:owns? d) (str id)) k)) drivers)]
        (when-let [f (get-in drivers [k :class-of])] (f (str id))))))

(defn ^{:malli/schema [:=> [:cat :Enclosure [:sequential :string]]
                        [:map [:argv [:sequential :string]] [:env [:map-of :string :string]]]]}
  wrap
  "The argv and environment that start `argv` inside `enclosure`; it runs no command."
  [enclosure argv]
  ((impl (:driver enclosure) :wrap) enclosure (vec argv)))

(defn ^{:malli/schema [:=> [:cat fn? :Enclosure [:sequential :int]]
                        [:map [:adopted [:vector :int]] [:failed [:vector [:map [:pid :int] [:why :string]]]]]]}
  adopt!
  "Move live processes into `enclosure`, under its caps, any command run through `call`: answers
   the pids moved and each it could not move with why — one moved where its caps could not be set
   among them. A process not moved stays where it was; a driver that cannot move a running
   process answers every one not moved."
  [call enclosure pids]
  ((impl (:driver enclosure) :adopt!) call enclosure (vec pids)))

(defn ^{:malli/schema [:=> [:cat fn? :string] [:or [:map {:closed true} [:members [:vector :int]]] :Unavailable]]}
  members
  "The live pids of an enclosure, any command read through `call`; or that they could not be read,
   and why — never an empty vector in its place."
  [call enclosure-id]
  ((impl (driver-of enclosure-id) :members) call enclosure-id))

(defn- home-driver
  "The driver that made the Enclosure `home` names, as `elsewhere` takes it. Of a process and the
   marker it hands on, the one that made the marker's, whichever encloses on this host now: a
   process whose own probe chose another driver than its starter's still runs in its starter's
   Enclosure. But systemd's for a process moved into one of its slices while it ran, whose marker is
   older than the move; and the host's for a marker that names no Enclosure."
  [home]
  (if (string? home)
    (driver-of home)
    (let [{:keys [pid marker]} home
          k (some (fn [[k d]] (when ((:owns? d) marker) k)) drivers)]
      (cond (nil? k)                         (host-driver)
            ((:moved-in? systemd/driver) pid) :systemd
            :else                            k))))

(defn ^{:malli/schema [:=> [:cat fn? [:or :string [:map {:closed true} [:pid :int] [:marker [:maybe :string]]]] [:sequential :int]]
                        [:or [:map {:closed true} [:elsewhere [:vector :int]]] :Unavailable]]}
  elsewhere
  "Which of `pids` are in another Enclosure than `home` — in any, where `home` is none — any
   command read through `call`; or that it could not be read, and why — never none in its place.
   `home` is an Enclosure's id, or `{:pid … :marker …}`: the Enclosure of what process `:pid` starts
   with the marker `:marker`. It is read by the driver that made that Enclosure (`home-driver`),
   the host's where there is none; the driver tells which one it is by what places a process under
   it — where the starter runs, or the marker."
  [call home pids]
  ((impl (home-driver home) :elsewhere) call home (vec pids)))

(defn ^{:malli/schema [:=> [:cat fn? :string] :Ended]}
  end!
  "End every member of an enclosure, any command run through `call`: answers :ended once no member
   is left, or that the end was not confirmed, and why."
  [call enclosure-id]
  ((impl (driver-of enclosure-id) :end!) call enclosure-id))

(defn ^{:malli/schema [:=> [:cat fn? :string] [:or [:map {:closed true} [:usage :map]] :Unavailable]]}
  sample
  "What an enclosure's members use now, each figure marked partial where the driver cannot see it
   whole; any command read through `call`; or that nothing could be read, and why."
  [call enclosure-id]
  ((impl (driver-of enclosure-id) :sample) call enclosure-id))

(defn- other-host-driver
  "The driver that could have enclosed on this host before the one that does now, or nil: which one
   does is decided at each start, so a host whose systemd declined once holds what the userland
   driver made, and the other way round. Named even where it cannot be asked now, its bus or its
   commands gone: its reading then answers Unavailable, never nothing."
  []
  (cond (= :systemd (host-driver)) :darwin
        (systemd-host?)            :systemd))

(defn ^{:malli/schema [:=> [:cat :string] :boolean]}
  another-drivers?
  "Whether the Enclosure `id` names was made by a driver other than the one that encloses on this
   host now, and not by the container one: what a reading of `live` that is `:partial` may miss."
  [id]
  (let [k (some (fn [[k d]] (when ((:owns? d) (str id)) k)) drivers)]
    (boolean (and k (not (#{:container (host-driver)} k))))))

(defn ^{:malli/schema [:=> [:cat fn?] [:or [:map {:closed true} [:live [:set :string]]
                                             [:partial {:optional true} :string]] :Unavailable]]}
  live
  "The ids of every enclosure with a live member on this machine, any command read through `call`;
   or that they could not be read, and why — never an empty set in its place. Every driver that may
   have enclosed on this host is read — its own, the one that may have before it
   (`other-host-driver`) and the container runtime's when one answers. A reading its own or the container's could not make
   is the answer, since a partial set would read as enclosures ended. One the other could not is
   `:partial`, saying why, since a systemd that declined to enclose may never answer: none of that
   driver's (`another-drivers?`) is then read as ended for not being listed."
  [call]
  (let [readings (cond-> [((impl (host-driver) :live) call)]
                   ((:present? container/driver)) (conj ((impl :container :live) call)))
        other    (when-let [k (other-host-driver)] ((impl k :live) call))]
    (or (some #(when (:unavailable %) %) readings)
        (cond-> {:live (into #{} (mapcat :live) (conj readings other))}
          (:unavailable other) (assoc :partial (:why other))))))
