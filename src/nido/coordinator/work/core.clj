(ns nido.coordinator.work.core
  "The work plane's view of the core: what a surface shows of coordination, as the core's feed
   delivered it, and what a person does to coordination, as a keyed command.

   A workstream is addressed in the core by `ws-key` — \"<project>/<ws-id>\" — so the core needs
   no table of projects. Which core answers is core-client's to decide: the key, the socket and
   every request come from there.

   READS. Through this process's copy of the core (`nido.core.replica`): a long-lived surface
   `follow!`s the feed into it, and every other reader brings it to the core's stamps as it reads. Nothing here reads a
   ledger file to decide what awaits a person or what runs.

   ACTS. `act!` sends one command for a person, marked as input so the writer takes it ahead of
   background commands, under a key of its own unless the caller names one (a retried click
   naming the same key is answered with the first outcome).

   IMAGES. A chat message names its images by digest. The side chat keeps what a person attached
   in a store of its own (`keep-chat-image!`); a relay copies the images it names into the core's
   (`relay-images!`) before the message naming them is sent."
  (:require [nido.coordinator.record.workstream :as cws]
            [nido.core.api :as api]
            [nido.core.client :as client]
            [nido.core.domain :as d]
            [nido.core.images :as images]
            [nido.core.release :as release]
            [nido.core.replica :as replica]
            [nido.platform.core :as platform]))

;; ── addressing ───────────────────────────────────────────────────────────────
;; Which core answers — the daemon, or an in-process one — is core-client's to decide; this
;; namespace takes its key, its socket and every request from there.

(defn ^{:malli/schema [:=> [:cat :any :string] :string]} ws-key
  "The core's name for workstream `ws-id` of `project`."
  [project ws-id]
  (client/ws-key project ws-id))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe [:tuple :string :string]]]} split-key
  "[project ws-id] of a core workstream key, or nil when it is not one."
  [k]
  (client/split-key k))

(defn ^{:malli/schema [:=> [:cat] :string]} socket
  "The socket the feed is read from: the read socket, or — with nothing answering there, a core
   from before it had one — the core's. Asked by connecting, never by the file: a process ended
   without closing leaves its socket file behind."
  []
  (let [r (client/read-socket)]
    (if (try (api/disconnect (api/connect r)) true (catch Exception _ false)) r (client/socket))))

;; ── one-shot requests ────────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :map] :any]} request!
  "Send `req` to the core through core-client and answer its reply. Throws ex-info
   {:core :unreachable}, naming the daemon, when core-client answers `Unavailable`."
  [req]
  (let [r (client/request! req)]
    (when (client/unavailable? r) (client/value! r :state))
    r))

(defn ^{:malli/schema [:=> [:cat :any :string] [:maybe :map]]} state
  "Workstream `ws-id`'s committed state in the core; a workstream the core never heard of reads
   as the state before its first event."
  [project ws-id]
  (:state (request! {:op :state :ws (ws-key project ws-id)})))

(defn ^{:malli/schema [:=> [:cat :map] :map]} committed!
  "Command outcome `o`, unless the core gave it no answer — an {:error ...}: a command that failed
   to commit, recording nothing under its key, or one not decided before the connection's timeout
   — which is thrown, so a dispatch that caused it fails and is not retired, and asks the same key
   again when it is dispatched again, answered by what the core then recorded under it. A command
   the core admitted or refused has had its answer."
  [o]
  (when (contains? o :error)
    (throw (ex-info (str "The core committed nothing: " (pr-str (:error o))) {:core :error :outcome o})))
  o)

