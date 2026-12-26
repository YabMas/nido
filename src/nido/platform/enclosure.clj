(ns nido.platform.enclosure
  "The Enclosure port — nido's own abstraction of containment (the factory design,
   ws-20261205-0d3cbd). An Enclosure is where an Attempt's or a Session's processes live: it is
   made for an Owner, every process started in it can be found again, all of them can be ended
   together, and what they use can be measured. How strongly it is enforced is its driver's, and
   each driver says so in the Capabilities it gives the Enclosure.

   nido runs in its runtime, and there one driver encloses: the container driver. Outside the
   runtime no driver of nido's encloses, and every operation refuses, naming the runtime — but in
   its test suite, which registers the driver that encloses for it, on a host or in the runtime
   (`register-host-driver!`, or the variable NIDO_HOST_ENCLOSURE_DRIVER naming it for every child
   the suite starts with its in-process core).

   HIDES which platform mechanism contains a process. A caller makes an Enclosure value, has the
   launcher start processes in it (the launcher wraps their argv through `wrap`), and lists, ends,
   samples and enumerates enclosures through the operations below.

   No driver starts a process. `wrap` only builds an argv; every command a driver runs to list,
   end, sample or enumerate (the container runtime's CLI) is made through the bounded call its
   caller hands it as `call` — platform-launch's call! — so no driver needs an edge back to the
   launcher. A reading a driver could not make answers Unavailable, never an empty reading; an end
   answers Ended, confirmed or not."
  (:require [clojure.string :as str]
            [nido.platform.enclosure.container :as container]))

(defonce ^:private registered
  ;; [key driver] the harness registered for outside the runtime, or nil.
  (atom nil))

(def ^:private host-driver-env
  "Names, as a qualified symbol, the var holding the driver a harness that runs nido outside its
   runtime encloses with, for every process it starts."
  "NIDO_HOST_ENCLOSURE_DRIVER")

