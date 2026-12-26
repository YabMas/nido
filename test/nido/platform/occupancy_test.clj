(ns nido.platform.occupancy-test
  "Who is in a session, read by the script itself: a shell runs it over a /proc of the test's own for
   each container; only the runtime's client is played."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.platform.enclosure.container :as container]
            [nido.platform.occupancy :as sut]
            [nido.platform.runtime :as runtime]))

(def ^:private wt "/nido/code/nido-worktrees/feat")
(def ^:private home "/nido/machine/homes/m/sessions/nido/feat")
(def ^:private mounts ["/nido/code" "/nido/machine"])

(defn- proc!
  "A /proc at `dir` holding `ps` {pid [parent dir & [cmdline state env age]]}, `dir` nil for one refused, and
   established connections on `ports`; `env` is a process's environment and `age` the seconds it has
   run, 5 where none is given."
  [dir ps ports]
  (fs/create-dirs (fs/path dir "net"))
  (spit (str (fs/path dir "net" "tcp"))
        (str "  sl  local_address rem_address   st tx_queue\n"
             "   0: 00000000:1ED0 00000000:0000 0A 0\n"
             (apply str (for [port ports] (format "   1: 0200A8C0:%04X 0300A8C0:D431 01 0\n" port)))))
  (spit (str (fs/path dir "uptime")) "100000.25 1.00\n")
  (doseq [[pid [parent cwd cmd state env age]] ps :let [d (fs/path dir (str pid))]]
    (fs/create-dirs d)
    (spit (str (fs/path d "status")) (str "Name:\t" (or (first cmd) "x y") "\nState:\t" (or state "S") " (sleeping)\nPPid:\t" parent "\n"))
    (spit (str (fs/path d "cmdline")) (str/join (map #(str % "\u0000") (or cmd ["x"]))))
    (spit (str (fs/path d "stat"))
          (str pid " (a) b) S " parent " " (str/join " " (repeat 17 0)) " " (* 100 (- 100000 (or age 5))) " 0 0\n"))
    (when env (spit (str (fs/path d "environ")) (str/join (map #(str % "\u0000") env))))
    (when cwd (fs/create-sym-link (fs/path d "cwd") cwd))))

(def ^:private supervisor ["sh" "/s/supervise.sh"])

(def ^:private entrypoint
  "What the runtime's image starts before the command it is given: the Dockerfile's last ENTRYPOINT."
  (json/parse-string (last (map second (re-seq #"(?m)^ENTRYPOINT (\[.*\])$" (slurp "resources/runtime/Dockerfile"))))))

(def ^:private supervised
  "A session's container with its services alone, as the runtime starts one: its init, the image's own
   beneath it (the Dockerfile's ENTRYPOINT), the supervisor, a service's loop and the REPL it runs, a
   child of the REPL's that stands elsewhere, and one a service left, which the image's init took over."
  {1 [0 wt (concat ["/sbin/docker-init" "--"] entrypoint supervisor)]
   6 [1 wt (concat entrypoint supervisor)]
   7 [6 wt supervisor] 11 [6 wt ["sleep" "3600"]] 8 [7 wt] 9 [8 wt ["java"]] 10 [9 "/tmp"]})

(defn- c [name role dir ps & {:as more}]
  (merge {:name name :role role :dir dir :ps ps :mounts mounts} more))

(def ^:private core-c (c "nido-m-core" "core" "/" {1 [0 "/"] 5 [1 "/opt"] 6 [5 wt]}))
(def ^:private session-c (c "nido-m-nido-feat" "session" wt supervised))

(defn- runtime-of
  "The bounded call of a runtime whose running containers are `cs`; `:exec` of one plays its answer."
  [root cs]
  (let [by-id (into {} (map-indexed (fn [i m] [(str "id" i) m])) cs)]
    (doseq [[id {:keys [ps ports]}] by-id] (proc! (str (fs/path root id)) ps ports))
    (fn [[_ verb & args] opts]
      (assert (:timeout-ms opts) "every runtime command is bounded")
      (case verb
        "ps" {:exit 0 :out (str/join "\n" (keys by-id))}
        "inspect" (if (= "{{.State.Running}}" (nth args 3))
                    (or (:standing (by-id (last args))) {:exit 0 :out (str (not (:ended? (by-id (last args)))) "\n")})
                    {:exit 0 :out (str/join "\n" (for [id (drop 4 args) :let [m (by-id id)]]
                                                 (json/generate-string
                                                  {:id id :name (str "/" (:name m)) :dir (:dir m)
                                                   :labels {"nido.role" (:role m)}
                                                   :mounts (map (fn [d] {:Destination d}) (:mounts m))})))})
        "exec" (let [[id _ _ script] (take-last 4 args) m (by-id id) answer (:exec m)]
                 (or (if (fn? answer) (answer) answer)
                     (select-keys (p/shell {:out :string :err :string :continue true} "sh" "-c"
                                           (str/replace script "/proc" (str (fs/path root id))))
                                  [:exit :out :err])))))))

(defn- seen
  "The answer over `cs`, the clutch's core beside them, asked with `:q` and `:asker` where given."
  [cs & {:keys [q asker core?] :or {core? true}}]
  (let [root (str (fs/create-temp-dir {:prefix "occupancy"}))]
    (try (sut/occupancy (runtime-of root (cond->> cs core? (cons core-c))) {:cli "docker" :clutch "m" :asker asker}
                        (merge {:worktree wt :home home :nrepl-ports [7888]} q))
         (finally (fs/delete-tree root)))))

(defn- with-ps [m ps] (update m :ps merge ps))

(defn- mark
  "The entry nido's own exec with a deadline of `s` seconds carries, as `own-exec` writes it."
  [s]
  (let [argv (container/own-exec :asks "docker" "c" ["sh"] {:timeout-ms (* 1000 s)})]
    (nth argv (inc (.indexOf ^java.util.List argv "-e")))))

(defn- marked [s] ["A=1" (mark s) "B=2"])

(deftest nidos-own-are-nobody
  (is (= {:seen :vacant} (seen [])) "a session that is down, its worktree still there")
  (is (= {:seen :vacant} (seen [session-c])) "the session's services, and the core at work in the worktree")
  (is (= {:seen :vacant} (seen [session-c (c "nido-ctr-1" "" wt {1 [0 wt] 7 [1 wt]})] :asker "nido-ctr-1"))
      "the step that asks")
  (is (= {:seen :vacant} (seen [(with-ps session-c {40 [0 "/" ["sh"] "S" (marked 20)]})]))
      "another reading of the same container")
  (is (= {:seen :vacant} (seen [(with-ps session-c {40 [0 wt ["sh"] "S" (marked 60)] 41 [40 wt ["cat"]] 42 [41 "/tmp" ["bash"]]})]))
      "a health check in the middle of its work, and what that runs")
  (is (= {:seen :vacant} (seen [session-c (c "nido-ctr-2" "" wt {} :exec {:exit 1 :err "container is not running"} :ended? true)]))
      "a container that ended while it was read")
  (is (= {:seen :vacant} (seen [session-c (c "nido-m-pg" "service" "/" {} :mounts ["/var/lib/postgresql"] :exec {:exit 126})]))
      "a container that does not hold the session's files is not asked"))

(deftest the-images-own-init-is-known-by-the-dockerfiles-entrypoint
  ;; the script holds the entrypoint as text: the two change together, or no session is ever vacant
  (is (some? entrypoint) "the Dockerfile names it as a list")
  (is (str/includes? (sut/script "/proc") (str "'" (str/join " " (take-while #(not= "/usr/local/bin/nido-home" %) entrypoint)) " '*'/supervise.sh '")))
  (is (= {:seen :vacant} (seen [(with-ps session-c {})])) "a session with its services alone"))

(deftest whoever-works-in-the-session-is-seen
  (doseq [[what cs] {"a shell run into the session's container, wherever it stands"
                     [(with-ps session-c {40 [0 "/tmp" ["bash"]]})]
                     "a remote editor's server that outlived what started it"
                     [(with-ps session-c {41 [1 "/nido/user" ["node" "server.js"]]})]
                     "what a person's shell left running, which the first process took over"
                     [(with-ps session-c {41 [1 wt ["sleep" "3600"]]})]
                     "a shell of a person's beneath an init of their own"
                     [(with-ps session-c {41 [1 wt ["/usr/bin/tini" "-s" "--" "bash"]] 42 [41 wt ["bash"]]})]
                     "what a terminal there runs"
                     [(with-ps session-c {42 [0 wt ["bash"]] 43 [42 wt ["vi"]]})]
                     "a chat of the session"
                     [session-c (c "nido-m-chat-1" "chat" wt {})]
                     "the operator's chat, at work in the worktree"
                     [session-c (c "nido-m-chat-2" "chat" "/nido/operator" {1 [0 "/nido/operator"] 9 [1 (str wt "/src")]})]
                     "another Job in the worktree"
                     [session-c (c "nido-ctr-2" "" wt {1 [0 wt] 7 [1 wt]})]
                     "a shell of the cli's in the worktree"
                     [session-c (c "nido-m-cli" "cli" "/" {1 [0 "/"] 30 [0 (str wt "/src") ["zsh"]]})]
                     "a shell of the cli's in the session home"
                     [session-c (c "nido-m-cli" "cli" "/" {1 [0 "/"] 30 [1 home ["zsh"]]})]
                     "a shell run into the core's container"
                     [session-c (c "nido-m-intake" "intake" "/" {1 [0 "/"] 30 [0 wt ["sh"]]})]
                     "a person's shell beside a second reading and a health check"
                     [(with-ps session-c {40 [0 "/" ["sh"] "S" (marked 20)] 41 [0 wt ["sh"] "S" (marked 60)] 45 [0 "/" ["sh"]]})]
                     "a shell whose variables only look like the mark"
                     [(with-ps session-c {40 [0 wt ["bash"] "S" [(str "X" (mark 60)) (str "A=1 " (mark 60) " B") (str container/own-mark "=x")]]})]
                     "a program such an exec left running, the mark inherited"
                     [(with-ps session-c {41 [1 wt ["node"] "S" (marked 1800)]})]
                     "a setup step at work, which nido runs unmarked"
                     [(with-ps session-c {40 [0 wt ["sh"] "S" ["A=1"]] 41 [40 wt ["npm"]]})]
                     "what a person's shell runs, whatever variable it was given"
                     [(with-ps session-c {40 [0 wt ["bash"]] 41 [40 wt ["vi"] "S" (marked 1800)]})]
                     "an exec of nido's past the deadline it gave it"
                     [(with-ps session-c {40 [0 wt ["node"] "S" (marked 1800) 1801]})]
                     "a connection to its nREPL"
                     [(assoc session-c :ports [7888])]
                     "a shell in the session of another, standing here"
                     [(c "nido-m-nido-b" "session" (str wt "-b") {1 [0 "/"] 7 [1 "/" ["sh" "/s/supervise.sh"]] 30 [0 wt]})]}]
    (testing what
      (let [a (seen cs)]
        (is (= :occupied (:seen a)) (pr-str a))
        (is (not (re-find #"server\.js|x y" (:why a))) "never what it runs"))))
  (testing "the answer says what kind of thing it is, and where"
    (doseq [[kind cs] {"a shell is open in the session's container nido-m-nido-feat" [(with-ps session-c {40 [0 "/tmp" ["bash"]]})]
                       "such as an editor or an agent, is open"   [(with-ps session-c {41 [1 "/nido/user" ["node" "server.js"]]})]
                       "an nREPL client is connected to nido-m-nido-feat" [(assoc session-c :ports [7888])]
                       "a chat is open in the session, in nido-m-chat-1"  [session-c (c "nido-m-chat-1" "chat" wt {})]
                       "another Job works in the session's files from nido-ctr-2" [session-c (c "nido-ctr-2" "" wt {1 [0 wt ["sh"]]})]
                       "a shell works in the session's files from nido-m-cli" [session-c (c "nido-m-cli" "cli" "/" {30 [0 wt ["zsh"]]})]}]
      (is (str/includes? (:why (seen cs)) kind)))))

(deftest who-is-elsewhere-is-not-here
  (is (= {:seen :vacant}
         (seen [session-c
                (assoc session-c :name "nido-m-nido-feat-b" :dir (str wt "-b") :ports [7888]
                       :ps {1 [0 (str wt "-b")] 30 [0 (str wt "-b/src")] 31 [0 (str home "-b")]})
                (c "nido-m-chat-3" "chat" (str wt "-b") {1 [0 (str wt "-b")]})]))
      "a sibling whose name begins the same, with a person, a chat and a connection of its own")
  (is (= {:seen :vacant} (seen [(assoc session-c :ports [3000])])) "a connection to its app is a page, not a person at work")
  (is (= {:seen :vacant} (seen [(with-ps session-c {50 [0 nil ["bash"] "Z"]})])) "one that has ended and is not reaped yet"))

(deftest what-could-not-be-read-is-never-vacant
  (doseq [[what [cs & opts]]
          {"a container that runs and refused the reading" [[(assoc session-c :exec {:exit 1 :err "container id1 is not running"})]]
           "one the gate could not read, whose refusal is no word that it is gone"
           [[(assoc session-c :exec {:exit 1} :standing {:exit 1 :err "container id1 is not one the gate acts on"})]]
           "one cut off part-way"                     [[(assoc session-c :exec {:exit 137 :out "S 40\nP 1 0 0 0 0 /\n"})]]
           "one whose answer stops short, and says it is well" [[(assoc session-c :exec {:exit 0 :out "S 40\nP 1 0 0 0 0 /\n"})]]
           "one that does not answer in time"         [[(assoc session-c :exec {:timed-out true})]]
           "one the runtime is still running something into" [[(with-ps session-c {40 [0 "/" ["runc:[2:INIT]"]]})]]
           "a line the script does not write"         [[(assoc session-c :exec {:exit 0 :out "S 40\nhello\nEND\n"})]]
           "a process whose directory is refused"     [[session-c (c "nido-ctr-2" "" "/" {1 [0 "/"] 7 [1 nil]})]]
           "a session whose nREPL is not recorded"    [[session-c] :q {:nrepl-ports nil}]
           "a listing without the clutch's core"      [[session-c] :core? false]
           "a request that names no worktree"         [[session-c] :q {:worktree nil}]
           "a worktree that is not a path"            [[session-c] :q {:worktree "feat"}]}]
    (testing what
      (let [a (apply seen cs opts)] (is (= :unknown (:seen a)) (pr-str a)) (is (seq (:why a))))))
  (testing "the runtime's own silence"
    (doseq [call [(fn [_ _] {:exit 1 :err "Cannot connect"}) (fn [_ _] {:timed-out true}) (fn [_ _] {:exit 0 :out ""})
                  (fn [[_ verb] _] (if (= "ps" verb) {:exit 0 :out "a\nb"} {:exit 1 :out "{\"id\":\"a\"}" :err "No such container: b"}))]]
      (is (= :unknown (:seen (sut/occupancy call {:cli "docker" :clutch "m"} {:worktree wt :home home :nrepl-ports []}))))))
  (testing "somebody seen is somebody, whatever else could not be read"
    (is (= :occupied (:seen (seen [(assoc session-c :exec {:exit 1}) (c "nido-ctr-2" "" wt {7 [1 wt]})]))))))

(deftest what-is-only-now-run-in-is-read-again
  (let [starting {:exit 0 :out "S 40\nE\nEND\n"}
        asked    (atom 0)
        ask      (fn [answers & [ended?]]
                   (reset! asked 0)
                   (seen [(assoc session-c :ended? ended?
                                 :exec #(nth answers (dec (swap! asked inc)) (last answers)))]))]
    (testing "and what it turns out to be decides"
      (is (= {:seen :vacant} (ask [starting nil])))
      (is (= 2 @asked))
      (is (= :occupied (:seen (ask [starting {:exit 0 :out "S 40\nP 1 0 0 0 0 /\nP 41 0 0 1 0 /\nEND\n"}])))))
    (testing "a few times, then it is not known"
      (is (= :unknown (:seen (ask [starting]))))
      (is (= 3 @asked)))
    (testing "one that has ended by then is asked no more, and holds nobody"
      (is (= {:seen :vacant} (ask [starting] true)))
      (is (= 1 @asked)))
    (testing "nor one that did not answer in time"
      (is (= :unknown (:seen (ask [{:timed-out true}]))))
      (is (= 1 @asked)))))

(deftest the-reading-stands-outside-the-worktree-and-is-marked
  (let [argvs (atom [])
        root  (str (fs/create-temp-dir {:prefix "occupancy"}))
        call  (runtime-of root [core-c session-c])]
    (try
      (sut/occupancy (fn [argv opts] (swap! argvs conj argv) (call argv opts))
                     {:cli "docker" :clutch "m"} {:worktree wt :home home :nrepl-ports []})
      (let [execs (filter #(= "exec" (second %)) @argvs)]
        (is (seq execs))
        (doseq [argv execs]
          (is (some #{(mark 20)} argv))
          (is (= ["-w" "/"] (take 2 (drop-while #(not= "-w" %) argv))))))
      (finally (fs/delete-tree root)))))

(deftest an-exec-says-whether-it-asks-or-works
  (let [exec (fn [kind opts] (container/own-exec kind "docker" "c" ["sh"] opts))]
    (is (= ["docker" "exec" "-i" "-u" "1:1" "-w" "/w" "c" "sh"]
           (exec :works {:stdin? true :user "1:1" :dir "/w" :timeout-ms 1000}))
        "one that works is never marked, whatever its deadline")
    (is (= ["docker" "exec" "-e" "NIDO_OWN_EXEC=2" "c" "sh"] (exec :asks {:timeout-ms 1001})))
    (testing "refused: a kind left open, an ask with no deadline, one whose mark the probe could not read"
      (doseq [[kind opts] [[nil {:timeout-ms 1000}] [:asks {}] [:asks {:timeout-ms 1000 :user "0"}]]]
        (is (thrown? Exception (exec kind opts)) (pr-str kind opts))))))

(deftest every-exec-of-nidos-own-is-made-by-own-exec
  ;; "exec" as a word of an argv: these files use it for something else — codex's own verb, the
  ;; runtime API's object, a shell builtin
  (let [other? #{"admission.clj" "codex.clj" "sample.clj" "docker_gate.clj" "commit_gate.clj"}
        uses   (for [f (concat (fs/glob "src" "**.clj")) :when (not (other? (fs/file-name f)))
                     l (str/split-lines (slurp (str f))) :when (str/includes? l "\"exec\"")]
                 [(str (fs/file-name f)) (str/trim l)])]
    (is (= [["container.clj" "(-> (cond-> [cli \"exec\"]"]]
           uses)
        "a new exec goes through nido.platform.enclosure.container/own-exec, or a person's shell is told from it by nothing")))

(deftest a-listing-a-container-ended-in-is-made-again
  (let [root  (str (fs/create-temp-dir {:prefix "occupancy"}))
        call  (runtime-of root [core-c session-c])
        lists (atom 0)
        ask   (fn [bad]
                (reset! lists 0)
                (sut/occupancy (fn [[_ verb :as argv] opts]
                                 (if (and (= "ps" verb) (<= (swap! lists inc) bad))
                                   {:exit 0 :out "id0\nid1\ngone"}
                                   (if (and (= "inspect" verb) (some #{"gone"} argv)) {:exit 1 :err "No such container: gone"} (call argv opts))))
                               {:cli "docker" :clutch "m"} {:worktree wt :home home :nrepl-ports [7888]}))]
    (try
      (is (= {:seen :vacant} (ask 1)))
      (is (= :unknown (:seen (ask 99))) "a few times, then it says it does not know")
      (is (= 3 @lists))
      (finally (fs/delete-tree root)))))

(deftest the-core-answers-any-container-its-token-names
  (let [root (str (fs/create-temp-dir {:prefix "occupancy"}))
        call (runtime-of root [core-c session-c (c "nido-ctr-1" "" wt {7 [1 wt]})])
        ask  (fn [token] (runtime/answer call {:verb :occupancy :token token :arg {:worktree wt :home home :nrepl-ports [7888]}}
                                         {:privileged? false}))]
    (try
      (with-redefs [container/asker-of (fn [_ t] ({"step" "nido-ctr-1" "other" "nido-m-nido-feat"} t))]
        (is (= {:seen :vacant} (ask "step")) "the one that asks is nobody")
        (is (= :occupied (:seen (ask "other"))) "and only that one: the Job is somebody to another")
        (is (:refused (ask nil)) "a token-less asker is answered nothing"))
      (finally (fs/delete-tree root)))))
