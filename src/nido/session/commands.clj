(ns nido.session.commands
  "Project-declared commands: a keyword-addressable layer over shell invocations
   so nido can call project-specific tasks (dump DB, restore DB, etc.) without
   knowing their shell form. Commands are declared under :project-commands in
   a project's session.edn and resolved by keyword reference."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [nido.platform.config :as config]
   [nido.platform.core :as core]
   [nido.platform.io :as io]
   [nido.platform.launch :as launch]
   [nido.platform.lock :as lock]
   [nido.platform.process :as proc]
   [nido.session.context :as ctx]))

(defn ^{:malli/schema [:=> [:cat :map :any] [:maybe :any]]}
  resolve-command
  "Look up a command definition by ref in the commands map."
  [commands-map ref]
  (or (get commands-map ref)
      (throw (ex-info (str "Unknown project-command: " ref)
                      {:ref ref
                       :available (vec (keys commands-map))}))))

(defn ^{:malli/schema [:=> [:cat :any :map] [:maybe :int]]}
  memory-bytes
  "The most memory the containers of the command `cmd-def`, declared as `ref`, may use together, in
   bytes, or nil where it declares none. Throws where its `:memory` is no whole number of gibibytes
   or mebibytes, as \"8g\" or \"900m\"."
  [ref {:keys [memory]}]
  (when (some? memory)
    (let [[_ n unit] (re-matches #"0*([1-9]\d{0,8})([gGmM])" (str memory))]
      (when-not n
        (throw (ex-info (str "project-command " ref " declares :memory " (pr-str memory)
                             ", which is no size: write \"8g\" or \"900m\"")
                        {:ref ref :memory memory})))
      (* (parse-long n) (if (#{"g" "G"} unit) 1073741824 1048576)))))

(defn ^{:malli/schema [:=> [:cat] [:map-of :string [:vector :map]]]}
  jobs
  "The commands each project of this clutch has nido run as jobs with memory of their own — those
   declaring a `:memory` — by project, each `{:ref r :memory m :words [w …]}`, `:words` its `:cmd`
   as typed. A command of more than plain words — a quote, an expansion, an operator — is none. A project whose
   session.edn does not read has none."
  []
  (into {}
        (for [project (keys (config/read-projects))
              :let [f    (fs/path (core/nido-home) "projects" project "session.edn")
                    defs (try (when (fs/exists? f) (:project-commands (io/read-edn (str f))))
                              (catch Exception _ nil))
                    js   (vec (for [[ref {:keys [cmd memory]}] defs
                                    :when (and memory (string? cmd) (re-matches #"[\w./:=@%+,~ \t-]*\w[\w./:=@%+,~ \t-]*" cmd))]
                                {:ref ref :memory memory :words (str/split (str/trim cmd) #"[ \t]+")}))]
              :when (seq js)]
          [project js])))

(def ^:private probe-ms 30000)

(def ^:private command-ms
  "The deadline of a project-command whose definition names none: a dump, a restore or a CI run."
  14400000)

(defn- valid-java-home?
  "A JDK home is usable only if it actually contains bin/java."
  [home]
  (boolean (and home (seq home) (fs/exists? (fs/path home "bin" "java")))))

(defn ^{:malli/schema [:=> [:cat] [:maybe :string]]}
  resolve-java-home
  "Best-effort discovery of a JDK home for subprocesses that shell out to the
   Clojure CLI (e.g. brian's `bb ci`). Project commands run via `bash -lc`,
   and a login shell re-runs macOS' path_helper which reorders PATH so the
   Apple `/usr/bin/java` stub shadows a keg-only Homebrew JDK — leaving the
   Clojure launcher unable to find a runtime. Exporting JAVA_HOME sidesteps
   the PATH dance entirely (the `clojure` script prefers $JAVA_HOME/bin/java).

   Resolution order:
     1. $JAVA_HOME, if already set and valid (respect the caller's choice).
     2. `/usr/libexec/java_home` (works when a JDK is registered with macOS; skipped on a host
        without it, such as Linux).
     3. Canonicalize `which java` and walk up two levels — recovers keg-only
        Homebrew JDKs that the java_home stub can't see.
   Returns the home path string, or nil if no JDK can be found."
  []
  (let [env-home (System/getenv "JAVA_HOME")]
    (if (valid-java-home? env-home)
      env-home
      (or (when (fs/executable? "/usr/libexec/java_home")
            (let [{:keys [exit out]} (launch/sh! {:timeout-ms probe-ms} "/usr/libexec/java_home")]
            (when (zero? exit)
              (let [home (str/trim out)]
                (when (valid-java-home? home) home)))))
          (let [{:keys [exit out]} (launch/sh! {:timeout-ms probe-ms} "which" "java")]
            (when (zero? exit)
              ;; canonical path is <home>/bin/java → home is its grandparent
              (let [canonical (str (fs/canonicalize (str/trim out)))
                    home      (str (fs/parent (fs/parent canonical)))]
                (when (valid-java-home? home) home))))))))

(defn ^{:malli/schema [:=> [:cat :map :any :map [:? :any]] :any]}
  run-command!
  "Run a named project-command.

   commands-map: the project's :project-commands map.
   ref:          keyword reference into that map.
   context:      template substitution context.
   opts:         {:continue? bool — default false (throw on non-zero exit)
                  :out       :inherit|:string (default :inherit)
                  :err       :inherit|:string (default :inherit)
                  :args      words handed to the command after its own, each as it is given
                  :extra-env a map of variables, added to the command's environment, over its
                             own :env: what the caller hands the command, which it cannot hand
                             through its own environment because the shell's is built here
                  :runner    (fn [argv {:dir :env :timeout-ms :echo?}]) running the shell as
                             the Job of its JobType it is — a test suite's [jobs-by-type] —
                             answering a CallResult; absent, a bounded call runs it. A Job's
                             standard output alone is echoed as it runs, so an inherited :err is
                             written there, in order with the rest, and needs :out inherited too
                  :memory-reserved? true from the caller that has reserved the command's
                             :memory with the machine's gate, and holds it; without it, a
                             command declaring one is refused, never started}

   The command def looks like:
     {:cmd \"bb db:dump staging\"   ; shell command, may contain {{refs}}
      :cwd \"{{project.dir}}\"      ; optional, substituted against context
      :env {\"KEY\" \"{{val}}\"}    ; optional env overrides
      :lock \"brian-ci\"            ; optional machine-wide mutex name
      :lock-wait-ms 3600000        ; how long to queue for it (default: forever-ish)
      :timeout-ms 14400000         ; its deadline once started (default 4h)
      :memory \"8g\"                ; session commands only: the most its containers use together
      :checkout :committed         ; session commands only: see nido.session.run
      :keep [\"e2e-results\"]}       ; with :checkout, outputs copied back to the worktree

   :lock is what a project uses to say \"only one of these may run on this
   machine at a time\". nido is the only layer that knows a laptop hosts many
   sessions, so it is the only one that can enforce it; the command itself
   stays unaware. Waiting is the default rather than failing, because the
   caller is usually an agent mid-flow for which \"queued behind feat/x\" is a
   fine outcome and \"refused\" is not."
  ([commands-map ref context]
   (run-command! commands-map ref context {}))
  ([commands-map ref context opts]
   (let [{:keys [continue? out err extra-env runner args memory-reserved?]
          :or {continue? false out :inherit err :inherit}} opts
         cmd-def (resolve-command commands-map ref)
         resolved (ctx/substitute context cmd-def)
         {:keys [cmd cwd env lock lock-wait-ms timeout-ms]} resolved
         shell (if (seq args)
                 (into ["bash" "-lc" (str cmd " \"$@\"") "bash"] args)
                 ["bash" "-lc" cmd])]
     (when-not cmd
       (throw (ex-info "Command has no :cmd" {:ref ref :def cmd-def})))
     (when (and (some? (:memory cmd-def)) (not memory-reserved?))
       (throw (ex-info (str "project-command " ref " declares :memory " (pr-str (:memory cmd-def))
                            ", which nothing has reserved for it: only a command run in a session"
                            " waits for its memory, so run it with `nido run`, or take :memory out"
                            " of the one that is run here (a template's refresh step)")
                       {:reason :memory-unreserved :ref ref :memory (:memory cmd-def)})))
     (when (and runner (= :inherit err) (not= :inherit out))
       (throw (ex-info (str "project-command " ref " runs as a Job, which shows its error output only"
                            " beside its output: inherit both, or capture :err")
                       {:reason :err-unshown :ref ref})))
     (core/log-step (str "Running " ref
                         (when cwd (str " (cwd=" cwd ")"))
                         ": " (str/join " " (cons cmd args))))
     ;; Inject JAVA_HOME so subprocesses that shell out to the Clojure CLI find
     ;; a runtime even from a login shell whose PATH has been reordered (see
     ;; resolve-java-home). The command's own :env always wins.
     (let [java-home (when-not (get env "JAVA_HOME") (resolve-java-home))
           env       (merge (cond-> env java-home (assoc "JAVA_HOME" java-home)) extra-env)
           ;; Never :check?, so a failure surfaces as the throw below — which
           ;; names the command.
           ;; A cleared environment, not an added one — see proc/project-shell-env
           ;; for why the caller's BASH_ENV must not reach the command.
           shell-opts (cond-> {:timeout-ms (or timeout-ms command-ms)
                               :clear-env? true :env (proc/project-shell-env env)}
                        (= :inherit out) (assoc :out :inherit)
                        (= :inherit err) (assoc :err :inherit)
                        cwd (assoc :dir cwd))
           invoke (if runner
                    ;; As a Job: its environment is the shell's alone, every variable of this
                    ;; process's it does not name removed, as :clear-env? would.
                    #(let [penv (:env shell-opts)
                           r (runner (cond->> shell
                                       ;; only a Job's standard output is echoed as it runs
                                       (= :inherit err) (into ["bash" "-c" "exec \"$@\" 2>&1" "bash"]))
                                     {:dir cwd :echo? (= :inherit out) :timeout-ms (:timeout-ms shell-opts)
                                      :env (merge (zipmap (keys (System/getenv)) (repeat nil)) penv)})]
                       (cond (:timed-out r)   {:exit 124 :out "" :err (str cmd " did not end within "
                                                                           (:timeout-ms shell-opts) " ms")
                                               :timed-out true}
                             (:not-started r) {:exit 127 :out "" :err (str (:message r))}
                             ;; inherited, the command's error output went out with its output, so
                             ;; an :err here is why its Job did not start it or did not see it end
                             :else            r))
                    #(launch/sh! shell-opts shell))
           result (if lock
                    (lock/with-lock*
                      lock
                      (str (get-in context [:project :name]) "/"
                           (get-in context [:session :name]) " " ref)
                      {:wait-ms (or lock-wait-ms (* 2 60 60 1000))
                       :on-wait (fn [h]
                                  (core/log-step
                                   (str "Waiting for the " lock " lock, held by "
                                        (:label h) " (pid " (:pid h) ") since "
                                        (:since h))))}
                      invoke)
                    (invoke))]
       (when (and (not continue?) (not (zero? (:exit result))))
         (throw (ex-info (str "Project command failed: " ref
                              " (exit " (:exit result) ")")
                         {:ref ref
                          :exit (:exit result)
                          :cmd cmd})))
       result))))
