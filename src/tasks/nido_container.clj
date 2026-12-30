(ns tasks.nido-container
  "Bb task entry points for nido's runtime: its images, its Docker gate, a clutch brought up and
   down as containers and its upgrade by image (`nido.platform.runtime`), the runtime commands a
   process that reaches no runtime asks the core for, the clutch's credentials carried in from
   the host, and the Claude accounts a Job container's agent runs under
   (`nido.platform.claude-accounts`)."
  (:require
   [babashka.fs :as fs]
   [babashka.http-client :as http]
   [cheshire.core :as json]
   [clojure.edn :as edn]
   [clojure.string :as str]
   [nido.core.client :as client]
   [nido.core.code-key :as code-key]
   [nido.core.release :as release]
   [nido.coordinator.record.state :as cstate]
   [nido.design.footprint :as footprint]
   [nido.executor.claude :as claude]
   [nido.platform.admission :as admission]
   [nido.platform.chat :as chat]
   [nido.platform.chat-relay :as relay]
   [nido.platform.claude-accounts :as accounts]
   [nido.platform.clutch :as clutch]
   [nido.platform.docker-gate :as gate]
   [nido.platform.enclosure.container :as container]
   [nido.platform.launch :as launch]
   [nido.platform.runtime :as runtime]
   [nido.platform.secrets :as secrets]
   [nido.platform.vcs-guard :as vcs-guard]
   [nido.session.container :as csession]))

(defn- fail! [& msg] (binding [*out* *err*] (apply println msg)) (System/exit 1))