(def ^:private host-driver-property
  "The JVM system property naming it as NIDO_HOST_ENCLOSURE_DRIVER does, for a JVM a harness starts
   by its own alias (deps.edn's :core-test)."
  "nido.host.enclosure.driver")

(defn ^{:malli/schema [:=> [:cat :keyword :map] :nil]}
  register-host-driver!
  "Register `driver`, under `k`, as the one that encloses outside nido's runtime: the test
   harness's seam (`bb nido:test`). No production process registers one; where one is, it
   encloses in the runtime too (`host-driver`)."
  [k driver]
  (reset! registered [k driver])
  nil)

(def ^:private suite-core-env
  "The variable the test suite sets on every child it starts, giving it an in-process core
   (`nido.core.client/local-env`). No production process has one — in the runtime every process
   speaks to the core daemon — so the harness driver an environment names is taken only with it."
  "NIDO_CORE_LOCAL")

(defn- named-driver
  "The driver var the environment (`getenv`) or the JVM's properties (`getprop`) name for the
   suite's seam, as a symbol, or nil: the variable only beside the suite's in-process core. Pure."
  [getenv getprop]
  (some-> (or (when (not-empty (getenv suite-core-env)) (getenv host-driver-env))
              (getprop host-driver-property))
          str/trim not-empty symbol))

(defn- host-registered
  "The [key driver] the test suite registered — by `register-host-driver!` in its own process, else
   by the var NIDO_HOST_ENCLOSURE_DRIVER names in a child it started (one with an in-process core,
   `suite-core-env`), or the system property nido.host.enclosure.driver a JVM its alias starts
   carries — resolved once; or nil. An environment naming a driver without the suite's in-process
   core names none: the seam is the suite's alone."
  []
  (or @registered
      (when-let [sym (named-driver #(System/getenv %) #(System/getProperty %))]
        (locking registered
          (or @registered
              (let [v @(requiring-resolve sym)]
                (reset! registered [(:key v) (:driver v)])))))))

(defn- drivers
  "Every driver this process can dispatch to, by key: the container driver, and the registered
   host driver where there is one."
  []
  (let [[k d] (host-registered)]
    (cond-> {:container container/driver} k (assoc k d))))

(defn- outside-runtime []
  (ex-info (str "nido runs in its runtime, and no Enclosure driver encloses outside it: bring the "
                "clutch up there with bb nido:runtime:up, and run nido's verbs in it")
           {:reason :outside-runtime}))

(defn ^{:malli/schema [:=> [:cat :string] :boolean]}
  made-here?
  "Whether a driver this process has made the Enclosure id `id`, so that it can be read here at
   all. A process group the test suite encloses its children in, inside its own container, is of no
   driver the core has."
  [id]
  (boolean (some (fn [[_ d]] ((:owns? d) id)) (drivers))))

(defn- driver-of
  "The driver an Enclosure id was made by: each driver names its ids in a form only it uses."
  [id]
  (or (some (fn [[k d]] (when ((:owns? d) id) k)) (drivers))
      (throw (ex-info (str "No Enclosure driver made the id " (pr-str id)) {:enclosure id}))))

(def aggregate-slices
  "The slices the runtime places nido's containers under, each one holding every container of its
   class — a unit of its own to measure, but no Enclosure: the cgroup parent of every Job's
   container (the container driver's) and of every session's (`nido.session.container`'s)."
  #{"nido-jobs.slice" "nido-sessions.slice"})

(defn- host-driver
  "The driver that encloses here: the test suite's, where it registered one
   (`host-registered`) — in nido's runtime too, where the suite is the landing's gate and its
   children are process groups of the container it runs in, so they share its files — else the
   container driver in nido's runtime [one-driver-in-the-runtime]; else none — throws, naming the
   runtime."
  []
  (cond
    (host-registered)    (first (host-registered))
    (container/runtime?) :container
    :else                (throw (outside-runtime))))

(defn- impl [driver op]
  (or (get-in (drivers) [driver op])
      (throw (ex-info (str "The " (name driver) " Enclosure driver has no " (name op)) {:driver driver}))))

(defn ^{:malli/schema [:=> [:cat :map [:enum :job :session :operator] :map] :Enclosure]}
  make
  "The Enclosure of `class` for `owner` on this host — an id of its own, which is also the unit
   name its usage is recorded under; the driver that encloses here, or the driver `opts` names as
   :driver; the caps its class takes (`opts` :caps overriding them); and the Capabilities that
   driver gives it. In nido's runtime that is the container driver: a :job Enclosure is a
   container of its own, the :operator Enclosure is the container this process runs in, and a
   :session Enclosure is the processes of this container that carry its id. Outside the runtime, a harness's registered driver; with
   none registered, throws naming the runtime. Builds a value; runs no command."
  [owner class opts]
  (let [driver (or (:driver opts) (host-driver))]
    (let [d (get (drivers) driver)]
      (when-not d (throw (ex-info (str "No Enclosure driver " (pr-str driver)) {:driver driver})))
      {:id           ((:new-id d) owner class)
       :owner        owner
       :class        class
       :driver       driver
       :caps         (merge ((:default-caps d) class) (:caps opts))
       :capabilities (:capabilities d)})))

(defn ^{:malli/schema [:=> [:cat :Enclosure] :Enclosure]}
  past-itself
  "`enclosure` as one started past its starter: where it is an :operator one, with an id of its own
   where its driver gives every other the same — so the deadline of a bounded call its starter runs
   beneath reads it as another's, and leaves it. Any other Enclosure as it is. Pure."
  [{:keys [driver owner class] :as enclosure}]
  (if-let [f (when (= :operator class) (get-in (drivers) [driver :past-id]))]
    (assoc enclosure :id (f owner class))
    enclosure))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe [:map [:class [:enum :job :session :operator]]
                                                     [:owner [:map [:kind :keyword] [:id :string]]]
                                                     [:truncated {:optional true} :boolean]]]]}
  owner-of
  "The class and Owner an Enclosure id names, read from the id alone — {:class :owner}, with
   :truncated where the driver cut the owner's id to fit its name — or nil for an id that names
   none: an id no driver made, or one whose driver names its Enclosures by a nonce (a
   container's). Metrology records an Enclosure's usage under its id and knows no work; a reader
   joins it to work through this."
  [id]
  (let [ds (drivers)]
    (when-let [k (some (fn [[k d]] (when ((:owns? d) (str id)) k)) ds)]
      (when-let [f (get-in ds [k :owner-of])] (f (str id))))))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe [:enum :job :session :operator]]]}
  class-of
  "The class an Enclosure id names, or nil for an id no driver made: read from its Owner where
   the id names one (`owner-of`), else from the id alone where its driver tells its class from it
   (a container's)."
  [id]
  (or (:class (owner-of id))
      (let [ds (drivers)]
        (when-let [k (some (fn [[k d]] (when ((:owns? d) (str id)) k)) ds)]
          (when-let [f (get-in ds [k :class-of])] (f (str id)))))))

(defn ^{:malli/schema [:=> [:cat :string] :string]}
  reached-at
  "The host name another process of the clutch reaches a server in the enclosure by: a Job's
   container by its name on the clutch's network, anything that shares its opener's network
   \"localhost\". Read from the id alone."
  [enclosure-id]
  ((impl (driver-of enclosure-id) :reached-at) enclosure-id))

