;; verify-clutch (r6 decision 3): publish a stand-in landing from the dashboard's container exactly
;; as the change bar's Publish does — session-change's publish!, handed the dashboard's own runner of
;; the :publish Job (`nido.ui.chat-change/landing-job`) — the landing replaced by a script that says
;; its first step, waits for the file VR6_GO (made once the dashboard that published it is gone and
;; another serves), then says it pushed.
;;   docker exec -e VR6_GO=<file> <clutch>-dashboard bb --config /opt/nido/src/bb.edn dev/runtime/vr6-publish.clj
;; With `say <history-file>` it is the dashboard that took its place: the conversation (a chat kept in
;; <history-file>) is told how the session's last landing went, as opening the chat does
;; (`say-owed!`), and the note is printed.
((requiring-resolve 'nido.boot.launcher/bind!))
(require '[nido.session.change :as change] '[nido.session.chat :as chat] '[nido.ui.chat-change :as cc])

(let [[mode hist] *command-line-args*]
  (if (= "say" mode)
    (let [c {:project "verify" :session "r6" :name "verify" :history-file hist}]
      (#'cc/say-owed! {:project "verify" :session "r6" :chat c})
      (doseq [i (:items (chat/transcript c)) :when (= :note (:kind i))] (println (:text i))))
    (let [orig @#'change/landing-job-argv
          go   (System/getenv "VR6_GO")]
      (with-redefs [change/worktree (fn [_ _] "/nido/code")
                    change/landing-job-argv
                    (fn [env _ log]
                      (orig env ["sh" "-c" (str "echo 'land · a stand-in landing runs in its own container'; "
                                            "until [ -e " go " ]; do sleep 1; done; "
                                            "echo 'land pushed · 0123456789abcdef'; "
                                            "echo 'land ok · 0123456789ab is on main'")]
                            log))]
        (prn (change/publish! "verify" "r6" "0123456789abcdef" println (#'cc/landing-job)))))))