(defn- account-arg [args]
  (or (first (remove #(str/starts-with? (str %) ":") args))
      (fail! "name the account: e.g. `nido container:token:add work`")))

(defn- private-env
  "The environment a token's check runs `claude` under: a HOME of its own, made for the check and
   removed after it, and nothing else of the person's — never the clutch's claude volume
   (/nido/user/.claude), which every Job and session writes: a hook or setting a Job left there
   would otherwise run here, beside the clutch's secrets and control socket."
  [home token]
  {"HOME" (str home)
   "CLAUDE_CONFIG_DIR" (str (fs/path home ".claude"))
   "XDG_CONFIG_HOME" (str (fs/path home ".config"))
   "XDG_CACHE_HOME" (str (fs/path home ".cache"))
   "XDG_DATA_HOME" (str (fs/path home ".local" "share"))
   "CLAUDE_CODE_OAUTH_TOKEN" token})

(defn- token-answer
  "What a token's one-word call `r` (a call's exit and stream-json output) says of the token:
   {:ok true} where it answered; {:ok true :spent {:until :why}} where the API took the token and
   its account's usage limit refused the call, read from the CLI's own events alone
   (`claude/report-of`, `accounts/refusal-of`); else {:ok false :why}. Pure."
  [{:keys [exit out err message]}]
  (let [report  (claude/report-of (str out))
        refused (when (:usage-limit report) (accounts/refusal-of report))]
    (cond
      refused      {:ok true :spent refused}
      (= 0 exit)   {:ok true}
      :else        {:ok false :why (str/trim (str (or (:last-line report) out) " " err " " message))})))

(defn- ping
  "What `token` says to a one-word call (`token-answer`) — run by the claude of the process asking (the cli
   container's), under a private throwaway HOME (`private-env`), in a directory of its own, so no
   settings, hooks, MCP servers or project files anything else wrote are read. Admitted as the agent run
   it is, its two minutes counted from then."
  [token]
  (let [home (str (fs/create-temp-dir {:prefix "nido-token-check-"}))]
    (try
      (fs/create-dirs (fs/path home ".claude"))
      (token-answer
       (admission/with-lease :agent-run
         {:class :person
          :on-wait #(binding [*out* *err*] (println "the check of the token waits for the machine's memory:" %) (flush))}
         #(launch/call! ["claude" "-p" "--model" "haiku" "--strict-mcp-config" "--output-format" "stream-json" "--verbose"
                         "Reply with the single word: ok"]
                        {:timeout-ms 120000 :dir home :env (private-env home token)})))
      (finally (fs/delete-tree home)))))

(defn- show-time [ms]
  (if ms (str (java.time.Instant/ofEpochMilli ms)) "a person acts"))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  token-add
  "bb nido:container:token:add <account> — read a token made by `claude setup-token` from stdin,
   check the API takes it, and keep it as that account's. One whose account is out of usage is kept
   too, spent until its limit resets, and that is said."
  [& args]
  (let [account (account-arg args)
        _       (when (System/console)
                  (println "Paste the token `claude setup-token` printed (input is echoed; clear the scrollback afterwards):"))
        token   (some-> (read-line) str/trim)]
    (when (str/blank? token) (fail! "Empty token; nothing stored."))
    (let [{:keys [ok why spent]} (ping token)]
      (when-not ok (fail! "The token did not answer, so it was not stored:" why))
      (let [r (accounts/add! account token)]
        (when-let [why (:refused r)] (fail! why))
        (if spent
          (do (accounts/spent! account (:until spent) (:why spent))
              (println (str "Stored account " account " — its token is valid, but the account is out of usage ("
                            (:why spent) "): no call runs under it until " (show-time (:until spent)) ".")))
          (println "Stored account" account "— its token answers."))))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  token-list
  "bb nido:container:token:list — every account, which is the person's choice (*), which a call
   would use now (>), and which are spent, until when and why."
  [& _]
  (let [rows (accounts/listing (System/currentTimeMillis))]
    (if (empty? rows)
      (println "No accounts. Add one with `nido container:token:add <account>` (token from `claude setup-token`).")
      (doseq [{:keys [account current? in-use? spent]} rows]
        (println (str (if in-use? ">" " ") (if current? "*" " ") " " account
                      (when spent (str "  spent until " (show-time (:until spent)) ": " (:why spent)))))))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  token-use
  "bb nido:container:token:use <account> — make that account the person's choice."
  [& args]
  (let [r (accounts/use! (account-arg args))]
    (if-let [why (:refused r)] (fail! why) (println "Containers now run under" (:current r)))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  token-remove
  "bb nido:container:token:remove <account> — forget that account and its token."
  [& args]
  (let [r (accounts/remove! (account-arg args))]
    (if-let [why (:refused r)] (fail! why) (println "Removed" (:removed r)))))

(defn- opts-of [args]
  (into {} (map (fn [[k v]] [(keyword (subs (str k) 1)) v]))
        (partition 2 (drop-while #(not (str/starts-with? (str %) ":")) args))))

(defn- runtime-cli [] (or (System/getenv "NIDO_CONTAINER_RUNTIME") "docker"))

(defn- toolchain-version
  "The base image's version: the first twelve hex digits of the SHA-256 of its Dockerfile and of
   every file beside it or below that the Dockerfile copies in (the release's own files aside), so a change of any
   pin or baked-in file is a new version and an unchanged context rebuilds onto the same one."
  [dockerfile]
  (let [md    (java.security.MessageDigest/getInstance "SHA-256")
        dir   (fs/parent dockerfile)
        files (->> (fs/glob dir "**" {:hidden true})
                   (remove #(str/starts-with? (str (fs/file-name %)) "release."))
                   (filter fs/regular-file?)
                   (sort-by str))]
    (doseq [f files]
      (.update md (.getBytes (str (fs/relativize dir f)) "UTF-8"))
      (.update md ^bytes (fs/read-all-bytes f)))
    (subs (apply str (map #(format "%02x" %) (.digest md))) 0 12)))

(defn- commit-of
  "The name of what checkout `dir` holds, so that a release image's tag names its content: where it
   is a jj workspace, its working-copy commit once jj has snapshotted the files on disk (an edit
   since the last jj command is a new commit, and so a new tag); else git's HEAD, with -d<hash> where
   the tree differs from it, a file git neither tracks nor ignores among the differences, since the
   image takes it in: the hash is of the diff and of each such file's name and content; else NIDO_RELEASE (a release's own copy), else
   \"dev\"."
  [dir]
  (let [ask (fn [argv] (let [r (launch/call! argv {:timeout-ms 60000 :dir dir})]
                         (when (= 0 (:exit r)) (not-empty (str/trim (:out r))))))]
    (or (ask ["jj" "log" "--no-graph" "-r" "@" "-T" "commit_id.short(12)"])
        (when-let [head (ask ["git" "rev-parse" "--short=12" "HEAD"])]
          (let [read! (fn [argv] (let [r (launch/call! argv {:timeout-ms 60000 :dir dir})]
                                   (when-not (= 0 (:exit r)) (fail! "what the tree changes could not be read:" (or (:message r) (:err r))))
                                   (str (:out r))))
                diff  (str/trim (read! ["git" "diff" "HEAD"]))
                added (sort (remove str/blank? (str/split (read! ["git" "ls-files" "-z" "--others" "--exclude-standard"]) #"\u0000")))]
            (if (and (str/blank? diff) (empty? added))
              head
              (let [md (java.security.MessageDigest/getInstance "SHA-256")]
                (.update md (.getBytes diff "UTF-8"))
                (doseq [f added :let [p (fs/path dir f)]]
                  (.update md (.getBytes (str "\u0000" f "\u0000") "UTF-8"))
                  (cond (fs/sym-link? p)     (.update md (.getBytes (str (fs/read-link p)) "UTF-8"))
                        (fs/regular-file? p) (.update md ^bytes (fs/read-all-bytes p))))
                (str head "-d" (subs (apply str (map #(format "%02x" %) (.digest md))) 0 8))))))
        (not-empty (System/getenv "NIDO_RELEASE"))
        "dev")))

(defn- build! [argv & [env]]
  (let [r (launch/call! argv (cond-> {:timeout-ms 3600000 :out :inherit :err :inherit} env (assoc :env env)))]
    (when-not (= 0 (:exit r))
      (fail! "build failed:" (or (:message r) (str "exit " (:exit r))) "—" (str/join " " argv)))))

(defn ^{:malli/schema [:=> [:cat :string] [:map [:pins [:set :string]] [:unpinned [:vector :string]]]]}
  base-pins
  "What the runtime image's Dockerfile text `text` builds on: {:pins #{sha256:<digest> …}, each
   external FROM's digest (`name[:tag]@sha256:<digest>`), :unpinned [every FROM naming an external
   image by a tag alone]}. A FROM of an earlier stage (`AS <name>`) is the Dockerfile's own. Pure."
  [text]
  (let [froms (for [l (str/split-lines (str text))
                    :let [[_ img stage] (re-matches #"(?i)\s*FROM\s+(?:--\S+\s+)*(\S+)(?:\s+AS\s+(\S+))?\s*" l)]
                    :when img]
                [img stage])
        stages (set (keep (comp #(some-> % str/lower-case) second) froms))
        ext (remove #(stages (str/lower-case (first %))) froms)]
    {:pins (set (keep #(second (re-find #"@(sha256:[0-9a-f]{64})$" (first %))) ext))
     :unpinned (vec (keep #(when-not (re-find #"@sha256:[0-9a-f]{64}$" (first %)) (first %)) ext))}))

(defn ^{:malli/schema [:=> [:cat [:set :string] [:maybe :map]] [:maybe :string]]}
  materials-refusal
  "Why a base build whose BuildKit metadata is `meta` (its --metadata-file, read as a map) did not
   build on exactly the digests `pins` (`base-pins`): a material it resolved that is none of them,
   a pin it did not resolve, or no provenance at all — nil where it built on them alone. Pure."
  [pins meta]
  (let [mats (get-in meta ["buildx.build.provenance" "materials"])
        got (set (keep #(some->> (get-in % ["digest" "sha256"]) (str "sha256:")) mats))]
    (cond
      (not (seq mats)) "the build reported no provenance, so what it built on is not known"
      (seq (remove pins got)) (str "the build resolved " (str/join ", " (sort (remove pins got)))
                                   ", which no FROM pins")
      (seq (remove got pins)) (str "the build did not resolve the pinned " (str/join ", " (sort (remove got pins)))))))

(defn- build-base!
  "Build the runtime image (resources/runtime/Dockerfile under `rdir`) with BuildKit, every external
   base pulled by the digest its FROM pins (`--pull`: never a local image a tag names), checked
   against what the build reports it resolved (`materials-refusal`), and every layer built afresh
   (`--no-cache`): BuildKit's cache is shared with every build CI runs through the CI gate's /grpc,
   which can import cache metadata of its own making, so a cached RUN layer is never taken for the
   base the gates and every role run on — a pinned FROM says nothing of where a RUN layer came from.
   Answer its content id."
  [rdir base]
  (let [df (str (fs/path rdir "Dockerfile"))
        {:keys [pins unpinned]} (base-pins (slurp df))
        _ (when (seq unpinned)
            (fail! "the runtime image's Dockerfile names" (str/join ", " unpinned)
                   "by a tag alone: pin each FROM by its digest (name:tag@sha256:<digest>)"))
        iid (str (fs/create-temp-file {:prefix "nido-iid"}))
        meta (str (fs/create-temp-file {:prefix "nido-meta"}))
        ;; a name of this build's own besides `base`, which another build of the same Dockerfile
        ;; moves: in the runtime's image store an image whose last name moves is gone, and this one
        ;; is held named until it is anchored under its id
        own (str "nido-runtime:b-" (subs (str/replace (str (random-uuid)) "-" "") 0 12))]
    (try
      (build! [(runtime-cli) "buildx" "build" "--pull" "--no-cache" "--load" "--provenance" "mode=min"
               "--iidfile" iid "--metadata-file" meta "--label" "nido.build=toolchain" "-t" base "-t" own rdir]
              {"BUILDX_METADATA_PROVENANCE" "min"})
      (let [id (str/trim (slurp iid))
            m (try (json/parse-string (slurp meta)) (catch Exception _ nil))]
        (when-let [why (materials-refusal pins m)] (fail! "the runtime image is not used:" why))
        (when-not (runtime/pinned? id) (fail! "the runtime image was built, but its content id could not be read"))
        ;; anchored under its own id (nido-pin:<id>): what the release is built FROM, whatever
        ;; any tag names meanwhile
        (when-not (= id (runtime/pin-image launch/call! id))
          (fail! "the runtime image" id "was built, but is gone from the runtime before it was anchored"))
        (println "built" base "as" id)
        id)
      (finally
        (launch/call! [(runtime-cli) "image" "rm" own] {:timeout-ms 60000})
        (fs/delete-if-exists iid) (fs/delete-if-exists meta)))))

(defn- edn-file [f] (try (edn/read-string (slurp (str f))) (catch Exception _ nil)))

(defn- pinned-cozo
  "The version of Cozo's Clojure binding the fukan the `:fukan` alias of the Clojure configuration at
   `config-dir` names asks for: `{:version v :root dir}`, or nil where no such alias, checkout or
   dependency is read."
  [config-dir]
  (let [root (get-in (edn-file (fs/path config-dir "deps.edn")) [:aliases :fukan :extra-deps 'fukan/fukan :local/root])
        v    (when root (get-in (edn-file (fs/path root "deps.edn")) [:deps 'io.github.cozodb/cozo-clj :mvn/version]))]
    (when v {:version v :root (str root)})))

(defn ^{:malli/schema [:=> [:cat :string [:maybe :map]] [:maybe :string]]}
  cozo-refusal
  "Why a runtime image of Dockerfile text `dockerfile` is not built for the fukan pin `pinned`
   (`pinned-cozo`), or nil: it carries, checked, the native library of the Cozo version
   COZO_VERSION names, and a fukan that asks for another would download its own, unchecked, in
   every container. Pure."
  [dockerfile pinned]
  (let [[_ carried] (re-find #"(?m)^ARG COZO_VERSION=(\S+)" dockerfile)]
    (when (and pinned (not= carried (:version pinned)))
      (str "the runtime image carries Cozo " carried "'s native library, and the pinned fukan (" (:root pinned)
           ") asks for Cozo " (:version pinned) ": set COZO_VERSION and both COZO_SHA256 in"
           " resources/runtime/Dockerfile to it"))))

(defn- sha256 [^String s]
  (apply str (map #(format "%02x" (bit-and % 0xff))
                  (.digest (java.security.MessageDigest/getInstance "SHA-256") (.getBytes s "UTF-8")))))

(defn ^{:malli/schema [:=> [:cat :string] :string]}
  record-outside-dashboard!
  "Record in release source tree `dir`, as its image is built, what of it the dashboard shares with the
   core: every namespace outside the Surface band (`footprint/surface-prefixes` of its canvas/) to a
   digest of its source, and a digest of its pinned dependencies — what an upgrade of the dashboard alone
   compares with the running core's (`runtime/outside-difference`). Answers `dir`."
  [dir]
  (let [surface (footprint/surface-prefixes dir)]
    (spit (str (fs/path dir "outside-dashboard.edn"))
          (pr-str {:sources (into (sorted-map)
                                  (for [[n text] (code-key/sources dir "libraries" "resources" "src")
                                        :when (not-any? #(str/starts-with? (str n) %) surface)]
                                    [n (sha256 text)]))
                   :pins    (sha256 (code-key/pins dir))}))
    dir))

(defn- build-images!
  "Build the runtime image and, on it, the release image of checkout `dir` at `commit` (`only`
   \"base\" builds the first alone; \"release\" the second alone, on `base-id`, the content id a
   base build printed); answer the release's {:release nido:<commit> :id sha256:<id>}, the id the
   build itself reported, anchored (`runtime/pin-image`) (nil for \"base\"). Nothing is built on an image a tag names, since a CI build may move any tag: the
   runtime image pulls its external bases by the digests its Dockerfile pins and checks it got them
   (`build-base!`), and the release is built FROM the runtime image's content id by the daemon's
   classic builder, which resolves a FROM by id (BuildKit's would read it as a registry name), with
   no layer taken from a cache (`--no-cache`), as no layer of the base is: what the gates and the roles
   run is built from its sources each time.
   `tag`, when given, is the release tag naming `commit`, which the release records in its own
   source (`nido.core.release/record-release-facts!`, run by the build)."
  [dir commit only & [base-id tag]]
  (let [rdir    (str (fs/path dir "resources" "runtime"))
        _       (when-not (fs/exists? (fs/path rdir "Dockerfile"))
                  (fail! "no resources/runtime/Dockerfile under" dir "— run it in nido's checkout, or name one with :dir"))
        _       (let [pinned (pinned-cozo (or (System/getenv "CLJ_CONFIG") (fs/path (fs/home) ".clojure")))]
                  (when-let [why (cozo-refusal (slurp (str (fs/path rdir "Dockerfile"))) pinned)] (fail! why))
                  (when-not pinned
                    (println "no fukan pin is read here: Cozo's version is not compared with the one it asks for")))
        base    (str "nido-runtime:" (toolchain-version (str (fs/path rdir "Dockerfile"))))
        release (str "nido:" commit)
        base-id (if (= "release" only)
                  (if (runtime/pinned? base-id)
                    base-id
                    (fail! "a release alone is built on a runtime image named by its content id: :base sha256:<id>"
                           "(what `nido:runtime:image:build :only base` printed)"))
                  (build-base! rdir base))]
    (when-not (= "base" only)
      (let [iid (str (fs/create-temp-file {:prefix "nido-iid"}))]
        (try
          (let [printed (StringBuilder.)
                r (launch/call! [(runtime-cli) "build" "--no-cache" "-f" (str (fs/path rdir "release.Dockerfile"))
                                 "--build-arg" (str "BASE=" base-id) "--build-arg" (str "COMMIT=" commit)
                                 "--build-arg" (str "RELEASE_TAG=" (or tag ""))
                                 "--iidfile" iid "--label" (str "nido.build=" commit)
                                 ;; what it was built on, which housekeeping keeps with it
                                 "--label" (str "nido.base=" base-id) "-t" release dir]
                                {:timeout-ms 3600000 :err :out :env {"DOCKER_BUILDKIT" "0"}
                                 :on-line (fn [l] (println l) (flush) (.append printed (str l "\n")) nil)})]
            (when-not (= 0 (:exit r))
              (let [log (runtime/keep-build-log! "release.Dockerfile" (assoc r :out (str printed)))]
                (fail! "build failed:" (or (:message r) (when (:timed-out r) "out of time") (str "exit " (:exit r)))
                       "— the release on" base-id (if log (str "— all it printed: " log) "")))))
          ;; the release as the build made it, by its content: what an upgrade runs (`runtime/pin-image`)
          (let [id (str/trim (slurp iid))]
            (when-not (runtime/pinned? id)
              (fail! "the release image was built, but the build reported no content id"))
            ;; held under its own id: another build may move the tag, and what the person runs next
            ;; with the runtime's socket is named by this id alone
            (when-not (= id (runtime/pin-image launch/call! id))
              (fail! "the release image" id "was built, but is gone from the runtime before it was anchored"))
            (println "built" release "as" id)
            {:release release :id id})
          (finally (fs/delete-if-exists iid)))))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  image-build
  "bb nido:runtime:image:build [:only base | :only release :base sha256:<id>] [:commit <c>] [:tag release/<d>-<n>]
   [:dir <checkout>] [:id-file <file>] — build the runtime image (resources/runtime/Dockerfile) as
   nido-runtime:<toolchain-version>, with BuildKit, its external bases pulled by the digests its
   FROMs pin and checked against what the build resolved; and the release image on it, by the
   runtime image's content id — the checkout's source at its commit, its dependencies fetched — as
   nido:<commit>, with the daemon's classic builder, recording in its source every namespace's
   code key and, with :tag, the release tag naming that commit (`release/record-release-facts!`, which
   refuses a release whose declared readings reach I/O); through this machine's container runtime (in
   the runtime, nido's gate). It prints each one's content id, `sha256:<id>`: the release's is what
   `nido core:upgrade :image` takes, and what a bootstrap command (`docker run` with the runtime's
   socket) runs; the runtime image's what `:only release :base` takes. :id-file writes the release's to
   that file once it is built, and removes the one an earlier build wrote as it starts."
  [& args]
  ;; On a host this is the bootstrap — the image nido's runtime runs does not exist yet — and no
  ;; Enclosure driver encloses outside the runtime: its calls run in no Enclosure, as the desk's do.
  (when-not (container/runtime?) (launch/desk-unenclosed!))
  (let [opts (opts-of args)
        dir  (str (fs/absolutize (or (:dir opts) (System/getProperty "user.dir"))))]
    (when (and (:id-file opts) (= "base" (str (:only opts)))) (fail! ":only base builds no release: it writes no :id-file"))
    (some-> (:id-file opts) str fs/delete-if-exists)
    (let [r (build-images! dir (or (some-> (:commit opts) str) (commit-of dir)) (some-> (:only opts) str)
                           (some-> (:base opts) str) (some-> (:tag opts) str))]
      (some-> (:id-file opts) str (spit (str (:id r) "\n")))
      r)))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  gate
  "bb nido:runtime:gate :port <p> [:socket /var/run/docker.sock] [:mode clutch|ci] :clutch <c>
   [:binds <path,…>] [:history <path,…>] [:ctl-volume <v>] [:secrets-volume <v>] [:volumes <name,…>]
   [:code-volume <v> :code-root /nido/code] [:memory <bytes>] [:cgroup-parent <slice>] — serve nido's
   Docker gate in the foreground (`nido.platform.docker-gate`). :binds are passed read-only to every
   caller (and below them); :history roots exactly, and to the core and the upgrader alone."
  [& args]
  (let [o   (opts-of args)
        cfg {:port (parse-long (str (or (:port o) "2375")))
             :socket (str (or (:socket o) "/var/run/docker.sock"))
             :mode (keyword (str (or (:mode o) "clutch")))
             :clutch (some-> (:clutch o) str not-empty)
             :binds (vec (remove str/blank? (str/split (str (or (:binds o) "")) #",")))
             ;; a cutover's history roots: bound exactly, by the core and the upgrader alone
             :history (vec (remove str/blank? (str/split (str (or (:history o) "")) #",")))
             :ctl-volume (some-> (:ctl-volume o) str not-empty)
             :secrets-volume (some-> (:secrets-volume o) str not-empty)
             :code-volume (some-> (:code-volume o) str)
             :code-root (str (or (:code-root o) "/nido/code"))
             ;; what a CI create is capped as and placed under (`gate/ci-capped`)
             :memory (some-> (:memory o) str parse-long)
             :cgroup-parent (some-> (:cgroup-parent o) str not-empty)
             ;; the clutch's own named volumes beyond nido-<c>-…: the machine-wide ones
             :volumes (vec (remove str/blank? (str/split (str (or (:volumes o) "")) #",")))}]
    (when-not (:clutch cfg) (fail! "a gate names the clutch it answers for: :clutch <c>"))
    (when (and (= :ci (:mode cfg)) (not (:code-volume cfg)))
      (fail! "a CI gate names the :code-volume worktrees are on"))
    ;; its one bounded call, asking the builder (`gate/builder-entitlement`), runs under its deadline
    ;; alone: a gate reaches no core, which reaches the runtime only through it
    (launch/desk-unenclosed!)
    (let [{:keys [port]} (gate/serve! (assoc cfg :call launch/call!))]
      (println "nido gate:" (name (:mode cfg)) "on" port "→" (:socket cfg))
      @(promise))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  chat-relay
  "bb nido:chat:relay :port <p> — serve a chat's relay (`nido.platform.chat-relay`) until it is over,
   its key read from the environment, its agent the ACP adapter the image carries."
  [& args]
  (let [port (parse-long (str (:port (opts-of args))))
        key  (not-empty (System/getenv chat/key-var))]
    (when-not (and port key) (fail! (str "a chat's relay is started by the core, with :port and " chat/key-var)))
    @(:over (relay/serve! {:port port :key key :agent! #(relay/agent! ["claude-agent-acp"] chat/key-var)}))
    (System/exit 0)))

;; ── a clutch as containers ───────────────────────────────────────────────────

(defn- in-runtime! [verb]
  (when-not (container/runtime?)
    (fail! (str verb " runs in nido's runtime image. From the host, with the runtime's own socket:\n"
                "  docker run --rm -v /var/run/docker.sock:/var/run/docker.sock sha256:<id> \\\n"
                "    bb --config /opt/nido/src/bb.edn " verb " :clutch <c> :user $(id -u):$(id -g) :port <p> \\\n"
                "    " runtime/zone-arg "\n"
                "<id> is the release image's content id, never a tag, which a CI build can move: what"
                " `bb nido:runtime:image:build` printed, or for a clutch that is up"
                " docker inspect -f '{{.Image}}' nido-<c>-core"))))

(defn- bootstrap-image
  "The content id a bootstrap verb starts from, given its :image (`runtime/bootstrap-image`); exits
   where it names a tag, or where none is named and this container's own is not read."
  [named]
  (try (binding [launch/*bootstrapping* true]
         (runtime/bootstrap-image launch/call! (some-> named str not-empty)
                                  (or (System/getenv "HOSTNAME") (.getHostName (java.net.InetAddress/getLocalHost)))))
       (catch clojure.lang.ExceptionInfo e (fail! (ex-message e)))))

(defn- settings-arg
  "The clutch settings `opts` name: :clutch, :image (a content id; by default that of the image this
   container was made from, `bootstrap-image`),
   :user (uid:gid), :port (the host loopback port the dashboard is published on, default 8800),
   :zone (the zone the clutch runs in, `runtime/settled-zone`)
   and :volumes (home=…,code=…,claude=…,cache=…, each defaulting to the clutch's)."
  [opts]
  (let [clutch (some-> (:clutch opts) str not-empty)
        user   (some-> (:user opts) str)]
    (when-not clutch (fail! "name the clutch: :clutch <c>"))
    (when-not (and user (re-matches #"\d+:\d+" user)) (fail! "name the clutch's user: :user <uid>:<gid> (e.g. $(id -u):$(id -g))"))
    {:clutch clutch :image (bootstrap-image (:image opts)) :user user
     :port (parse-long (str (or (:port opts) runtime/ui-port)))
     :zone (some-> (:zone opts) str)
     :volumes (container/volumes (some-> (:volumes opts) str) clutch)}))

(defn- say-signing-key!
  "Print the public half of signing key row `k` (`runtime/ensure-signer!`) and what the person does
   with it."
  [{:keys [name public made?]}]
  (println (str (if made? "made a new signing key" "the signing key") " in " name
                "'s volume. Its public half, for GitHub — Settings, SSH and GPG keys, New SSH key,"
                " Key type: Signing Key (never an Authentication Key):"))
  (println public))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  signer-key
  "bb nido:runtime:signer:key :clutch <c> :user <uid:gid> [:image sha256:<id>] [:new true] — print the
   public half of the clutch's signing key, making the key inside its signer's volume where there is
   none (`runtime/ensure-signer!`): a key that is there is never replaced, and one that is lost only
   with :new true. The private half leaves the volume for nobody. Run as nido:runtime:up is, from
   the runtime's host."
  [& args]
  (in-runtime! "nido:runtime:signer:key")
  (let [o (opts-of args)
        settings (settings-arg o)]
    (try
      (binding [launch/*bootstrapping* true]
        (let [settings (runtime/pinned-settings launch/call! settings)]
          (say-signing-key! (runtime/ensure-signer! launch/call! settings {:new? (= "true" (str (:new o)))}))))
      (catch clojure.lang.ExceptionInfo e (fail! (ex-message e))))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  up
  "bb nido:runtime:up :clutch <c> :user <uid:gid> [:image sha256:<id>] [:port <p>] [:zone <zone>] [:volumes <spec>]
   — bring the clutch up on the runtime, idempotently (`nido.platform.runtime/up!`): its networks,
   volumes, signer, gates, core, intake, dashboard and cli. Run with the runtime's own socket mounted
   (the bootstrap): it is the one verb that starts the signer and the gates. A clutch with no signing
   key gets one, and its public half is printed for the person to add to GitHub. :zone is the zone the
   clutch runs in, named the first time (`runtime/zone-arg`) and read off its containers from then on;
   another one asked of a clutch that is up is not applied, which it says."
  [& args]
  (in-runtime! "nido:runtime:up")
  (let [settings (settings-arg (opts-of args))
        ;; the release by its content, fixed here by the host's bootstrap: every container the clutch
        ;; starts from now on runs it so, whatever any tag comes to name
        settings (try (binding [launch/*bootstrapping* true] (runtime/pinned-settings launch/call! settings))
                      (catch clojure.lang.ExceptionInfo e (fail! (ex-message e))))
        ;; the calls that set the clutch up, made before any store of its records an Owner
        did (binding [launch/*bootstrapping* true]
              (try (runtime/up! launch/call! settings)
                   (catch clojure.lang.ExceptionInfo e
                     (if (or (:signer (ex-data e)) (= :zone (:refused (ex-data e)))) (fail! (ex-message e)) (throw e)))))]
    (doseq [{:keys [name did why]} did] (println (str "  " name ": " (clojure.core/name did) (some->> why (str " — ")))))
    (when-let [k (first (filter :made? did))] (say-signing-key! k))
    (println "clutch" (:clutch settings) "up on" (:image settings)
             (str "— dashboard on http://127.0.0.1:" (:port settings)))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  down
  "bb nido:runtime:down :clutch <c> [:volumes true] [:volumes-spec <spec>] — remove every container
   of the clutch, its Jobs', its gates' and its signer; with :volumes true, its networks, its home and
   its volumes too — its signing key with them, which it says — its declared services' data volumes among them, never one the runtime's clutches share; the
   clutch's own named by :volumes-spec, else NIDO_RUNTIME_VOLUMES as `up` reads it, else the defaults."
  [& args]
  (in-runtime! "nido:runtime:down")
  (let [o (opts-of args)
        clutch (or (some-> (:clutch o) str not-empty) (fail! "name the clutch: :clutch <c>"))
        ;; as `up` reads them: a down run beside a rehearsal's up removes that up's volumes, never
        ;; the machine's defaults
        spec (or (some-> (:volumes-spec o) str) (not-empty (System/getenv "NIDO_RUNTIME_VOLUMES")))
        did (binding [launch/*bootstrapping* true]
              (runtime/down! launch/call! {:clutch clutch :volumes (container/volumes spec clutch)}
                             (= "true" (str (:volumes o)))))]
    (doseq [{:keys [name did why]} did] (println (str "  " name ": " (clojure.core/name did) (some->> why (str " — ")))))
    (when (some #(= :left (:did %)) did) (System/exit 1))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  job
  "bb nido:runtime:job <verb> <edn> — ask the core to make runtime command <verb> on <edn> for
   this process, which reaches no runtime itself (`nido.platform.enclosure.container/delegated?`),
   and print its answer as one EDN line. A start passes the values of the variables it names from
   this process's environment, never through its argv. Exits 1 where the core did not answer or
   a start did not start."
  [& [verb arg]]
  (let [verb (keyword (str verb))
        arg  (try (edn/read-string (str arg)) (catch Exception _ (fail! "not EDN:" arg)))
        env  (when (= :run verb)
               (into {} (keep (fn [k] (when-let [v (System/getenv (str k))] [(str k) v]))) (:env-names arg)))
        a    (client/runtime! verb (if (map? arg) (dissoc arg :env-names) arg) env)]
    (prn a)
    (when (or (client/unavailable? a) (:error a) (:refused a) (and (= :run verb) (not= 0 (:exit a))))
      (binding [*out* *err*] (println (or (:err a) (:refused a) (:error a) (get-in a [:unavailable :message]))))
      (System/exit 1))))

;; ── the upgrade, in the runtime ─────────────────────────────────────────────

(defn- upgrade-dir [] (str (fs/path (:core (release/paths)) "upgrades")))
(defn- upgrade-file [id ext] (str (fs/path (upgrade-dir) (str id "." ext))))

(defn- read-answers?
  "Whether the core's read socket answers with the position it holds."
  []
  (try (int? (:position ((requiring-resolve 'nido.core.api/answer-of) (:read-socket (release/paths)))))
       (catch Exception _ false)))

(defn- core-serves?
  "Whether the core serves as release `rev` within `ms`: its command socket answers as that
   release, and its read socket answers too."
  [rev ms]
  (let [end (+ (System/currentTimeMillis) ms)]
    (and (release/serving? (assoc (release/paths) :rev rev) ms)
         (loop [] (cond (read-answers?) true
                        (< (System/currentTimeMillis) end) (do (Thread/sleep 500) (recur))
                        :else false)))))

(def ^:private others-ready-ms
  "How long intake and the dashboard have to serve once replaced, as on a host (`tasks.nido-core`)."
  600000)

(defn- http-answers?
  "Whether the server at `host`:`port` answers an HTTP read of `/` — any answer below 500 — within
   5s. A port that only accepts a connection is not a dashboard that serves: the check is the
   answer, as the host's dashboard move read it once its port merely accepting was found wanting."
  [host port]
  (try (< (:status (http/get (str "http://" host ":" port "/") {:timeout 5000 :throw false})) 500)
       (catch Exception _ false)))

(defn- others-serve
  "nil once intake has written a heartbeat since `since` and the dashboard answers an HTTP read,
   within `others-ready-ms`; else which did not."
  [since]
  (let [clutch (System/getenv "NIDO_CLUTCH")
        dash (:dashboard (runtime/names clutch))
        end (+ (System/currentTimeMillis) others-ready-ms)
        intake? #(let [at (try (some-> (edn/read-string (slurp (cstate/status-path))) :heartbeat-at str
                                       java.time.Instant/parse .toEpochMilli)
                               (catch Exception _ nil))]
                   (boolean (and at (>= at since))))]
    (loop []
      (let [down (cond-> [] (not (intake?)) (conj "intake wrote no heartbeat")
                         (not (http-answers? dash runtime/ui-port)) (conj "the dashboard did not answer"))]
        (cond (empty? down) nil
              (< (System/currentTimeMillis) end) (do (Thread/sleep 2000) (recur))
              :else (str (str/join " and " down) " within " (quot others-ready-ms 1000) "s"))))))

(defn- dashboard-serves
  "nil once the dashboard, started at `since`, answers an HTTP read on its port within
   `others-ready-ms`; else why not. A dashboard-only upgrade stops the one it replaces first and the
   name then resolves to the new container alone, so an answer is the new one's."
  [_since]
  (let [dash (:dashboard (runtime/names (System/getenv "NIDO_CLUTCH")))
        end (+ (System/currentTimeMillis) others-ready-ms)]
    (loop []
      (cond (http-answers? dash runtime/ui-port) nil
            (< (System/currentTimeMillis) end) (do (Thread/sleep 2000) (recur))
            :else (str "did not answer an HTTP read on its port within " (quot others-ready-ms 1000) "s")))))

(defn- verdict-line [r]
  (cond
    (and (:live r) (= :dashboard (:only r)))
    (str "dashboard moved: release " (:live r) " is live on the dashboard alone"
         " · the core and the intake host still run " (:core r))
    (:live r) (str "core upgraded: release " (:live r) " is live, with the intake host and the dashboard"
                   " (the gates are kept: they are replaced from the runtime's host alone)")
    (and (:dashboard-only r) (:refused r)) (str "dashboard move REFUSED — " (:refused r) " — nothing was stopped")
    (and (:dashboard-only r) (contains? r :restored)) (str "dashboard move REFUSED — " (:why r) " — restored " (:restored r))
    (:dashboard-only r) (str "dashboard move FAILED — " (:why r) " — previous " (or (:unrestored r) "none") " not restored")
    ;; what became of the one cut off is in its why: putting it back stops and starts containers
    (:put-back? r) (str "core upgrade REFUSED — " (:refused r) " — this upgrade itself stopped nothing")
    (:refused r) (str "core upgrade REFUSED — " (:refused r) " — nothing was stopped")
    (:mixed r) (runtime/mixed-line r)
    (contains? r :restored) (str "core upgrade REFUSED — " (:why r) " — restored " (:restored r))
    :else (str "core upgrade FAILED — " (:why r) " — previous " (or (:unrestored r) "none") " not restored")))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  gates-replace
  "bb nido:runtime:gates:replace :clutch <c> (:dir <checkout> | :image <ref>) — replace clutch <c>'s
   CI gate, gate and signer, run from the runtime's HOST, by the person: the one way a gate's code changes
   after the bootstrap, since it never comes from inside the clutch. With :dir, the release image of
   that checkout (the person's choice of tree) is built first, its runtime image with it — never on
   one a tag names, which a CI build can move (`build-images!`); with :image, an image the runtime
   holds, by its content id (sha256:<id>) alone. Either is pinned by its content here, on the person's side, and all three are
   replaced onto it through the runtime's own socket (`nido.platform.runtime/replace-gates!`): a
   gate or the signer is never down, and one that does not serve is put back. Prints what became of each as one
   EDN line; exits 1 where either was kept."
  [& args]
  (when (container/delegated?)
    (fail! "nido:runtime:gates:replace runs on the runtime's host, with its own socket — never from inside a clutch"))
  (when-not (container/runtime?) (launch/desk-unenclosed!))
  (let [o (opts-of args)
        clutch (or (some-> (:clutch o) str not-empty) (fail! "name the clutch: :clutch <c>"))
        image (cond
                (:dir o) (let [dir (str (fs/absolutize (str (:dir o))))]
                           ;; a bootstrap container's calls run in no Enclosure, as the gates' replacement's do
                           (or (:id (binding [launch/*bootstrapping* true]
                                      (build-images! dir (or (some-> (:commit o) str) (commit-of dir)) nil)))
                               (fail! "the release of" dir "was built, but its content id could not be read")))
                (runtime/pinned? (str (:image o))) (str (:image o))
                (:image o) (fail! "name the image the gates run by its content id: :image sha256:<id> — a tag is"
                                  "never resolved for a gate, since a CI build can move it")
                :else (fail! "name what the gates run: :dir <nido checkout> (built here) or :image sha256:<id>"))
        pinned (or (binding [launch/*bootstrapping* true] (runtime/pin-image launch/call! image))
                   (fail! "there is no image" image "on this runtime"))
        r (binding [launch/*bootstrapping* true] (runtime/replace-gates! launch/call! clutch pinned))]
    (prn r)
    (when-not (every? #{:replaced :current} (vals r)) (System/exit 1))))

(def ^:private says-an-error
  "What a tool writes on the line that says what went wrong: the word error, standing by itself; an
   exception's name before its message; or apt's `E: `. Never error inside a longer word, a package's name
   or a path, which a download's own progress is full of (liberror-perl, libgpg-error0)."
  #"(?i:(?<![\w/.@-])errors?(?![\w/@-]|\.\w))|\w(?:Error|Exception): |^E: ")

(defn- build-refusal
  "Why the image build whose run ended as `r`, having printed `lines` (its errors among them), made no
   image: what kept it from running; else what the BuildKit step that failed printed as its error, its
   first lines that say so, else its last, and the exit; else, where no step is named, the exit and the
   last lines printed. Pure."
  [r lines]
  (or (:message r)
      (when-let [n (some #(second (re-find #"^#(\d+) ERROR:" %)) lines)]
        (let [said (keep #(second (re-find (re-pattern (str "^#" n " [\\d.]+ +(.*\\S)")) %)) lines)
              ls   (or (seq (take 6 (filter #(re-find says-an-error %) said))) (seq (take-last 6 said)))]
          (when ls
            (str (str/join " / " (map #(let [l (str/trim %)] (subs l 0 (min 300 (count l)))) ls)) " · exit " (:exit r)))))
      (str "exit " (:exit r) (when-let [ls (seq (take-last 4 (remove str/blank? lines)))]
                               (str " · " (str/join " / " (map str/trim ls)))))))

(defn- own-step-failed?
  "Whether what a release's image build printed, `lines`, says that a step of the release's own failed,
   which it would at the next try too: a Dockerfile that does not parse, or the last step, which reaches
   no network and records what the release says of itself. Every other step also fetches, and one ended by
   a signal or for want of disk says nothing of the release, so those are not told from an outage. Pure."
  [lines]
  (boolean
   (and (not-any? #(re-find #"(?i)no space left on device" %) lines)
        (some #(or (re-find #"(?i)dockerfile parse error|unknown instruction:" %)
                   (when-let [[_ code] (re-find #"^The command '.*record-release-facts!.*' returned a non-zero code: (\d+)" %)]
                     (< (parse-long code) 128)))
              lines))))

(defn ^{:malli/schema [:=> [:cat :string :map :boolean] :map]}
  landing-result
  "What the upgrade landing `landed` asked for came to, as the landing reads it back
   (`tasks.nido-land/restart-daemon!`), of the upgrade's verdict `r`: the dashboard alone moved, the
   whole clutch upgraded, or :failed, saying why and what was restored or was not, with :held? where the
   upgrade was refused for what says nothing of the landing and may be gone at the next try,
   :unprepared? where what it goes on from is what is missing, :no-room? where the machine had no room, and :wider? where the dashboard alone may
   not be moved onto it. Pure."
  [landed r dashboard-only?]
  (cond-> (if (:live r)
            (if dashboard-only? {:dashboard-moved landed} {:upgraded landed})
            {:failed (str (:why r (:refused r)) (when (contains? r :restored) (str " — restored " (:restored r)))
                          (when (contains? r :unrestored) (str " — previous " (or (:unrestored r) "none") " not restored"))
                          (when (:mixed r) (str " — the core stays on " (:mixed r) ", intake, the dashboard and the cli are on " (:others r))))})
    (:again? r) (assoc :held? true)
    (:unprepared? r) (assoc :unprepared? true)
    (:no-room? r) (assoc :held? true :no-room? true)
    (:wider? r) (assoc :wider? true)))

(def ^:private silent-ms
  "How long a maker, which says so every ten seconds, is silent before anyone asks whether it runs."
  120000)

(defn ^{:malli/schema [:=> [:cat :string :int] :boolean]}
  making-lost?
  "Whether upgrade `id`, followed since `since` (epoch ms), was being made and its maker is gone without a
   word: it wrote no exit, what it touches every ten seconds while it runs (<id>.alive, `upgrade-run`) is
   `silent-ms` old — or was never written, nor a line of its log, in as long — and the runtime says that
   its container does not run, asked through the core where this process reaches no runtime
   (`runtime/maker-running`). The age alone says nothing: a machine that slept wakes with an old file and
   a maker that goes on. Nor does an answer that could not be had. The upgrader removes that file: what it leaves cut
   off is put back, and its verdict given, by the core."
  [id since]
  (let [f      (upgrade-file id "alive")
        silent (- (System/currentTimeMillis) silent-ms)]
    (boolean (and (not (fs/exists? (upgrade-file id "exit")))
                  (if (fs/exists? f)
                    (< (.toMillis (fs/last-modified-time f)) silent)
                    (and (< since silent) (not (fs/exists? (upgrade-file id "log")))))
                  (false? (:running (if (container/delegated?)
                                      (client/runtime! :maker {:id id})
                                      (runtime/maker-running launch/call! id))))
                  ;; it may have said its last between the two looks
                  (not (fs/exists? (upgrade-file id "exit")))
                  (or (fs/exists? f) (not (fs/exists? (upgrade-file id "log"))))))))

(def ^:private room-wait-ms
  "How long a release image's build waits for the machine's room. Bounded: what holds the room may be a Job
   past its time, or a session, that only a core that works ends, and the release may be upgraded because
   its core does not. A landing's is asked for again, and is no try."
  (* 10 60 1000))

(def ^:private data-wait-ms
  "How long the making of the board's data waits for it, once the image is built: longer, since the build
   is lost with it."
  (* 30 60 1000))

(defn- with-room
  "What `f` answers, called under a lease of `runtime/data-memory` of the machine's memory, given back as it
   ends; or, `f` never called, {:no-room why} where the gate had none within `wait-ms`, {:never-fits why}
   where it never can. `what` is said to wait. Its place in line is kept from ask to ask. A release image's
   build is given what the making of the data is: no one has measured it."
  [what wait-ms class say f]
  (let [until (+ (System/currentTimeMillis) wait-ms)]
    (loop [said? false]
      (let [{:keys [starved never-fits] :as lease}
            (admission/try-admit! :readings-prepare {:request-bytes runtime/data-memory :class class :key (str "upgrade/" what)})]
        (cond
          never-fits    {:never-fits never-fits}
          (not starved) (try (f) (finally (admission/release! lease)))
          (<= until (System/currentTimeMillis)) {:no-room starved}
          :else (do (when-not said? (say (str what " waits for the machine's memory: " starved)))
                    (Thread/sleep 1000)
                    (recur true)))))))

(defn- no-room
  "The refusal of an upgrade the machine had no room for, `why`: for a person's (not `landed`) with the
   commands that need none — of `commit`, where its release `image` is not built yet. Pure."
  [why {:keys [landed dashboard-only commit image]}]
  {:no-room? true
   :refused  (str "the machine had no room for it: " why
                  (when-not landed
                    (str "\nTo go on without waiting for room:\n"
                         (when-not image
                           (str "  on the runtime's host, in a checkout of nido at " commit ":\n    bb nido:runtime:image:build\n"
                                "  then, with the sha256:<id> it printed:\n"))
                         "    nido core:upgrade :image " (or image "sha256:<id>")
                         (if dashboard-only " :only dashboard" " :without-data true") "\n")))})

(defn- made
  "What the readings of the release image `image` (its release name `release`) go on from, made for
   upgrade `id` beside the services in a container of that image (`runtime/run-release!`), once the
   machine admits its memory (`with-room`): `release/make-readings!`'s answer, :again? too where
   the machine could never admit it, or {:no-room why}."
  [id image release class say]
  (try (let [r (with-room "the making of the board's data" data-wait-ms class say
                 #(release/make-readings! (fn [argv o] (runtime/run-release! launch/call! {:image image :release release} id argv o)) say))]
         (if-let [why (:never-fits r)] {:failed why :again? true} r))
       (catch Exception e {:failed (or (ex-message e) (str (class e))) :again? true})))

(defn ^{:malli/schema [:=> [:cat :string [:maybe :map] :boolean] :any]}
  record-verdict!
  "Write upgrade `id`'s verdict: `result`, what a landing reads back, where one asked, and then the
   exit that says it is decided. Whoever follows the upgrade reads the result once the exit is
   there, and the upgrade goes on past it — the cli is replaced — so the exit is written last, and
   whole: it is moved into place, never read half written."
  [id result live?]
  (fs/create-dirs (upgrade-dir))
  (when result (spit (upgrade-file id "edn") (pr-str result)))
  (let [part (str (upgrade-file id "exit") ".part")]
    (spit part (if live? "0" "1"))
    (fs/move part (upgrade-file id "exit") {:replace-existing true :atomic-move true})))

(defn- swap-failed
  "What an upgrade whose putting of one release in place of another threw `e` came to, its words after
   `said`: refused, and to be tried again, where it never began (`release/while-swapping`), else that what
   serves is not known. Pure."
  [e said]
  (if (::release/not-begun (ex-data e))
    {:refused (ex-message e) :again? true}
    {:unrestored "unknown" :why (str said (ex-message e))}))

(defn- or-why
  "What `f` answers — nil, or why it failed — or what it threw says."
  [f]
  (try (f) (catch Exception e (or (ex-message e) (str (class e))))))

(defn- exit! "End this process with `code`." [code] (System/exit code))

(defn- made-again!
  "Where upgrade `r` stopped nothing for want of the board's data, deleted since it was made, have it made
   once more by a maker of the same upgrade `opts`, and say so: `runtime/start-maker!`'s answer. Nil, nothing
   started, where that is not why, where it was already made again (:remade), and for a landing's, whose
   making the core asks for and counts."
  [r opts {:keys [landed remade]} say]
  (when (and (:unprepared? r) (not landed) (not remade))
    (say "the board's data was deleted before the upgrade began, so it is made once more")
    (runtime/start-maker! launch/call! (assoc opts :remade true))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  upgrade-run
  "bb nido:runtime:upgrade:run :id <id> [:image sha256:<id> | :commit <c>] [:only dashboard]
   [:landed <c>] [:make true [:prepare true] | :readings <store> :from <image> :from-dashboard <image>] [:without-data true] — the upgrade itself, run in its own container (`nido.platform.runtime/start-upgrader!`):
   where no image is named, fetch nido's main and its release tags from the URL this release's image carries into the
   store on the control volume (`runtime/fetch-origin!` — never a checkout on the code volume, its
   configuration or the projects registry) and build the release image of a clean export
   (`runtime/export-origin!`) of a commit main holds — a landing's (:landed), what
   `runtime/landing-onto` says it goes onto; else :commit where main holds it; else what the clutch follows
   (`runtime/release-target`): main's tip on the mothership, the newest release tag origin holds on
   every other clutch — never main there, and nothing is upgraded where origin holds none. The
   release records the release tag naming the commit it was built from, where one does
   (`runtime/tag-naming`). With :make this is the upgrade's maker (`runtime/start-maker!`): once the image
   stands it makes what that release's readings go on from (`made`), beside the services and under no
   lock, and then starts the upgrader onto both, or, with :prepare, says what it made and stops; where
   they could not be made nothing is upgraded. Else it is the upgrader: `nido.platform.runtime/upgrade!`
   onto the image, the cli last — or, with :only dashboard, `nido.platform.runtime/upgrade-dashboard!`:
   the dashboard alone onto it, the core, intake and the cli left running. No store of the readings is
   deleted while it puts one release in place of another (`release/while-swapping`). Only the
   mothership lands: on a clutch that follows release tags a landing is refused, nothing upgraded
   [only-the-mothership-lands]. The gates are never
   the upgrade's (`gates-replace`, from the host). Every line it says, and its verdict, go to <home>/core/upgrades/<id>.log, its exit code to
   <id>.exit once decided — which is before the cli is replaced, since the person's verb follows
   the log from the cli (`follow-upgrade`)."
  [& args]
  (let [o   (opts-of args)
        id  (or (some-> (:id o) str) (fail! "an upgrade is named by :id"))
        log (upgrade-file id "log")
        _   (when (:recover o)
              ;; an upgrade cut off: put back what it set aside, and nothing else
              (let [r (release/while-swapping
                       (release/paths)
                       (fn [] (try (runtime/recover! launch/call! {:serving? core-serves? :others-serve others-serve
                                                                   :log #(do (fs/create-dirs (upgrade-dir))
                                                                             (spit log (str % "\n") :append true) (println %))})
                                   (catch Exception e {:failed (or (ex-message e) (str (class e)))}))))]
                (spit log (str (pr-str r) "\n") :append true)
                (record-verdict! id nil (not (or (:failed r) (:unserved r))))
                (exit! (if (or (:failed r) (:unserved r)) 1 0))))
        say (fn [line] (fs/create-dirs (upgrade-dir)) (spit log (str line "\n") :append true) (println line) (flush))
        landed (some-> (:landed o) str not-empty)
        make?  (some? (:make o))
        alive! #(try (fs/create-dirs (upgrade-dir)) (spit (upgrade-file id "alive") "") (catch Exception _ nil))
        _   (if make?
              ;; before its log's first line: a log with no such file is an upgrader's (`making-lost?`)
              (do (alive!)
                  (doto (Thread. ^Runnable (fn [] (loop [] (Thread/sleep 10000) (alive!) (recur))))
                    (.setDaemon true) (.start)))
              (fs/delete-if-exists (upgrade-file id "alive")))
        dashboard-only (= "dashboard" (some-> (:only o) name))
        ;; the image the core runs as this begins: what is made now is an upgrade from that one
        from   (or (some-> (:from o) str not-empty) (when make? (runtime/core-image launch/call!)))
        ;; and the one the dashboard runs, which a Surface-only landing may move while this is made
        from-dashboard (or (some-> (:from-dashboard o) str not-empty)
                           (when (and make? from) (runtime/dashboard-image launch/call! (str (System/getenv "NIDO_CLUTCH")) from)))
        decided (atom nil)
        release-name (atom nil)
        decide! (fn [r]
                  (when-not @decided
                    (reset! decided r)
                    (say (verdict-line (cond-> r dashboard-only (assoc :dashboard-only true))))
                    (record-verdict! id (when landed (landing-result landed r dashboard-only)) (boolean (:live r)))
                    ;; the person's verb reads the verdict from the cli, which is replaced next
                    (let [end (+ (System/currentTimeMillis) 20000)]
                      (loop [] (when (and (not (fs/exists? (upgrade-file id "seen"))) (< (System/currentTimeMillis) end))
                                 (Thread/sleep 250) (recur))))
                    (Thread/sleep 3000)))
        ;; the clean export the release is built from: on the control volume, which no Job or
        ;; session mounts (`runtime/export-root`)
        export (when-not (:image o)
                 (str (fs/path (if (System/getenv "NIDO_CTL_SOCKET")
                                 runtime/export-root
                                 (str (fs/create-temp-dir {:prefix "nido-export"})))
                               ;; named so nobody can tell it before it is sealed (`sealed/seal-tree!`)
                               (str id "-" (random-uuid)))))
        drop-export! #(when export (try (fs/delete-tree export {:force true}) (catch Exception _ nil)))
        ;; `again?`: for what says nothing of the release — the network, the machine — and may be gone at
        ;; the next try of a landing's (`landing-result`)
        refuse! (fn [why & [again?]]
                  (drop-export!)
                  (decide! (cond-> {:refused (str why ", so nothing is upgraded")}
                             again? (assoc :again? true)))
                  (exit! 1))
        _ (when (and make? (nil? from))
            (refuse! "the image the core runs could not be read" true))
        ;; the commit the release is built from: one nido's main holds, as fetched from the URL
        ;; this image carries into the control volume's store — nothing a Job can write. Without a
        ;; landing or :commit it is what the clutch follows (`runtime/release-target`): main's tip
        ;; on the mothership, the newest release tag origin holds on every other clutch, never main
        followed (atom nil)
        target (when export
                 (say (str "fetching nido's main and its release tags from " (runtime/origin-url) " into " runtime/origin-store))
                 (when-let [why (or-why #(runtime/fetch-origin! launch/call!))] (refuse! why true))
                 (when (and landed (runtime/follows-releases? (clutch/current)))
                   (refuse! "only the mothership lands: this clutch follows nido's release tags, never main"))
                 (let [tip (runtime/origin-commit launch/call! nil)
                       c   (cond landed (let [{:keys [commit unread]} (runtime/origin-reading launch/call! landed)
                                              unread (or unread (when commit (runtime/landing-unread launch/call! landed dashboard-only)))]
                                          (when unread (refuse! unread true))
                                          ;; somebody may have put what serves past it since it was asked for
                                          (when (and commit (runtime/landing-served? launch/call! landed (boolean dashboard-only)))
                                            (drop-export!)
                                            (say "what serves holds the landing already: nothing is built or moved")
                                            (record-verdict! id {:already landed} true)
                                            (exit! 0))
                                          (when commit
                                            (or (runtime/landing-onto launch/call! landed dashboard-only)
                                                (refuse! "whether what serves runs a release past the landing could not be read" true))))
                                 (:commit o) (runtime/origin-commit launch/call! (str (:commit o)))
                                 :else (let [t (runtime/release-target launch/call! (runtime/follows-releases? (clutch/current)))]
                                         (when-let [why (:refused t)] (refuse! why))
                                         (reset! followed (:target t))
                                         (:commit t)))]
                   (or c (refuse! (cond (nil? tip) "nido's main could not be read"
                                        landed (str "nido's main does not hold the landing " landed)
                                        :else (str "nido's main does not hold " (:commit o)
                                                   " (an unlanded tree: build it with nido:runtime:image:build"
                                                   " and upgrade onto its :image sha256:<id>)"))
                                  (nil? tip)))))
        release-tag (when target (runtime/tag-naming launch/call! target))
        _ (when target
            (say (str "exporting " (subs target 0 12) " ("
                      (if (and @followed (not= "main@origin" @followed)) (str "the release " @followed) "nido's main")
                      (when (and landed (not (str/starts-with? target landed))) (str ", holding the landing " landed))
                      (when (and release-tag (not= release-tag @followed)) (str ", released as " release-tag))
                      ")"))
            (when-let [why (or-why #(runtime/export-origin! launch/call! target export))] (refuse! why true)))
        image (or (some-> (:image o) str)
                  (let [_ (say (str "building the release image of " (subs target 0 12)))
                        lines (atom [])
                        ;; under no lock, and given back before anything else is waited for
                        r (with-room "the release image's build" room-wait-ms (if landed :unit :person) say
                            #(launch/call! (cond-> ["bb" "--config" "/opt/nido/src/bb.edn" "nido:runtime:image:build"
                                                    ":dir" export ":commit" (subs target 0 12)]
                                             release-tag (into [":tag" release-tag]))
                                           {:timeout-ms 3600000 :err :out
                                            :on-line (fn [l] (swap! lines conj l) (say (str "  " l)) nil)}))
                        _ (drop-export!)
                        _ (when-let [why (or (:no-room r) (:never-fits r))]
                            (decide! (cond-> (no-room why {:landed landed :dashboard-only dashboard-only :commit (subs target 0 12)})
                                       ;; what no wait would admit is a try, so it comes to an end
                                       (:never-fits r) (-> (dissoc :no-room?) (assoc :again? true))))
                            (exit! 1))
                        ;; the pinned image the build made (`image-build`), else its tag
                        built (some #(let [[_ tag pin] (re-find #"^built (nido:\S+)(?: as ((?:nido@)?sha256:[0-9a-f]{64}))?" %)]
                                       (or pin tag)) @lines)
                        _ (reset! release-name (some #(second (re-find #"^built nido:(\S+)" %)) @lines))]
                    (when-not (and (= 0 (:exit r)) built)
                      (decide! (cond-> {:refused (str "the release image did not build: " (build-refusal r @lines))}
                                 (not (own-step-failed? @lines)) (assoc :again? true)))
                      (exit! 1))
                    built))
        release-named (or @release-name (some-> (:release o) str))
        ps  (release/paths)
        _   (when make?
              (let [pinned (or (runtime/pin-image launch/call! image)
                               (do (decide! {:refused (str "there is no image " image " to upgrade onto") :again? true}) (exit! 1)))
                    _ (say (str "preparing the board's data for release " (or release-named (runtime/tag-of pinned))
                                " · the current release goes on until it is ready"))
                    {:keys [ready failed again? stood?] why :no-room} (made id pinned release-named (if landed :unit :person) say)]
                (cond
                  why (decide! (no-room why {:landed landed :image pinned}))
                  ;; a person may have put the services onto it while its data was being made
                  (and failed landed
                       (runtime/landing-served? launch/call! landed false
                                                (:rev (try (edn/read-string (slurp (:release-file ps))) (catch Exception _ nil)))))
                  (do (say "the services run it already: no data is made for it")
                      (record-verdict! id {:already landed} true)
                      (exit! 0))
                  failed
                  (decide! (cond-> {:refused (str "the board's data could not be prepared: " failed)} again? (assoc :again? true)))
                  (:prepare o)
                  (do (say (str "prepared: the board's data for " (subs landed 0 (min 12 (count landed))) " is ready"))
                      (record-verdict! id (cond-> {:prepared landed :onto (or target landed) :image pinned :release release-named :groups ready}
                                            stood? (assoc :stood? true))
                                       true))
                  :else
                  (let [r (runtime/start-upgrader! launch/call! (cond-> {:id id :image pinned :release release-named :from from
                                                                   :from-dashboard from-dashboard :remade (:remade o)}
                                                                  ready (assoc :readings ready)))]
                    (if (:started r)
                      (say "the board's data is ready · starting the upgrade")
                      (decide! {:refused (:refused r) :again? true}))))
                (exit! (if (or @decided failed) 1 0))))
        readings (when-let [g (some-> (:readings o) str not-empty)]
                   ;; one that stands among the running release's stores is that release's too
                   (let [shared? (fs/exists? (fs/path (:core ps) "readings" (str g ".whole")))]
                     {:stands? #(release/readings-stand? ps g)
                      :why     #(release/readings-refusal (assoc ps :rev %) release/upgrade-timeout-ms)
                      :forget! #(when-not shared? (release/forget-readings! ps g))}))
        r (if dashboard-only
            (try (release/while-swapping
                  ps #(runtime/upgrade-dashboard! launch/call! {:id id :image image :release release-named
                                                                :dashboard-serves dashboard-serves :log say}))
                 (catch Exception e (swap-failed e "the dashboard's move failed: ")))
            (try (release/while-swapping
                  ps #(runtime/upgrade! launch/call! (cond-> {:id id :image image :release release-named
                                                              :serving? core-serves? :others-serve others-serve
                                                              :log say :before-cli decide!}
                                                       from (assoc :from from)
                                                       from-dashboard (assoc :from-dashboard from-dashboard)
                                                       readings (assoc :readings readings))))
                 (catch Exception e (swap-failed e "the upgrade failed: "))))
        ;; deleted between its making and now, nothing stopped: made once more. A landing's is the core's to
        ;; have made again, which counts how often it was
        again (made-again! r {:id id :image image :release release-named :from from :from-dashboard from-dashboard}
                           {:landed landed :remade (:remade o)} say)]
    (when (:started again) (exit! 0))
    (decide! r)
    (when-let [c (:cli r)] (say (str "cli: " c)))
    (exit! (if (:live r) 0 1))))

(defn- follow-log
  "Print what upgrade `id`, made first where `made?`, says until its verdict, within `wait-ms`: the exit code."
  [id wait-ms made?]
  (let [log (upgrade-file id "log") ex (upgrade-file id "exit")
        since (System/currentTimeMillis)
        end (+ since wait-ms)]
    (loop [printed 0]
      (let [text (if (fs/exists? log) (slurp log) "")
            done (fs/exists? ex)]
        (when (> (count text) printed) (print (subs text printed)) (flush))
        (cond
          done (do (spit (upgrade-file id "seen") "") (parse-long (str/trim (slurp ex))))
          (> (System/currentTimeMillis) end) (do (println (str "core upgrade FAILED — no verdict within " (quot wait-ms 60000) " minutes; read " log)) 1)
          (and made? (making-lost? id since)) (do (println "core upgrade REFUSED — what it goes onto was being made, and its maker ended without a word"
                                         "— nothing was stopped; run it again") 1)
          :else (do (Thread/sleep 500) (recur (count text))))))))

(defn ^{:malli/schema [:=> [:cat :map] :int]}
  follow-upgrade
  "Begin an upgrade of the clutch this process runs in — through the core where this process
   reaches no runtime, else itself — onto `opts` {:image sha256:<id>}, an image the person resolved
   on their side, else the release built from a clean export of nido's main ({:commit} where main
   holds it, else what the clutch follows — main's tip on the mothership, the newest release tag
   elsewhere: `upgrade-run`) — the whole clutch, or with {:only :dashboard} the
   dashboard alone — and print what it says until its verdict: the exit code. The board's data is made
   first, while the current release goes on; with {:without-data true} it is not. What
   `bb nido:core:upgrade [:only dashboard]` runs in nido's runtime. An image named by a tag is refused here,
   before anything is asked: a tag is never resolved inside the clutch, where a build may move it."
  [{:keys [image commit only without-data]}]
  (let [id  (str (.format (java.time.format.DateTimeFormatter/ofPattern "yyyyMMdd-HHmmss") (java.time.LocalDateTime/now))
                 "-" (subs (str (random-uuid)) 0 6))
        arg (cond-> {:id id} image (assoc :image (str image)) commit (assoc :commit (str commit))
              only (assoc :only (name only))
              without-data (assoc :without-data true))
        made?   (not (or only without-data))
        ;; what the maker may take before the upgrade begins, and the upgrade; both once more where the
        ;; data was deleted between the two (`made-again!`)
        wait-ms (if made? (* 2 (+ runtime/upgrade-wait-ms runtime/make-wait-ms)) runtime/upgrade-wait-ms)
        why (runtime/upgrade-refusal arg)
        r   (cond why {:refused why}
                  (container/delegated?) (client/runtime! :upgrade arg)
                  :else (runtime/start-upgrade! launch/call! arg))]
    (cond
      (:started r) (follow-log id wait-ms made?)
      ;; the core never said: what it started meanwhile, if anything, says so in its log
      (:silent r) (if (fs/exists? (upgrade-file id "log"))
                    (follow-log id wait-ms made?)
                    (do (println (str (if only "dashboard move" "core upgrade") " FAILED — " (get-in r [:unavailable :message]))) 1))
      :else
      (do (println (verdict-line {:refused (or (:refused r) (some->> (:error r) (str (:message r) " ")) (get-in r [:unavailable :message]) (pr-str r))
                                  :dashboard-only (some? only)}))
          1))))

;; ── the clutch's credentials, carried in from the host ──────────────────────

(def ^:private carried
  "The credentials a clutch keeps that the host carries in (`secret-put`): Notion's, Slack's, the
   GitHub token every container's git reads through the image's credential helper
   (resources/runtime/nido-git-credential, from NIDO_GITHUB_TOKEN, which the core gives every Job
   and session), so a project's private dependencies resolve in the runtime, and the ssh config,
   key and known hosts the mothership's intake fetches remote outboxes with (nido.platform.phonehome);
   and, no secret, `nido-committer`: the `Name <email>` every commit in the clutch is made under."
  #{"nido-committer" "nido-notion" "nido-slack" "nido-slack-app" "nido-github"
    "nido-ssh-config" "nido-ssh-key" "nido-ssh-known-hosts"})

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  secret-put
  "bb nido:runtime:secret:put <service> — keep the value on stdin as the clutch's credential
   <service> (one of `carried`), in its file backend on the clutch's secrets volume, which only its
   core, intake, dashboard and cli mount: how the host hands one in — its Keychain, or `gh auth token` for nido-github:
   `gh auth token | docker exec -i nido-<c>-cli bb --config /opt/nido/src/bb.edn
   nido:runtime:secret:put nido-github`."
  [& args]
  (let [svc (first (remove #(str/starts-with? (str %) ":") args))]
    (when-not (carried svc) (fail! (str "a carried credential is one of " (str/join ", " (sort carried)))))
    (let [v (some-> (slurp *in*) str/trim)]
      (when (str/blank? v) (fail! "Empty value; nothing stored."))
      (when (and (= vcs-guard/identity-service svc) (empty? (vcs-guard/identity-env v)))
        (fail! "nido-committer is one line, Name <email>; nothing stored."))
      ;; an ssh file keeps its final newline: OpenSSH refuses a private key without one
      (let [r (secrets/store-secret! svc (cond-> v (str/starts-with? svc "nido-ssh-") (str "\n")))]
        (if (zero? (:exit r))
          (do (println "Stored" svc) (some-> (csession/running-before-note svc) println))
          (fail! "not stored:" (:err r)))))))
