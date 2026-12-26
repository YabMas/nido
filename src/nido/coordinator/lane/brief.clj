(ns nido.coordinator.lane.brief
  "Put an untriaged ticket's own words on its workstream ledger when a person
   starts it, read with the clutch's stored Notion credential.

   A ticket started without triage — a pickup, an accepted proposal filed
   elsewhere — reaches its workstream with nothing on the ledger saying what was
   asked, and the session handed it gets the ticket's TITLE and nothing else:
   `/continue-ticket` reads nido's ledgers, and nothing in the chain read the
   ticket. Sessions parked on \"the title does not say what this means\" —
   which was true, and answerable in one HTTP call.

   Two properties are the point:

   - **It does not depend on the session's Notion access.** The credential is
     the one nido holds on the clutch's secrets volume; a session that reaches for `bb notion:*`
     without `NOTION_TOKEN` gets a missing-credential error and has historically
     read it as having no Notion access at all. The ledger entry is already
     there before the agent starts.
   - **An unread ticket is said to be unread.** A page or comment thread that
     could not be read answers why, so the start can refuse, rather than hand a
     session a ticket whose words nobody saw. A page that reads and holds no
     words is recorded as holding none.

   Only fires when nothing on the ledger tells the ticket yet (`owed?`). A
   promoted ticket already carries a :triage entry stating the goal, and a
   second telling of the same ticket would be a second thing to reconcile, not a
   second source."
  (:require
   [clojure.string :as str]
   [nido.notion.client :as client]
   [nido.notion.markdown :as md]))

(defn- body-markdown
  "{:text} of the page body, nil where the page holds no words, or {:unreadable why}."
  [page-id token]
  (try
    (let [text (md/blocks->markdown (client/walk-blocks page-id token {}))]
      {:text (when-not (str/blank? text) text)})
    (catch Exception e
      {:unreadable (str "the body of " page-id " could not be read: " (ex-message e))})))

(defn- comments-markdown
  "{:text} of the page's comment thread, nil where it holds none, {:text nil :forbidden? true}
   where the integration may not read comments — a permission it lacks, not a fault, and one no
   second try mends — or {:unreadable why}."
  [page-id token]
  (try
    (let [{:keys [status results error]} (client/list-comments page-id token)]
      (cond
        (= 200 status) {:text (when (seq results) (md/comments->markdown results))}
        (= 403 status) {:text nil :forbidden? true}
        :else {:unreadable (str "the comments of " page-id " could not be read: " (pr-str {:status status :error error}))}))
    (catch Exception e
      {:unreadable (str "the comments of " page-id " could not be read: " (ex-message e))})))

(def ^:private told-kinds
  "Entries that already tell a ticket on its ledger: a triage verdict or Slack proposal, an
   intake's issue, or an earlier transcription."
  #{:triage :proposed-ticket :issue :ticket})

(defn ^{:malli/schema [:=> [:cat :any] :boolean]}
  owed?
  "Whether the workstream `w`'s ledger still owes its ticket's own words: none of its entries
   tells the ticket yet. Stage choices, activation and notes are no telling, so a ledger holding
   only those still owes one."
  [w]
  (not (some #(told-kinds (:kind %)) (:entries w))))

(defn ^{:malli/schema [:=> [:cat :map :NotionToken]
                       [:or [:map {:closed true} [:brief :string]] [:map {:closed true} [:unreadable :string]]]]}
  ticket-brief
  "`ref`'s Notion page — body and comments — as the markdown of a ledger entry, {:brief md}, or
   {:unreadable why} when either could not be read. A page that reads and holds no words answers a
   brief saying so.

   The preamble says who wrote this and how faithful it is, because the entry
   sits in a ledger otherwise made of agent judgements and must not be mistaken
   for one. It is a transcription; where it and the ticket differ, the ticket
   wins, and the URL is right there."
  [{:keys [id page-id notion-page-id url title]} token]
  ;; Either key: a workstream's Notion ref carries :page-id, a ticket record
  ;; :notion-page-id.
  (let [page-id  (or page-id notion-page-id)
        missing  (cond (nil? page-id)     "the ticket names no page"
                       (str/blank? token) "nido has no Notion credential")
        body     (when-not missing (body-markdown page-id token))
        comments (when-not (or missing (:unreadable body)) (comments-markdown page-id token))]
    (if-let [why (or missing (:unreadable body) (:unreadable comments))]
      {:unreadable why}
      {:brief
       (str/join
        "\n"
        (concat
         [(str "# " (or title id "Ticket"))
          ""
          (str "_Transcribed from Notion by nido when a person started it — no "
               "triage stage read this ticket first. "
               "Rendering is partial; the ticket is authoritative._")
          ""
          (str "- **Ref:** " (or id "—"))
          (when url (str "- **Notion:** " url))
          ""
          "## Ticket body"
          ""
          (or (:text body) "_(the page holds no words)_")]
         (cond
           (:text comments)       ["" "## Comments" "" (:text comments)]
           (:forbidden? comments) ["" "_(nido may not read this page's comments)_"])))})))
