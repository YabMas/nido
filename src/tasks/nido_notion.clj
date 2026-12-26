(ns tasks.nido-notion
  "Bb task entry points for Notion auth (Stage 5). Recommended token type is
   a Notion Personal Access Token (PAT) — created in the Developer Portal,
   inherits the creator's read access without per-database Connection approval."
  (:require
   [clojure.string :as str]
   [nido.notion.client :as notion]
   [nido.session.container :as csession]))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  auth-set
  "bb nido:notion:auth:set — read a token from stdin, keep as the clutch's credential (nido.platform.secrets: its secrets volume in nido's runtime).
   Stdin is echoed (Babashka can't trivially disable terminal echo); the user
   should clear their terminal scrollback after running this."
  [& _args]
  (println "Paste your Notion Personal Access Token (input is echoed; clear terminal afterwards):")
  (let [token (read-line)]
    (cond
      (or (nil? token) (str/blank? token))
      (do (println "Empty token; aborted.") (System/exit 1))

      :else
      (let [{:keys [exit err]} (notion/keychain-set! token)]
        (if (zero? exit)
          (do (println "Token stored. Run `bb nido:notion:auth:check` to verify, then restart intake, which reads it at its start: `docker restart nido-<clutch>-intake` on the runtime's host.")
              (some-> (csession/running-before-note "nido-notion") println))
          (do (println "security failed (exit" exit ").")
              (println err)
              (System/exit exit)))))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  auth-check
  "bb nido:notion:auth:check — print whether the clutch keeps a token."
  [& _args]
  (let [token (notion/keychain-token)]
    (cond
      (nil? token)
      (do (println "No Notion token in the clutch's secrets. Run `bb nido:notion:auth:set`.")
          (System/exit 1))

      (str/blank? token)
      (do (println "Stored credential is empty.") (System/exit 1))

      :else
      (println "Notion token present in the clutch's secrets (length" (count token) ")."))))
