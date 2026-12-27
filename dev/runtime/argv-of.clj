;; The argv nido's own driver starts a container by — a Job's, a CI Job's, a session's or a chat's — NUL between
;; its arguments, for `xargs -0`: bb argv-of.clj <job|ci|session|chat> <clutch> <uid:gid> <image id> <worktrees> <volumes>
;; The first three run <worktrees>/s1/ask.sh; a chat's, whose program is the relay, is given the same in its place.
;; <volumes> names each of machine, code, claude and cache: left out, they would be the machine's own clutches'.
(require '[nido.boot.launcher :as launcher])
(launcher/bind!)
(require '[clojure.string :as str] '[nido.platform.chat :as chat] '[nido.platform.enclosure.container :as job] '[nido.session.container :as session])
(let [[what clutch user image dir volumes] *command-line-args*
      vs   (job/volumes volumes clutch)
      wt   (str dir "/s1")
      ask  ["sh" (str wt "/ask.sh")]
      _    (doseq [k [:machine :code :claude :cache]]
             (assert (str/starts-with? (str (get vs k)) (str "nido-" clutch "-")) (str k " is not the clutch's own: " (get vs k))))
      jobs (fn [id ci] (job/run-argv {:id id :caps {:memory 536870912 :tasks 64} :user user :clutch clutch :volumes vs :image image
                                      :network (str "nido-" clutch) :ci ci}
                                     ask {:dir wt :env {}}))]
  (print (str/join "\0" (rest (case what
    "job"     (jobs "nido-ctr-aaaaaaaaaaaaaaa1" nil)
    "ci"      (jobs "nido-ctr-aaaaaaaaaaaaaaa2" (job/ci-of clutch wt))
    "session" (session/run-argv {:clutch clutch :project "demo" :session "s1" :worktree wt :user user :volumes vs :image image :env {}
                                 :script (second ask)})
    "chat"    (let [argv (chat/run-argv {:cli "docker" :clutch clutch :user user :volumes vs :image image :source "/opt/nido/src" :env {} :names []}
                                        {:chat "setuid" :role :operator :dir wt})]
                (into (vec (take (inc (.indexOf ^java.util.List argv image)) argv)) ask))))))
  (flush))
