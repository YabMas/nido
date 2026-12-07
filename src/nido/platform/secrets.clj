(ns nido.platform.secrets
  "Named credentials — the Notion and Slack tokens — kept where the host keeps such things, each
   belonging to the clutch this process acts for.

   On macOS that is the login Keychain, as a generic password under the user's account whose
   service name carries the clutch's name and home — <service>@<clutch>@<home> — so one clutch's
   credential never answers for another's, in this machine directory or any other. On a host without one (Linux) it is one file per service under the
   clutch's home's secrets/, readable by its owner alone: the directory is 0700 and each file 0600,
   written so no other mode is ever on disk. On a machine not yet adopted the legacy home keeps
   today's items, named by the service alone; adopt-legacy-secrets! moves them to the mothership's."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [nido.platform.clutch :as clutch]
   [nido.platform.core :as core]
   [nido.platform.launch :as launch]))

(def ^:private security-ms
  "The deadline of one `security` (or `whoami`) call."
  30000)

(defn ^{:malli/schema [:=> [:cat :any] :map]}
  sh!
  "Wrapped shell-out so tests can stub the `security` calls."
  [args]
  (launch/sh! {:timeout-ms security-ms} args))

(defn ^{:malli/schema [:=> [:cat] :boolean]}
  keychain?
  "True on macOS, where `security` and the login Keychain exist."
  []
  (str/starts-with? (str/lower-case (System/getProperty "os.name" "")) "mac"))

(defn- whoami []
  (str/trim (:out (launch/sh! {:timeout-ms security-ms} "whoami"))))

(defn- secrets-dir [] (str (fs/path (core/nido-root) "secrets")))

(defn- secret-file [service] (str (fs/path (secrets-dir) service)))

(defn- item-name
  "The Keychain service name of the current clutch's credential `service`:
   <service>@<clutch>@<home>, or `service` itself for the legacy home. A clutch's name is unique
   only in its machine directory, and the login Keychain is the user's across all of them — a test
   run's machine directory registers `t` beside whatever the person's does — so the item carries
   the clutch's home too, <machine directory>/homes/<name>, which names one clutch on the machine —
   canonical, so two spellings of one home (a NIDO_MACHINE through a link) are one item."
  [service]
  (let [[tag c] (clutch/current)]
    (case tag
      :clutch  (str service "@" (:name c) "@" (fs/canonicalize (:home c)))
      :legacy  service
      :refused (throw (ex-info (:why c) (assoc c :refused :no-clutch))))))

(defn- keychain-read [item]
  (let [{:keys [exit out]} (sh! ["security" "find-generic-password" "-s" item "-a" (whoami) "-w"])]
    (when (zero? exit) out)))

(defn- keychain-store! [item value]
  (sh! ["security" "add-generic-password" "-s" item "-a" (whoami) "-U" "-w" value]))

(defn- trimmed [raw]
  (when raw (let [t (str/trim raw)] (when-not (str/blank? t) t))))

(def ^:private owner-only-dir  (fs/str->posix "rwx------"))
(def ^:private owner-only-file (fs/str->posix "rw-------"))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :string]]}
  read-secret
  "The current clutch's credential stored under `service`, trimmed, or nil when none is stored or
   it is blank. Never another clutch's."
  [service]
  (trimmed (if (keychain?)
             (keychain-read (item-name service))
             (let [f (secret-file service)]
               (when (fs/exists? f) (slurp f))))))

(defn ^{:malli/schema [:=> [:cat :string :string] :map]}
  store-secret!
  "Store `value` as the current clutch's credential under `service`, replacing any value already
   there. Answers {:exit :err}, as the Keychain's `security` does; a non-zero exit means nothing was
   stored."
  [service value]
  (if (keychain?)
    (keychain-store! (item-name service) value)
    (try
      (let [dir (secrets-dir)
            f   (secret-file service)
            tmp (str f ".tmp")]
        (when-not (fs/exists? dir)
          (fs/create-dirs dir {:posix-file-permissions owner-only-dir}))
        (fs/set-posix-file-permissions dir owner-only-dir)
        (fs/delete-if-exists tmp)
        (fs/create-file tmp {:posix-file-permissions owner-only-file})
        (spit tmp value)
        (fs/move tmp f {:replace-existing true :atomic-move true})
        {:exit 0 :err ""})
      (catch Exception e
        {:exit 1 :err (ex-message e)}))))

(defn ^{:malli/schema [:=> [:cat [:sequential :string]]
                       [:or [:tuple [:enum :moved] [:map [:moved [:sequential :string]]
                                                         [:failed [:map-of :string :string]]]]
                            [:tuple [:enum :refused] [:map [:why :string]]]]]}
  adopt-legacy-secrets!
  "Where there is a Keychain, move the legacy home's item of each named service — named by the
   service alone, carrying no clutch — to the item named for the mothership: store it with
   store-secret!, read it back with read-secret, and only then remove the legacy item. Answers as
   data, never by throwing: [:moved {:moved :failed}], the services moved and, for each whose copy
   failed or did not read back, why — that one keeping its legacy item while every other is moved.
   An item already moved (no legacy item left) is left, so a re-run completes a cut-off or failed
   move. Answers [:refused {:why}] unless the clutch this process acts for is the mothership: adopt
   alone calls it, in a child acting for the mothership. Elsewhere it moves nothing — the files
   moved with the home."
  [services]
  (let [[tag c] (clutch/current)]
    (cond
      (= :refused tag)
      [:refused {:why (:why c)}]

      (not (and (= :clutch tag) (:mothership? c)))
      [:refused {:why (str "adopt-legacy-secrets! runs only for the mothership, and this process acts for "
                           (if (= :legacy tag) (str "the legacy home " c) (str "clutch " (:name c))))}]

      (not (keychain?))
      [:moved {:moved [] :failed {}}]

      :else
      (let [results (vec
                     (for [service services
                           :let [legacy (trimmed (keychain-read service))]
                           :when legacy
                           :let [r (store-secret! service legacy)]]
                       (cond
                         (not (zero? (:exit r)))
                         [service (str "storing " (item-name service) " failed: " (str/trim (str (:err r))))]
                         (not= legacy (read-secret service))
                         [service (str (item-name service) " did not read back what was stored")]
                         :else
                         (let [d (sh! ["security" "delete-generic-password" "-s" service "-a" (whoami)])]
                           (if (zero? (:exit d))
                             [service nil]
                             [service (str "removing the legacy item failed: " (str/trim (str (:err d))))])))))]
        [:moved {:moved  (mapv first (remove second results))
                 :failed (into {} (filter second) results)}]))))
