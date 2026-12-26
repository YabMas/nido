(ns nido.platform.occupancy
  "Whether somebody is in a session: read by the core from the clutch's running containers.

   A session's code lies on the clutch's volumes, so whoever works in it has a process in a
   container that mounts them: a shell, a remote editor or a web terminal run into the session's own
   container, a chat's agent in a container of its own, a Job, a shell in the cli container. A pid
   means nothing outside its container, so each is read inside its own, by one bounded exec
   (`script`), and told from what nido runs there by what started it, never by a list of pids.

   In the session's own container everybody is somebody but its two inits (the runtime's, and the
   image's own beneath it, which runs the supervisor), what its supervisor started and what
   nido itself asks in it (`container/own-exec`), a health check and this reading among them; a setup
   step, which works in the session's files, is somebody. In every other one, a process is somebody that stands in the session's worktree or
   its home. What nido runs in is known by the mark on the process the runtime's exec started, which
   has no parent there, and only until the deadline nido gave it. What that process starts is
   nido's as long as it descends from it, and never by the variable it inherits: a program such an
   exec leaves running is somebody once it has ended, or outlasted its deadline. The answer
   :vacant is given only once every one of them has been read whole or has ended, which holds nobody:
   one that runs and did not answer, or a process whose directory was refused, makes it :unknown.

   HIDES the listing, the script and its lines, and which processes are nido's own."
  (:require [cheshire.core :as json]
            [clojure.string :as str]
            [nido.platform.enclosure.container :as container]))

(def ^:private call-ms
  "The deadline of one runtime command of a reading."
  20000)

(def ^:private nidos-roles
  "The roles whose container runs nido alone: what its first process started is nobody. The cli's is
   none of them, since a person's shell may be started by what serves it."
  #{"core" "intake" "dashboard" "upgrade"})

;; ── one container, read inside it ───────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :string] :string]}
  script
  "The shell that says who runs in the container it is run in, read from `proc` (its /proc): `S` its
   own pid; for each process `P` its pid, its parent's, whether it is a session's supervisor
   (`supervise.sh`, started by the container's first process, or the image's own init that was started
   there to run it), whether it is a shell, whether it is
   what nido itself ran into the container (`container/own-exec`) and still within its deadline, and its
   directory, ? where that was refused; `N` the local port, in hex, of each established TCP connection; `E` for anything there it
   could not read, what the runtime is only now running in among them, which does not show yet whose
   it is; and END once it is through. A process that ended meanwhile, or has ended and is only not
   yet reaped, is left out. Pure."
  [proc]
  (str "R='" proc "'\n"
       "echo \"S $$\"\n"
       "up=; { read -r up rest < \"$R/uptime\"; } 2>/dev/null; up=${up%%.*}\n"
       "for d in \"$R\"/[0-9]*; do\n"
       "  p=${d##*/}; st=; pp=; shl=0; own=0\n"
       "  { while read -r k v r; do case \"$k\" in Name:) case \"$v\" in sh|dash|bash|zsh|fish) shl=1 ;; runc:*) st=new; break ;; esac ;; State:) st=$v ;; PPid:) pp=$v ;; esac; done < \"$d/status\"; } 2>/dev/null\n"
       "  case \"$st\" in Z|X) continue ;; new) echo E; continue ;; esac\n"
       "  if [ -z \"$pp\" ]; then [ -d \"$d\" ] && echo E; continue; fi\n"
       "  sup=0\n"
       ;; the mark's seconds against the process's age: its start, the 22nd field of its stat, is in
       ;; hundredths of a second since boot
       "  if [ \"$pp\" = 0 ] && [ \"$p\" != 1 ] && [ -n \"$up\" ]; then\n"
       "    m=$({ tr '\\000' '\\n' < \"$d/environ\" | while IFS= read -r e; do case \"$e\" in (" container/own-mark "=*) echo \"${e#*=}\"; break ;; esac; done; } 2>/dev/null)\n"
       "    s=$(cat \"$d/stat\" 2>/dev/null); set -- ${s##*) }\n"
       "    case \"$m\" in ''|*[!0-9]*) ;; *) [ -n \"${20}\" ] && [ $((up - ${20} / 100)) -lt \"$m\" ] && own=1 ;; esac\n"
       "  fi\n"
       "  if [ \"$pp\" = 1 ]; then case \"$(tr '\\000' ' ' < \"$d/cmdline\" 2>/dev/null)\" in 'sh '*'/supervise.sh '|'/usr/bin/tini -s -- '*'/supervise.sh ') sup=1 ;; esac; fi\n"
       "  cwd=$(readlink \"$d/cwd\" 2>/dev/null)\n"
       "  if [ -z \"$cwd\" ]; then [ -d \"$d\" ] || continue; cwd='?'; fi\n"
       "  echo \"P $p $pp $sup $shl $own $cwd\"\n"
       "done\n"
       "for f in tcp tcp6; do\n"
       "  if [ ! -e \"$R/net/$f\" ]; then [ \"$f\" = tcp ] && echo E; continue; fi\n"
       "  { while read -r sl loc rem state rest; do [ \"$state\" = 01 ] && echo \"N ${loc##*:}\"; :; done < \"$R/net/$f\"; } 2>/dev/null || echo E\n"
       "done\n"
       "echo END\n"))

