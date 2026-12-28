(ns nido.platform.claude-accounts
  "The Claude accounts a clutch's containers run their agents under, by name, and which one is
   current. A container cannot read the Keychain the host's own `claude` logs in through, so each
   account's long-lived token (`claude setup-token`) is a credential of the clutch
   (`nido.platform.secrets`, service `claude-token-<account>`), and the container's agent is
   handed the current one's.

   Accounts rotate: one whose usage limit refused a call is spent until the limit resets, and one
   whose token was refused is spent until a person adds it again. The current account is the first
   unspent one, the person's choice first and then the order they were added in, so a spent
   account hands over to the next by itself and takes over again once it resets.

   The list, the current choice and what is spent live in `<home>/claude-accounts.edn`; no token
   is ever written there. It is read and written by several processes at once — the core marking
   an account spent, a person's verb adding one — each change made under an OS file lock on
   `<home>/claude-accounts.edn.lock` (the kernel's, so it holds between containers sharing the home
   volume and is released when its holder ends) and written through a temporary file of its own.

   A Job or a session never reads a token: it reaches no secrets. It names the account it runs
   under (NIDO_CLAUDE_ACCOUNT), and the core hands that account's token to its container by env
   when it starts it (`nido.platform.enclosure.container`).

   HIDES where the tokens are kept and the rotation rule."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [nido.platform.core :as core]
            [nido.platform.secrets :as secrets]))

(defn- state-file [] (str (fs/path (core/nido-root) "claude-accounts.edn")))

(defn- service [account] (str "claude-token-" account))

(defn- read-state
  "What the state file says; no account where there is no such file. Throws, naming it and the way
   out, where it is there and cannot be read or is no such list: read as empty, the next change
   would be written over the accounts it holds."
  []
  (let [f (state-file)
        damaged (fn [why e]
                  (ex-info (str "the list of Claude accounts, " f ", is there but " why
                                " — repair it, or move it aside and add each account again"
                                " (`nido container:token:add <account>`)")
                           {:reason :claude-accounts-unreadable :file f} e))
        st (try (edn/read-string (String. ^bytes (fs/read-all-bytes f) "UTF-8"))
                (catch java.nio.file.NoSuchFileException _ {})
                (catch Exception e (throw (damaged (str "could not be read (" (or (ex-message e) (class e)) ")") e))))]
    (when-not (and (map? st) (sequential? (:accounts st [])) (map? (:spent st {})))
      (throw (damaged "holds no list of accounts" nil)))
    (merge {:accounts [] :current nil :spent {}} st)))

(defonce ^:private lock (Object.))

(defn- write-state! [st]
  (let [f (state-file)
        tmp (str f ".tmp-" (subs (str/replace (str (random-uuid)) "-" "") 0 12))]
    (fs/create-dirs (fs/parent f))
    (try (spit tmp (pr-str st))
         (fs/move tmp f {:replace-existing true :atomic-move true})
         (finally (fs/delete-if-exists tmp)))
    st))

