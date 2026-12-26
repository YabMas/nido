(ns tasks.nido-slack
  "Bb task entry points for Slack auth + write actions. The token is an
   xoxb- bot token (reactions:read, channels:history, groups:history, users:read,
   chat:write), read in every conversation a person has added the bot to; the
   app-level xapp- token (connections:write) opens the Socket Mode connection."
  (:require
   [clojure.string :as str]
   [nido.slack.client :as slack]
   [nido.slack.socket :as socket]
   [nido.platform.task-args :as task-args]))

(def ^:private react-raw-keys
  "Kwarg keys for `react` whose values must be passed through verbatim. Slack
   timestamps (`:ts`) look like `1718000000.000123` — read-string would parse
   that as a double, and `(str ...)` on the double renders scientific
   notation and drops trailing-zero microseconds, corrupting the value so it
   never matches the real Slack message ts."
  #{:ts})

(def ^:private reply-raw-keys
  "Kwarg keys for `reply` whose values must be passed through verbatim.
   `:thread-ts` is a Slack timestamp — corrupted by read-string the same way
   as `react`'s `:ts` (see `react-raw-keys`). `:text` may contain
   EDN-significant characters (e.g. punctuation, `[...]`) that read-string
   would otherwise mangle."
  #{:thread-ts :text})

(defn- already-reacted?
  "Slack's response to re-reacting a message it already reacted to. Benign
   and idempotent from our POV — not a real failure."
  [res]
  (= "already_reacted" (:detail res)))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  auth-set
  "bb nido:slack:auth:set — read a bot token from stdin, keep as the clutch's credential (nido.platform.secrets: its secrets volume in nido's runtime).
   Stdin is echoed (Babashka can't trivially disable terminal echo); the user
   should clear their terminal scrollback after running this."
  [& _args]
  (println "Paste your Slack bot token (xoxb-...) (input is echoed; clear terminal afterwards):")
  (let [token (read-line)]
    (cond
      (or (nil? token) (str/blank? token))
      (do (println "Empty token; aborted.") (System/exit 1))

      :else
      (let [{:keys [exit err]} (slack/keychain-set! token)]
        (if (zero? exit)
          (println "Token stored. Run `bb nido:slack:auth:check` to verify, then restart intake, which reads it at its start: `docker restart nido-<clutch>-intake` on the runtime's host.")
          (do (println "security failed (exit" exit ").")
              (println err)
              (System/exit exit)))))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  auth-check
  "bb nido:slack:auth:check — print whether the clutch keeps a token."
  [& _args]
  (let [token (slack/keychain-token)]
    (cond
      (nil? token)
      (do (println "No Slack token in the clutch's secrets. Run `bb nido:slack:auth:set`.")
          (System/exit 1))

      (str/blank? token)
      (do (println "Stored credential is empty.") (System/exit 1))

      :else
      (println "Slack token present in the clutch's secrets (length" (count token) ")."))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  app-auth-set
  "bb nido:slack:app-auth:set — read an app-level token from stdin, keep as the clutch's credential (nido.platform.secrets: its secrets volume in nido's runtime).
   The token (xapp-, scope connections:write) opens the Socket Mode connection the :slack-events
   source holds. Stdin is echoed; clear the terminal scrollback afterwards."
  [& _args]
  (println "Paste your Slack app-level token (xapp-...) (input is echoed; clear terminal afterwards):")
  (let [token (read-line)]
    (if (or (nil? token) (str/blank? token))
      (do (println "Empty token; aborted.") (System/exit 1))
      (let [{:keys [exit err]} (socket/app-token-set! token)]
        (if (zero? exit)
          (println "App token stored. Run `bb nido:slack:app-auth:check` to verify, then restart intake, which reads it at its start: `docker restart nido-<clutch>-intake` on the runtime's host.")
          (do (println "security failed (exit" exit ").")
              (println err)
              (System/exit exit)))))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  app-auth-check
  "bb nido:slack:app-auth:check — print whether the clutch keeps an app-level token."
  [& _args]
  (let [token (socket/app-token)]
    (if (str/blank? token)
      (do (println "No Slack app-level token in the clutch's secrets. Run `bb nido:slack:app-auth:set`.")
          (System/exit 1))
      (println "Slack app-level token present in the clutch's secrets (length" (count token) ")."))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  react
  "bb nido:slack:react :channel <C> :ts <ts> [:name eyes]"
  [& args]
  (let [[_ o]   (task-args/split-args args react-raw-keys)
        channel (str (:channel o))
        ts      (str (:ts o))
        name    (str (or (:name o) "eyes"))
        res     (slack/add-reaction channel ts (slack/keychain-token) name)]
    (cond
      (:ok res)
      (println "reacted" name "on" channel ts)

      (already-reacted? res)
      (println "already reacted (benign):" channel ts)

      :else
      (do (binding [*out* *err*] (println "slack react failed:" res)) (System/exit 1)))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  reply
  "bb nido:slack:reply :channel <C> :thread-ts <ts> :text \"...\""
  [& args]
  (let [[_ o]      (task-args/split-args args reply-raw-keys)
        channel    (str (:channel o))
        thread-ts  (str (:thread-ts o))
        text       (str (:text o))
        res        (slack/post-message channel (slack/keychain-token)
                                       {:text text :thread-ts thread-ts})]
    (if (:ok res)
      (println "replied on" channel thread-ts)
      (do (binding [*out* *err*] (println "slack reply failed:" res)) (System/exit 1)))))