(defn ^{:malli/schema [:=> [:cat :any :string :map [:? :map]] :map]} act!
  "Send `command` on workstream `ws-id` for a person — as a person's input, unless this process
   serves none (`client/send-in-background!`), as the intake host, which shares this with the
   surfaces, does not. Answers the outcome: {:events [...]} or
   {:refused {...}} (or {:error ...} from the socket). Options: :key, to name the act so a retry
   is answered rather than repeated. Inside a bound write key (record-workstream's
   with-write-key) the command is keyed from that key, the workstream and the write — its kind and
   the unit or ask it acts on, else the workstream — instead, and a refusal is not an answer: it
   is counted (record-workstream's refused!) and thrown, so the Lane dispatch that caused it fails,
   is not marked applied, and issues that command afresh when it is dispatched again; an {:error}
   — no answer recorded under the key — is thrown too (`committed!`), uncounted."
  ([project ws-id command] (act! project ws-id command {}))
  ([project ws-id command {:keys [key]}]
   (let [k  (ws-key project ws-id)
         ck (cws/command-key k (:command command) (or (:unit command) (:ask command) ws-id)
                             (or key (str "person/" k "/" (random-uuid))))
         o  (request! {:op :command :key (:key ck) :ws k :command command :input? true})]
     (when (and (:base ck) (contains? o :refused))
       (cws/refused! ck)
       (throw (ex-info (str "The core refused " (name (:command command)) " on " ws-id ": "
                            (pr-str (:refused o)))
                       {:ws-id ws-id :command (:command command) :outcome o})))
     ;; No answer: nothing recorded under the key yet, so the same key, uncounted, is asked
     ;; again when the dispatch that caused it is.
     (if (:base ck) (committed! o) o))))

(defn ^{:malli/schema [:=> [:cat :map] :boolean]} admitted?
  "Whether an outcome `act!` answered was admitted."
  [outcome]
  (contains? outcome :events))

;; ── following the feed ───────────────────────────────────────────────────────
;; What the feed delivers is held in the process's copy of the core (`nido.core.replica`), which
;; every reader here reads through; this namespace only says which workstream a message moves.

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] :map]} loop-position
  "Where loop stream state `st` has got, as a board row reads it: the workstream it claimed
   (:ws, a core key), its :record-count, its newest record of each kind (:newest) and whether it
   has :ended?. No record content."
  [st]
  {:ws           (get-in st [:loop :ws])
   :record-count (or (:record-count st) 0)
   :newest       (:record-newest st {})
   :ended?       (some? (:loop-end st))})

(defn- changed-workstream
  "The workstream feed message `m` moves a row of: its own stream, or the one the loop it is
   names, or nil."
  [m]
  (cond
    (client/workstream-key? (:ws m)) (:ws m)
    (client/loop-key? (:ws m))       (get-in m [:state :loop :ws])))

(defn ^{:malli/schema [:=> [:cat [:? :map]] :nil]} follow!
  "Follow the core's feed into this process's copy of the core (`replica/follow!`), on the read
   socket (`socket`). Idempotent. Options: :on-change, (fn [ws-key]) called with the workstream
   each live message moves — a loop's moves the workstream that loop claimed; :on-caught-up, (fn [])
   called once each connection's catch-up has been applied whole."
  ([] (follow! {}))
  ([{:keys [on-change on-caught-up]}]
   (replica/follow! {:socket       socket
                     :on-caught-up on-caught-up
                     :on-message   (fn [m] (when-let [ws (and on-change (changed-workstream m))]
                                             (on-change ws)))})))

(defn ^{:malli/schema [:=> [:cat :map] :map]} of-state
  "Committed state `st` as a surface reads a workstream's coordination: {:state :awaiting}."
  [st]
  {:state st :awaiting (vec (d/awaiting-person st))})

(defn ^{:malli/schema [:=> [:cat :any :string] [:maybe :map]]} held-ws
  "Workstream `ws-id`'s coordination as the core holds it (`of-state`), read through this
   process's copy of the core, or nil when the core holds no such workstream."
  [project ws-id]
  (some-> (replica/state (ws-key project ws-id)) of-state))

(defn ^{:malli/schema [:=> [:cat :any] [:map-of :string :map]]} asking
  "Every workstream of `project` a person owes a move now, as the core answers it in one request:
   {ws-id {:state :awaiting}}, the shape `of-state` reads, through this process's copy of the core
   — never a ledger. Throws ex-info
   {:core :unreachable} when no core answers, and {:core :error} when it answers an error."
  [project]
  ;; Off this process's copy of the core (`replica/project`), not the core's `:asking`, which
  ;; sent every asking state whole on every dashboard poll. The same reading as the summary's
  ;; :asking? (`d/asks-the-person?`).
  (into {}
        (for [[k st] (:states (replica/project project []))
              :let  [[_ ws-id] (split-key k)
                     awaiting (when (d/asks-the-person? st) (d/awaiting-person st))]
              :when (and ws-id awaiting)]
          [ws-id {:state st :awaiting (vec awaiting)}])))