(defn- update-state!
  "Apply `f` to the state read and write what it answers, holding this process's monitor and the
   OS file lock beside the state file — so a change made by another process (the core's spent mark,
   a person's added account) is never read before it is written and lost."
  [f & args]
  (locking lock
    (let [lf (str (state-file) ".lock")]
      (fs/create-dirs (fs/parent lf))
      (with-open [ch (java.nio.channels.FileChannel/open
                      (.toPath (java.io.File. lf))
                      ^"[Ljava.nio.file.OpenOption;"
                      (into-array java.nio.file.OpenOption
                                  [java.nio.file.StandardOpenOption/CREATE
                                   java.nio.file.StandardOpenOption/WRITE]))]
        ;; released when the channel closes
        (.lock ch)
        (write-state! (apply f (read-state) args))))))

(def ^:private account-name #"[A-Za-z0-9][A-Za-z0-9._-]{0,63}")

(defn ^{:malli/schema [:=> [:cat :string :string] [:or [:map [:added :string]] [:map [:refused :string]]]]}
  add!
  "Keep `token` as account `account`'s, whitespace trimmed — a token with a stray newline is
   refused by the API as a bad bearer — and list the account, last; it becomes current where none
   is. Adding an account again replaces its token and clears its being spent. Throws, no token
   stored, where the list is there and could not be read."
  [account token]
  (let [t (str/trim (str token))]
    (cond
      (not (re-matches account-name (str account)))
      {:refused (str "an account name is letters, digits, '.', '_' or '-': " (pr-str account))}
      (str/blank? t) {:refused "the token is empty"}
      (re-find #"\s" t) {:refused "the token holds whitespace inside it"}
      :else
      (let [_ (read-state)
            {:keys [exit err]} (secrets/store-secret! (service account) t)]
        (if-not (zero? exit)
          {:refused (str "could not store the token: " err)}
          (do (update-state! (fn [st]
                               (-> st
                                   (update :accounts #(if (some #{account} %) % (conj (vec %) account)))
                                   (update :current #(or % account))
                                   (update :spent dissoc account))))
              {:added account}))))))

(defn ^{:malli/schema [:=> [:cat :string] [:or [:map [:removed :string]] [:map [:refused :string]]]]}
  remove!
  "Stop listing account `account` and forget its token."
  [account]
  (if-not (some #{account} (:accounts (read-state)))
    {:refused (str "no account " account)}
    (let [{:keys [exit err]} (secrets/delete-secret! (service account))]
      (if-not (zero? exit)
        {:refused (str "could not forget the token: " err)}
        (do (update-state! (fn [st]
                             (-> st
                                 (update :accounts #(vec (remove #{account} %)))
                                 (update :current #(when-not (= % account) %))
                                 (update :spent dissoc account))))
            {:removed account})))))

(defn ^{:malli/schema [:=> [:cat :string] [:or [:map [:current :string]] [:map [:refused :string]]]]}
  use!
  "Make account `account` the person's choice, its being spent cleared."
  [account]
  (if-not (some #{account} (:accounts (read-state)))
    {:refused (str "no account " account)}
    (do (update-state! #(-> % (assoc :current account) (update :spent dissoc account)))
        {:current account})))

(defn- spent? [st account now]
  (when-let [{:keys [until]} (get-in st [:spent account])]
    (or (nil? until) (> until now))))

(defn- pick [st now]
  (let [order (cons (:current st) (:accounts st))]
    (first (filter #(and % (some #{%} (:accounts st)) (not (spent? st % now))) order))))

(defn ^{:malli/schema [:=> [:cat :int] [:maybe [:map [:account :string] [:token {:optional true} :string]]]]}
  for-call
  "The account a container's agent runs under at `now`: the person's choice unless it is spent,
   else the first unspent account in the order they were added — with its token where this process
   reaches the clutch's secrets (the core, which starts every Job's container); nil where none is
   listed or all are spent. A process that reaches no secrets names the account alone, and the core
   hands its token to the container it starts (`token-of`). Throws where the token is there and could
   not be read: that is no spent account, and no other is taken for it."
  [now]
  (let [st (read-state)]
    (when-let [a (pick st now)]
      (if-let [t (secrets/read-secret (service a))]
        {:account a :token t}
        {:account a}))))

(defn ^{:malli/schema [:=> [:cat [:maybe :string]] [:maybe :string]]}
  token-of
  "Listed account `account`'s token, where this process reaches the clutch's secrets; nil for an
   account not listed, or with none. Throws where it could not be read."
  [account]
  (when (some #{account} (:accounts (read-state)))
    (secrets/read-secret (service account))))

(defn ^{:malli/schema [:=> [:cat :string [:maybe :int] :string] :nil]}
  spent!
  "Mark account `account` spent until `until` (epoch ms; nil until a person adds or picks it
   again), because of `why`; the next call goes to the next unspent account."
  [account until why]
  (update-state! #(assoc-in % [:spent account] {:until until :why why :at (System/currentTimeMillis)}))
  nil)

(defn ^{:malli/schema [:=> [:cat :int] [:sequential :map]]}
  listing
  "Every listed account at `now`, in order: its name, whether it is the person's choice, whether
   a call now would go to it, and while it is spent, until when and why."
  [now]
  (let [st (read-state) chosen (pick st now)]
    (vec (for [a (:accounts st)]
           (cond-> {:account a :current? (= a (:current st)) :in-use? (= a chosen)}
             (spent? st a now) (assoc :spent (get-in st [:spent a])))))))

(defn- token-refused?
  "Whether the API error the claude CLI itself reported (`nido.executor.claude/report-of`'s
   :api-error, read from the fields it sets on its own events) refused the account's token: a 401
   status or an authentication error."
  [{:keys [status type error]}]
  (or (= 401 status) (= "authentication_error" type) (= "authentication_failed" error)))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe [:map [:until [:maybe :int]] [:why :string]]]]}
  refusal-of
  "How a call's report says its account refused it, or nil: its usage limit, spent until the limit
   resets (an hour on when the limit names no reset), or its token, spent until a person acts. Read
   only from what the CLI itself reported — its rate-limit event and the API error it set on its own
   events (:api-error) — never from text: an answer, a tool's output or the log's last line may say
   `401 Unauthorized` about anything. A call that answered was refused nothing."
  [{:keys [status usage-limit unavailable api-error]}]
  (cond
    (= :answered status) nil
    usage-limit
    {:until (or (:resets-at-ms usage-limit) (+ (System/currentTimeMillis) 3600000))
     :why (str "usage limit" (some->> (:type usage-limit) (str " ")))}
    (= :usage-limit (:signal unavailable))
    {:until (+ (System/currentTimeMillis) 3600000) :why "usage limit"}
    (and (map? api-error) (token-refused? api-error))
    {:until nil :why "the token was refused"}))
