;; What one call of an agent that only reads is started with, by nido's own code: bb argv.clj <codex|control|claude>
;;   <prefix> <container id> <uid:gid> <image id>. Printed as JSON: the container's argv, the environment it
;; names, its stdin, and the files its adapter wants there first. "control" is codex as it was asked before its container
;; held it to reading. <prefix> names a clutch, four volumes and a network of the check's own.
(require '[nido.boot.launcher :as launcher])
(launcher/bind!)
(require '[cheshire.core :as json] '[nido.executor.claude :as claude] '[nido.executor.codex :as codex]
         '[nido.platform.enclosure.container :as job] '[nido.platform.launch :as launch])
(let [[mode prefix id user image] *command-line-args*
      reads? (not= mode "control")
      home   "/nido/machine/homes/c"
      rdir   (str home "/launch/jobs/mine%2F1/attempt-1")
      stand  {"NIDO_JOB_TOKEN" "stand-in" "GH_TOKEN" "stand-in" "NOTION_TOKEN" "stand-in" "CLAUDE_CODE_OAUTH_TOKEN" "stand-in"
              "ANTHROPIC_API_KEY" "stand-in" "ANTHROPIC_BASE_URL" (str "http://" prefix "-model:8080")
              "CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC" "1"}
      call   ((if (= mode "claude") claude/call-argv codex/call-argv)
              (cond-> {:tools :read-only :first-message "Judge." :commands ["grep"] :log-path (str home "/review/j.log")
                       :schema (json/generate-string {:type "object" :properties {:verdict {:type "string"}}
                                                      :required ["verdict"] :additionalProperties false})}
                reads? (assoc :contained? true)))
      _      (when reads? (assert (map? (:reads-only call)) (str mode "'s adapter does not say what the call writes")))
      argv   (job/run-argv
              (cond-> {:id id :caps (#'job/default-caps :job) :user user :clutch prefix :image image :network (str prefix "-net") :labels {}
                       :volumes (into {} (for [k [:machine :code :cache :claude]] [k (str prefix "-" (name k))]))}
                ;; as `job-run` hands them: the Attempt's own directory written too, the cores' sockets hidden
                reads? (assoc :reads-only (-> (:reads-only call) (update :writes conj rdir) (assoc :hide [(str home "/core")]))))
              (#'launch/wrapper-argv rdir {:lock 1 :piddir 0 :tether 0 :refusals 1 :in :file :out :kept :err :kept} id (:argv call))
              {:dir "/nido/code/w" :env (assoc stand "NIDO_HOME" home)})]
  (println (json/generate-string {:argv argv :env stand :stdin (:stdin call) :files (:files call) :rdir rdir})))