(defn ^{:malli/schema [:=> [:cat :Enclosure [:sequential :string] :map]
                        [:map [:argv [:sequential :string]] [:env [:map-of :string :string]]
                         [:detached {:optional true} :boolean]]]}
  wrap
  "The argv and environment that start `argv` inside `enclosure`; it runs no command. `opts` says
   what the process is started with — {:dir :env :attempt}, its working directory, its environment
   and the Attempt it is (\"<job>/<n>\") — for a driver that starts it apart from this process (a
   Job's container), and is ignored by one that does not. :detached true where the argv only
   starts it and ends at once (a container run detached): what it started is then read and ended
   through the port alone."
  [enclosure argv opts]
  ((impl (:driver enclosure) :wrap) enclosure (vec argv) opts))

(defn ^{:malli/schema [:=> [:cat :Enclosure :map] :boolean]}
  refused-start?
  "Whether `result`, what the bounded call of `enclosure`'s :detached start answered, says plainly
   that nothing was started: its driver's word, false wherever that is in doubt."
  [enclosure result]
  (boolean (when-let [f (get-in (drivers) [(:driver enclosure) :refused-start?])] (f result))))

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
   Enclosure. The host's for a marker that names no Enclosure, and nil where none encloses here."
  [home]
  (if (string? home)
    (driver-of home)
    (or (some (fn [[k d]] (when ((:owns? d) (str (:marker home))) k)) (drivers))
        (when (or (host-registered) (container/runtime?)) (host-driver)))))

(defn ^{:malli/schema [:=> [:cat fn? [:or :string [:map {:closed true} [:pid :int] [:marker [:maybe :string]]]] [:sequential :int]]
                        [:or [:map {:closed true} [:elsewhere [:vector :int]] [:unread {:optional true} [:vector :int]]] :Unavailable]]}
  elsewhere
  "Which of `pids` are in another Enclosure than `home` — in any, where `home` is none — any
   command read through `call`; or that it could not be read, and why — never none in its place.
   `home` is an Enclosure's id, or `{:pid … :marker …}`: the Enclosure of what process `:pid` starts
   with the marker `:marker`. It is read by the driver that made that Enclosure (`home-driver`),
   the host's where there is none: by the marker each process carries, or what started it does. One
   whose place could not be read is named under :unread, and says nothing of the rest. None is, where
   no driver encloses here."
  [call home pids]
  (if-let [k (home-driver home)]
    ((impl k :elsewhere) call home (vec pids))
    {:elsewhere []}))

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

(defn ^{:malli/schema [:=> [:cat fn?] [:or [:map {:closed true} [:live [:set :string]]] :Unavailable]]}
  live
  "The ids of every enclosure with a live member on this machine, any command read through `call`;
   or that they could not be read, and why — never an empty set in its place. The driver that
   encloses here is read — and, under a harness outside the runtime, the container runtime's too
   when one answers — and a reading any of them could not make is the answer, since a partial set
   would read as enclosures ended."
  [call]
  (let [host     (host-driver)
        readings (cond-> [((impl host :live) call)]
                   (and (not= :container host) ((:present? container/driver)))
                   (conj ((impl :container :live) call)))]
    (if-let [u (some #(when (:unavailable %) %) readings)]
      u
      {:live (into #{} (mapcat :live) readings)})))

(defn ^{:malli/schema [:=> [:cat fn? :string] [:or [:map {:closed true} [:exit :int] [:oom-killed {:optional true} :boolean]]
                                                    [:map {:closed true} [:running [:= true]]]
                                                    [:map {:closed true} [:gone [:= true]]]
                                                    :Unavailable]]}
  exit-status
  "How an enclosure whose driver keeps its end ended — a container's exit code as its runtime
   recorded it, killed for memory or not — any command read through `call`; {:running true} while
   it runs, {:gone true} once nothing of it is kept, or Unavailable. An enclosure whose driver
   keeps no end of its own (a cgroup, a process group) answers Unavailable: its launcher's wrapper
   keeps the exit."
  [call enclosure-id]
  (if-let [f (get-in (drivers) [(driver-of enclosure-id) :exit-status])]
    (f call enclosure-id)
    {:unavailable true :why "this enclosure's driver keeps no exit of its own"}))

(defn ^{:malli/schema [:=> [:cat fn? :string] [:or [:map {:closed true} [:removed [:= true]]]
                                                    [:map {:closed true} [:removed [:= false]] [:why :string]]]]}
  remove!
  "Forget an ended enclosure whose driver keeps it past its end (a stopped container), any command
   run through `call`, once whatever is read of its end has been recorded; :removed true where
   nothing of it is kept now. An enclosure whose driver keeps nothing past its end answers removed."
  [call enclosure-id]
  (if-let [f (get-in (drivers) [(driver-of enclosure-id) :remove!])]
    (f call enclosure-id)
    {:removed true}))

(defn ^{:malli/schema [:=> [:cat fn?] [:or [:map {:closed true} [:exited [:set :string]]] :Unavailable]]}
  exited
  "The ids of every enclosure of this clutch that has ended but is still kept by its driver (a
   container stopped and not yet removed), any command read through `call`; or Unavailable. None
   where no container runtime answers (a harness's host driver keeps nothing past an end)."
  [call]
  (if (or (= :container (host-driver)) ((:present? container/driver)))
    ((impl :container :exited) call)
    {:exited #{}}))