(defn ^{:malli/schema [:=> [:cat :any] [:map-of :string [:vector :map]]]} closed-asking
  "The open asks of every workstream of `project` the core holds closed, by ws-id: what `asking`
   leaves out, since nobody is shown them. Throws as `asking` does."
  [project]
  (into {}
        (for [[k st] (:states (replica/project project []))
              :let  [[_ ws-id] (split-key k)
                     asks (when (and (:closed? st) (not (d/asks-the-person? st))) (seq (d/awaiting-person st)))]
              :when (and ws-id asks)]
          [ws-id (vec asks)])))

;; ── what a surface shows ─────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] [:maybe :map]]} activity
  "What the core is doing on held workstream `w` (`nido.core.domain/activity`), or nil."
  [{:keys [state]}]
  (some-> state d/activity))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] :boolean]} held-units?
  "Whether a person holds every open unit of held workstream `w`, and it has one."
  [{:keys [state]}]
  (let [open (filter #(= :open (:status %)) (vals (:units state)))]
    (boolean (and (seq open) (every? :held? open)))))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] [:maybe :map]]}
  failed-start
  "The open unit of core state `state` nobody holds whose session failed to start — the first by
   id — or nil: the one failed start a card describes and its Retry hands back to the core."
  [state]
  (first (filter #(and (= :open (:status %)) (not (:held? %)) (= :failed (get-in % [:session :status])))
                 (sort-by :id (vals (:units state))))))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] [:maybe [:enum :conductor-stopped :start-failed]]]}
  failure
  "The failure in held workstream `w` only the person clears, or nil: :conductor-stopped while
   the core holds the conductor stopped — it failed until the core asked the person — else
   :start-failed while an open unit nobody holds has a session that failed to start. Whether a
   failed start is the person's yet — the conductor still deciding on it is not — is the
   activity's to say."
  [{:keys [state]}]
  (cond
    (:conductor-stopped? state) :conductor-stopped
    (failed-start state) :start-failed))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] [:maybe :map]]} position
  "Where held workstream `w` stands by its coordination, for a workstream whose ledger records none
   of the work: {:at :core-asking} — the next move the person's — while an ask awaits them,
   {:at :core-under-way} once a unit's turn has run, else nil. A unit turn records its outcome in
   the core and writes no record of the arc, so the ledger alone reads such a workstream as never
   started."
  [{:keys [state] :as w}]
  (let [a (activity w)]
    (cond
      (:closed? state)          nil
      (= :asking (:kind a))     {:at :core-asking :next {:stage :answer-ask :mode :human}}
      (or (and a (not (:rebase? a)))
          (some #(and (:unit %) (not (d/core-rebase? %))) (vals (:jobs state)))) {:at :core-under-way})))

(defn ^{:malli/schema [:=> [:cat :map] [:vector :map]]} open-asks
  "Every ask awaiting the person across held map `h`: [{:project :ws-id :ask}], oldest workstream
   key first."
  [h]
  (vec (for [[k {:keys [awaiting]}] (sort-by key h)
             :let [[project ws-id] (split-key k)]
             :when project
             a (sort-by :id awaiting)]
         {:project project :ws-id ws-id :ask a})))

(defn- chat-images-root
  "Where the side chat keeps the images a person attached: outside the core, which holds only the
   images a relay passed on."
  []
  (str (platform/nido-home) "/chats/images"))

(defn ^{:malli/schema [:=> [:cat :map] [:or :string :map]]} keep-chat-image!
  "Keep `image` — {:mime :data :digest}, as the chat host's `parse-image` made it — in the side
   chat's own image store, outside the core, so a relay can pass it on later; answer its digest, or
   the store's refusal ({:refused :digest-mismatch :digest})."
  [image]
  (images/put! (chat-images-root) image))

(defn ^{:malli/schema [:=> [:cat [:sequential :string]] [:map [:gone [:vector :string]]]]} relay-images!
  "Copy the images the side chat keeps by `digests` into the core's image store, for one message to
   the conductor to name — all of them or none: answers {:gone [digest …]}, the ones the side chat
   does not keep whole, and copies nothing while there is one. The core's store so never comes to
   hold an image of a relay that was refused for another."
  [digests]
  (let [root (chat-images-root)
        read (mapv (juxt identity #(images/fetch root %)) digests)
        gone (into [] (keep (fn [[d img]] (when-not (and img (images/whole? img)) d))) read)]
    (when (empty? gone)
      (doseq [[_ img] read] (images/put! (:images (release/paths)) img)))
    {:gone gone}))

