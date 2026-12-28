;; Opens a Job through the core, as a verb does (`nido.boot.jobs/command-runner`), from a process
;; in nido's runtime, and prints what it answered. Run by verify.sh:
;;   bb --config /opt/nido/src/bb.edn dev/runtime/probe.clj status          a Job calling the core back
;;   bb --config /opt/nido/src/bb.edn dev/runtime/probe.clj sleep <s> <tag> a Job sleeping s seconds
;;   bb --config /opt/nido/src/bb.edn dev/runtime/probe.clj check <tag>     how the core recorded it
;;   bb --config /opt/nido/src/bb.edn dev/runtime/probe.clj list            what a Job holds of the list
;;                                                    NIDO_INPUT_PATHS this process inherited, and
;;                                                    whether this process asked the core for it
;;   bb --config /opt/nido/src/bb.edn dev/runtime/probe.clj heap            a capped Job's JVM heap, and
;;                                                    what its JVM wrote to stderr
;;   bb --config /opt/nido/src/bb.edn dev/runtime/probe.clj design <dir>    a turn-like Job running
;;                                                    bb nido:design:check in <dir>, which opens
;;                                                    its fukan reading as a Job of its own
;;   bb --config /opt/nido/src/bb.edn dev/runtime/probe.clj reach <dir> <sh> a unit-turn-like Job
;;                                                    working in <dir> (a session's worktree), so
;;                                                    in its session's image, running <sh>
;;   … probe.clj reach-for <dir> <secs> <sh>          reach, with a deadline of <secs>
;;   … probe.clj carried-cwds                         the directories the core's Jobs name for
;;                                                    their Attempts
;;   … probe.clj job <stream> <job>                   how the core holds Job <job> of <stream>
;;   … probe.clj revivable <project>                  the casualties of <project> a revive would
;;                                                    offer once their worktree is there
(require 'nido.platform.launch '[clojure.edn :as edn])
;; the launcher's ports, as a verb's composition root binds them (main 07a111af moved them to
;; nido.boot.launcher)
((requiring-resolve 'nido.boot.launcher/bind!))

(defn- started-file [tag] (str (System/getenv "NIDO_HOME") "/probe-" tag ".edn"))

(defn- run [argv timeout-ms tag & [dir env]]
  (let [run ((requiring-resolve 'nido.boot.jobs/command-runner) :fukan-check)
        t0  (System/currentTimeMillis)
        r   (run argv {:dir (or dir "/opt/nido/src") :timeout-ms timeout-ms :env env
                       :on-start (fn [st] (when tag (spit (started-file tag) (pr-str (select-keys st [:job :attempt :enclosure])))))})]
    (prn (assoc r :elapsed-s (quot (- (System/currentTimeMillis) t0) 1000)))))

(let [[mode a b] *command-line-args*]
  (case mode
    "status" (run ["sh" "-c" (str "echo job-host: $(hostname); test -f /.dockerenv && echo in-a-container;"
                                  "bb --config /opt/nido/src/bb.edn nido:core:status 2>&1 | grep -v launcher")]
                  600000 nil)
    "design" (run ["sh" "-c" (str "echo job-host: $(hostname); cd " a " && "
                                  "bb --config /opt/nido/src/bb.edn nido:design:check > /tmp/dc.out 2>&1; e=$?;"
                                  "grep -v 'nido launcher' /tmp/dc.out; echo design-check-exit=$e")]
                  (* 45 60 1000) b)
    "list"   (do (println (str "asked-the-core=" ((requiring-resolve 'nido.platform.enclosure.container/delegated?))))
                 (run ["sh" "-c" "echo \"held=[$NIDO_INPUT_PATHS]\""] 600000 nil nil
                      {"NIDO_INPUT_PATHS" (System/getenv "NIDO_INPUT_PATHS")}))
    "reach"  (run ["sh" "-c" (str "echo job-host: $(hostname); " b)] 600000 nil a)
    ;; reach-for <dir> <secs> <sh>: reach, for a run longer than reach's ten minutes
    "reach-for" (let [[_ _ secs sh] *command-line-args*]
                  (run ["sh" "-c" (str "echo job-host: $(hostname); " sh)] (* 1000 (parse-long secs)) nil a))
    ;; carried-cwds: the directory every Job the core holds names for its Attempts — the one the
    ;; core starts a retried Attempt of it in. A client Job's opener starts its own and names none.
    "carried-cwds" (let [sts (:states ((requiring-resolve 'nido.core.client/states) ""))
                         moves (edn/read-string (slurp (str (System/getenv "NIDO_HOME") "/core/relocated.edn")))
                         under (fn [p d] (or (= p d) (.startsWith ^String p (str d "/"))))
                         cwds (distinct (for [[_ st] sts [_ t] (:jobs st) :let [c (get-in t [:spec :cwd])] :when c] c))]
                     ;; :unmoved — under a directory the import moved, yet read as the old one;
                     ;; :outside — under no directory of the clutch's projects, so no move names it
                     (prn {:jobs (count cwds)
                           :relocated (count (filter (fn [c] (some #(under c %) (vals moves))) cwds))
                           :unmoved (vec (sort (filter (fn [c] (some #(under c %) (keys moves))) cwds)))
                           :outside (vec (sort (remove (fn [c] (some #(under c %) (concat (keys moves) (vals moves)))) cwds)))}))
    ;; job <stream> <job>: its status, how it ended, and the report its command printed
    "job"    (let [t (get-in ((requiring-resolve 'nido.core.client/state) a) [:state :jobs b])]
               (prn {:status (:status t) :detail (:detail t) :output (:output t)
                     :attempts (count (get-in t [:machine :attempts])) :cwd (get-in t [:spec :cwd])}))
    ;; revivable <project>: of the casualty records' sessions of <project>, those on an open
    ;; workstream holding a session a person works in — what `nido session:revive` offers once the
    ;; session's worktree exists (it offers none whose worktree is gone)
    "revivable" (let [p (keyword a)
                      cws (some #(when (= "cws" (str (key %))) (val %))
                                (do (require 'nido.coordinator.work) (ns-aliases 'nido.coordinator.work)))
                      read-ws (ns-resolve cws 'read-ws) closure (ns-resolve cws 'closure)
                      person-session (ns-resolve 'nido.coordinator.work 'person-session)]
                  (doseq [f (babashka.fs/glob (str (System/getenv "NIDO_HOME") "/casualties") "*.edn")
                          {:keys [entry]} (:casualties (edn/read-string (slurp (str f))))
                          :when (= (name p) (:project-name entry))
                          :let [rk (:runtime-key entry)
                                w (try (read-ws p rk) (catch Exception _ nil))
                                s (when (and w (not (closure w)))
                                    (try (person-session p rk (:session-name entry))
                                         (catch Exception _ nil)))]
                          :when s]
                    (println (:name s) (:session-name entry) (:project-dir entry))))
    "heap"   (run ["sh" "-c" (str "cd /opt/nido/src && echo JAVA_OPTS=$JAVA_OPTS; "
                                  ;; a clutch's first Clojure CLI fetches its jars onto the cache volume,
                                  ;; naming each on stderr: done first, so what is counted is the JVM's own
                                  "clojure -P >/dev/null 2>&1; "
                                  "echo heap-mb=$(clojure -M -e '(print (quot (.maxMemory (Runtime/getRuntime)) 1048576))' 2>/tmp/heap.err); "
                                  "echo stderr-bytes=$(wc -c < /tmp/heap.err); head -5 /tmp/heap.err; "
                                  "echo cap-mb=$(( $(cat /sys/fs/cgroup/memory.max) / 1048576 ))")]
                  600000 nil)
    "sleep"  (run ["sh" "-c" (str "sleep " a "; echo slept-through " a)] (* 1000 (+ 600 (parse-long a))) b)
    "check"  (let [{:keys [job attempt enclosure]} (edn/read-string (slurp (started-file a)))
                   [stream jid] (let [i (.lastIndexOf ^String job "/")] [(subs job 0 i) (subs job (inc i))])
                   st ((requiring-resolve 'nido.core.client/state) stream)
                   t  (get-in st [:state :jobs jid])]
               (prn {:job jid :attempt attempt :enclosure enclosure :status (:status t)
                     :detail (:detail t) :last-attempt (last (get-in t [:machine :attempts]))}))))
(shutdown-agents)
(System/exit 0)
