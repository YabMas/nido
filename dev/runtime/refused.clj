;; Whether an account's own refusal is why a review's agents gave no answer: read from what each
;; agent's program reported in the log nido kept of it, as nido itself reads it, never from its text.
;;
;;   bb --config <nido>/bb.edn dev/runtime/refused.clj <directory of the reviews> <since: epoch seconds>
;;
;; Reads every launch log below the directory written since. A launch another agent stood in for is
;; judged by the stand-in's log. Exits 0, saying who refused and why, where at least one launch gave
;; no answer and an account refused every one that gave none; 1 otherwise, saying what each says.
(require '[babashka.fs :as fs]
         '[clojure.string :as str]
         '[nido.executor.claude :as claude]
         '[nido.executor.codex :as codex]
         '[nido.platform.claude-accounts :as accounts])

(defn outcome
  "[answered? why-refused what-it-said] of the launch whose log is `f`."
  [f]
  (let [path (str f)
        c    (claude/read-call path)]
    ;; only claude's stream names a conversation by its first event
    (if (:session-id c)
      [(= :answered (:status c)) (some->> (accounts/refusal-of c) :why (str "Claude: ")) (:last-line c)]
      (let [x (codex/read-call path)]
        [(= :answered (:status x))
         (when (#{:usage-limit :unauthorized} (:signal (:unavailable x)))
           (str "Codex: " (name (:signal (:unavailable x)))))
         (:last-line x)]))))

(let [[dir since] *command-line-args*
      since-ms (* 1000 (parse-long since))
      stem   #(str/replace (str %) #"(-claude|-codex)?\.log$" "")
      logs   (->> (when (fs/directory? dir) (fs/glob dir "**.log"))
                  (filter #(<= since-ms (fs/file-time->millis (fs/last-modified-time %)))))
      ;; a stand-in's log is named after the one it stood in for, and longer
      finals (for [[_ fs*] (group-by stem logs)] (last (sort-by (comp count str) fs*)))
      silent (vec (for [f finals :let [[answered? refused said] (outcome f)] :when (not answered?)]
                    {:log (str (fs/file-name f)) :refused refused :said said}))]
  (if (and (seq silent) (every? :refused silent))
    (println (str/join "; " (distinct (map :refused silent))))
    (do (println (str (count finals) " launch(es) since, " (count silent) " unanswered"
                      (when-let [s (seq (remove :refused silent))]
                        (str ", no account refusing: "
                             (str/join "; " (map #(str (:log %) " — " (subs (str (:said %)) 0 (min 160 (count (str (:said %)))))) s))))))
        (System/exit 1))))