(defn ^{:malli/schema [:=> [:cat [:maybe :string]]
                       [:maybe [:map [:self :int] [:processes [:map-of :int :map]] [:ports [:set :int]]]]]}
  read-script
  "What `script` printed, as {:self pid :processes {pid {:parent :supervisor? :shell? :own? :dir}} :ports #{int}},
   :dir nil where it was refused; nil unless it is whole — it ends in END and every line of it is
   one the script writes, none of them E. Pure."
  [out]
  (let [lines  (str/split-lines (str out))
        parsed (map (fn [l]
                      (or (when-let [[_ p] (re-matches #"S (\d+)" l)] [:self (parse-long p)])
                          (when-let [[_ p pp sup shl own dir] (re-matches #"P (\d+) (\d+) ([01]) ([01]) ([01]) (\?|/.*)" l)]
                            [:process (parse-long p) {:parent (parse-long pp) :supervisor? (= "1" sup) :shell? (= "1" shl) :own? (= "1" own)
                                                      :dir (when (not= "?" dir) (str/replace dir #" \(deleted\)$" ""))}])
                          (when-let [[_ h] (re-matches #"N ([0-9A-Fa-f]{1,4})" l)] [:port (Integer/parseInt h 16)])))
                    (butlast lines))
        of     (fn [k] (filter #(= k (first %)) parsed))]
    (when (and (= "END" (last lines)) (every? some? parsed) (= 1 (count (of :self))))
      {:self      (second (first (of :self)))
       :processes (into {} (map (fn [[_ p m]] [p m])) (of :process))
       :ports     (into #{} (map second) (of :port))})))

(defn- from?
  "Whether process `pid` of `processes` is one `root?` holds for ([pid process]), or descends from one."
  [processes root? pid]
  (loop [p pid seen #{}]
    (let [m (get processes p)]
      (cond (or (nil? m) (seen p)) false
            (root? p m) true
            :else (recur (:parent m) (conj seen p))))))

(defn- within?
  "Whether directory `dir` is `root` or below it. A sibling whose name `root`'s begins is not."
  [root dir]
  (or (= dir root) (str/starts-with? dir (str root "/"))))

(defn ^{:malli/schema [:=> [:cat :map :map :map] [:maybe [:map [:seen :keyword] [:why :string]]]]}
  somebody
  "Who `reading` (`read-script`'s) of container `c` ({:name :role :dir}) shows in the session of `q`
   ({:worktree :home :nrepl-ports}): {:seen :occupied :why}, {:seen :unknown :why} where what it
   shows does not tell, or nil for nobody. :why names the kind of thing it is and its container, so
   a person can act on it, and never what it runs. Pure."
  [{:keys [worktree home nrepl-ports]} {:keys [name role dir]} {:keys [self processes ports]}]
  (let [here?  (and (= "session" role) (= worktree dir))
        ours?  (fn [pid m] (or (= pid self)
                               (:own? m)
                               (and (= "session" role) (:supervisor? m))
                               (and (contains? nidos-roles role) (= 1 pid))))
        others (remove (fn [[pid _]] (or (from? processes ours? pid)
                                         ;; the container's init, which only reaps
                                         (and (= "session" role) (= 1 pid))))
                       processes)
        in?    (fn [d] (or (within? worktree d) (and home (within? home d))))
        kind   (fn [ps] (cond (= "chat" role)    "a chat's agent"
                              ;; what runs a Job gives its container no role
                              (str/blank? role)  "another Job"
                              (some :shell? ps)  "a shell"
                              :else              "a program nido did not start there, such as an editor or an agent,"))
        inside (filter #(some-> (:dir %) in?) (map second others))]
    (cond
      (and here? (seq others))
      {:seen :occupied :why (str (kind (map second others)) " is open in the session's container " name)}
      (seq inside)
      {:seen :occupied :why (str (kind inside) " works in the session's files from " name)}
      (and here? (some ports nrepl-ports))
      {:seen :occupied :why (str "an nREPL client is connected to " name)}
      (and here? (nil? nrepl-ports))
      {:seen :unknown :why (str "where the nREPL of " name " listens is not recorded")}
      (some (fn [[_ m]] (nil? (:dir m))) others)
      {:seen :unknown :why (str "where a process in " name " stands could not be read")})))

;; ── the clutch's containers ─────────────────────────────────────────────────

(defn- running
  "The running containers of clutch `clutch`, as [{:id :name :role :dir :mounts}], or nil where the
   runtime did not say of each: one that ended between the two readings makes it nil."
  [call cli clutch]
  (let [ls  (call [cli "ps" "-q" "--no-trunc" "--filter" (str "label=nido.clutch=" clutch)] {:timeout-ms call-ms})
        ids (when (= 0 (:exit ls)) (remove str/blank? (map str/trim (str/split-lines (str (:out ls))))))
        r   (when (seq ids)
              (call (into [cli "inspect" "--type" "container" "-f"
                           (str "{\"id\":{{json .Id}},\"name\":{{json .Name}},\"dir\":{{json .Config.WorkingDir}},"
                                "\"labels\":{{json .Config.Labels}},\"mounts\":{{json .Mounts}}}")]
                          ids)
                    {:timeout-ms call-ms}))
        cs  (when (= 0 (:exit r))
              (keep #(try (json/parse-string %) (catch Exception _ nil))
                    (remove str/blank? (str/split-lines (str (:out r))))))]
    (when (and (seq ids) (= (set ids) (set (map #(get % "id") cs))))
      (for [c cs]
        {:id     (get c "id")
         :name   (str/replace (str (get c "name")) #"^/" "")
         :role   (get-in c ["labels" "nido.role"])
         :dir    (get c "dir")
         :mounts (keep #(get % "Destination") (get c "mounts"))}))))

(def ^:private listings
  "How often the running containers are listed for one answer, where one ended as it was made."
  3)

(defn- ended?
  "Whether the runtime says container `id` runs no longer, or holds none: whoever was in it is gone.
   False where it does not say. A gate's refusal is no such word: it answers a container that is gone
   as the runtime does, and refuses one it could not read."
  [call cli id]
  (let [r (call [cli "inspect" "--type" "container" "-f" "{{.State.Running}}" id] {:timeout-ms call-ms})]
    (if (= 0 (:exit r))
      (= "false" (str/trim (str (:out r))))
      (boolean (re-find #"(?i)no such container|no such object" (str (:err r)))))))

(def ^:private readings
  "How often one container is read for one answer, while what it says is not whole."
  3)

(def ^:private reading-pause-ms
  "How long before a container is read again: longer than the runtime takes to start an exec."
  300)

(defn- container-says
  "`somebody`'s answer for container `c`, read through `call`, again up to `readings` times where it
   runs and what it said was not whole; one that did not answer in time is not asked again. A chat's that works in the session's
   worktree is somebody without a reading: its relay ends within a minute of having neither a client
   nor a turn (`nido.platform.chat-relay`), so one that runs has either."
  [call cli {:keys [worktree] :as q} {:keys [id name role dir] :as c}]
  (if (and (= "chat" role) (= worktree dir))
    {:seen :occupied :why (str "a chat is open in the session, in " name)}
    (loop [left (dec readings)]
      ;; in / and not in the container's own directory, which is the session's worktree
      (let [r (call (container/own-exec :asks cli id ["sh" "-c" (script "/proc")] {:dir "/" :timeout-ms call-ms})
                    {:timeout-ms call-ms})]
        (if-let [reading (when (= 0 (:exit r)) (read-script (:out r)))]
          (somebody q c reading)
          (cond
            (ended? call cli id) nil
            (or (:timed-out r) (zero? left))
            {:seen :unknown :why (str "who runs in " name " could not be read")}
            :else (do (Thread/sleep (long reading-pause-ms)) (recur (dec left)))))))))

(defn ^{:malli/schema [:=> [:cat fn? :map :map]
                       [:map {:closed true} [:seen [:enum :vacant :occupied :unknown]] [:why {:optional true} :string]]]}
  occupancy
  "Whether anybody but nido's own is in the session at `q` ({:worktree :home :nrepl-ports}), through
   the bounded call `call`: {:seen :vacant}, or :occupied or :unknown and :why. `:nrepl-ports` are
   the ports its nREPL listens on in its container, [] where it declares none, nil where that is not
   recorded. `at` is {:cli :clutch :asker}, `:asker` the name of the container that asks, which is
   left out. Occupied wins over unknown. Every running container of the clutch that mounts the
   worktree or the home is read; a listing without the clutch's own core is none."
  [call {:keys [cli clutch asker]} {:keys [worktree home] :as q}]
  (let [path?  #(and (string? %) (re-matches #"/[^\n\r\x00]*[^/\n\r\x00]" %))
        unsure (fn [why] {:seen :unknown :why why})]
    (if-not (and (path? worktree) (or (nil? home) (path? home)))
      (unsure "the request names no worktree")
      (let [cs     (some identity (repeatedly listings #(running call cli clutch)))
            holds? (fn [{:keys [mounts]}] (some (fn [m] (some #(within? m %) (remove nil? [worktree home]))) mounts))]
        (cond
          (nil? cs) (unsure "the runtime did not say which containers run")
          (not-any? #(= "core" (:role %)) cs) (unsure "the runtime's listing does not hold the clutch's core")
          :else
          (let [said (doall (pmap #(container-says call cli q %) (filter holds? (remove #(= asker (:name %)) cs))))]
            (or (some #(when (= :occupied (:seen %)) %) said)
                (some #(when (= :unknown (:seen %)) %) said)
                {:seen :vacant})))))))
