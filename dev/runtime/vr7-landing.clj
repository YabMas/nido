;; verify-clutch (r7 decision 5): a published landing the core ends — here its budget runs out while
;; the stand-in landing never ends — has the end the core holds of it recorded in the publish's kept output
;; (`nido.session.change/record-job-end!`), and a dashboard on which the chat is open tells the conversation within
;; seconds, without the chat being opened again (`nido.ui.chat-change` watcher).
;;   watch <history-file>  (run first, in the background) — the chat open on this dashboard: registered
;;                         once, then the process waits, up to 240s, for a note to reach the
;;                         conversation, printing it
;;   publish               — publish the stand-in landing as the change bar does, under a 20s budget
((requiring-resolve 'nido.boot.launcher/bind!))
(require '[nido.session.change :as change] '[nido.session.chat :as chat] '[nido.ui.chat-change :as cc])

(def project "verify")
(def session "r7c")

(let [[mode hist] *command-line-args*]
  (case mode
    "watch"
    (let [c    {:project project :session session :name "verify" :history-file hist}
          desk {:project project :session session :chat c}
          end  (+ (System/currentTimeMillis) 240000)]
      (cc/rejoin! desk)
      (println "watching")
      (loop []
        (let [notes (for [i (:items (chat/transcript c)) :when (= :note (:kind i))] (:text i))]
          (cond (seq notes) (do (doseq [n notes] (println n))
                                ;; the note reaches the history file from the watcher's own thread
                                ;; (chat/note! → keep-history!), a daemon this process's exit would
                                ;; cut short: stay until the file holds it, as a dashboard does
                                (loop [i 0]
                                  (when (and (< i 30)
                                             (not (clojure.string/includes? (str (try (slurp hist) (catch Exception _ ""))) "Whether this landing published is not known")))
                                    (Thread/sleep 1000) (recur (inc i)))))
                (< (System/currentTimeMillis) end) (do (Thread/sleep 1000) (recur))
                :else (println "no note within 240s")))))
    "publish"
    (let [orig @#'change/landing-job-argv]
      (with-redefs-fn {#'change/worktree (fn [_ _] "/nido/code")
                       #'cc/landing-budget "20s"
                       #'change/landing-job-argv
                       (fn [env _ log]
                         (orig env ["sh" "-c" "echo 'land · a stand-in landing that never ends'; sleep 3600"] log))}
        #(prn (change/publish! project session "0123456789abcdef" println (#'cc/landing-job)))))))
