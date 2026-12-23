(ns canvas.session.chat
  "Self-spec: a conversation with a session's agent, and a preview of the session's code.

   Both are about one session and outlive any one request, which is why they sit here rather than
   in the dashboard: a page subscribes to a chat and frames a preview, and neither dies with it."
  (:refer-clojure :exclude [reset!])
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.integration.acp :as acp]
            [canvas.platform.kept-run :as kept-run]
            [fukan.common.typing.malli]))

(Module session-chat
  "A conversation with an agent running in a session's worktree.

   HIDES the conversation's lifetime: which adapter command, the deny list and permission mode
   it starts under, where its ACP session id is kept, when its process is started, resumed or
   stopped, when the conversation is ended, and how a change reaches whoever is watching. Where
   its agent runs has two exclusive sources: a chat carrying :dir — a directory, or a function of
   the chat giving one at each agent start — runs there, and when that source gives none the
   start fails as an error on the conversation with no session brought up; only a chat with no
   :dir runs in its session's worktree, brought up before each agent start — by the function the
   chat's caller names for it, or on the project's defaults. A chat with no :dir is its
   Session's: its agent runs in the Enclosure its Session records for its chat, which the
   Session's down ends, and each conversation it starts or resumes is recorded on the Session; a
   chat with :dir runs in its clutch's operator Enclosure, its conversation recorded on the
   operator [session-enclosure] [session-row]. nido never stores the agent's own
   transcript: a conversation whose process is gone is loaded again by id, and its history
   replays through the same fold. A chat given a :history-file keeps the history it shows there. Its ACP session id is kept in the file the chat's :id-file names when it has
   one, so a caller can keep a conversation's id beside what else it keeps for it, and otherwise
   under the home's chats/. A chat given :denied is started under every rule of the deny list
   and those too, so a caller can take tools from its agent that no other chat loses."
  (Operation transcript "A chat's transcript as it stands."
    {:signature [:=> [:catn [:chat :map]] acp/Conversation]})
  (Operation image
    "The image with a digest the transcript shows, or one a send or a load carries while the
     transcript lacks it — a send's from its acceptance to its turn's end, a replaced transcript's
     while its load replays — or nil. Held only for the handoff, never stored."
    {:signature [:=> [:catn [:chat :map] [:digest :string]] [:maybe :map]]})
  (Operation started? "Whether the conversation has been started, here or by an earlier process."
    {:signature [:=> [:catn [:chat :map]] :boolean]})
  (Operation send!
    "Send the person's words, with the references and images they came with, starting or resuming
     the agent first when needed. Answers true when accepted, or nil, changing nothing, when refused
     because a turn is running or an earlier send has not yet begun its turn. Every later failure — the agent not starting, a request
     refused, the process exiting, images to an agent that does not accept them — ends the turn as an error item in the transcript, never as
     a throw to the caller."
    {:signature [:=> [:catn [:chat :map] [:text :string] [:refs [:sequential :map]]
                            [:images [:sequential :map]]] :any]
     :delegates [acp/connect! acp/new-session! acp/load-session! acp/set-mode! acp/prompt!
                 acp/accepts-images? acp/fold acp/prompt-blocks]})
  (Operation cancel! "Cancel the running turn."
    {:signature [:=> [:catn [:chat :map]] :any] :delegates [acp/cancel!]})
  (Operation reset!
    "End the conversation, so the next send starts a new one: stop its agent, forget its ACP
     session id and empty its transcript, telling every subscriber. Answers true when done, or
     nil, changing nothing, while a turn runs or a send has not yet started its turn."
    {:signature [:=> [:catn [:chat :map]] :any] :delegates [acp/close!]})
  (Operation answer-permission!
    "Answer a permission request with one of its options. A request already answered, or one
     whose agent has gone, is left as it is."
    {:signature [:=> [:catn [:chat :map] [:item-id :string] [:option-id :string]] :any]
     :delegates [acp/respond!]})
  (Operation note-error!
    "Put an error its caller met on the chat's behalf into the transcript, under the latest turn."
    {:signature [:=> [:catn [:chat :map] [:text :string]] :any] :delegates [acp/fold]})
  (Operation note!
    "Put a note about something done to the chat's worktree from outside a turn into the transcript."
    {:signature [:=> [:catn [:chat :map] [:text :string]] :any] :delegates [acp/fold]})
  (Operation subscribe! "Call `f` with each new transcript; a function that unsubscribes."
    {:signature [:=> [:catn [:chat :map] [:f :any]] :any]}))

(Module session-preview
  "A session's code, served as a dashboard by a process of its own.

   HIDES how a preview is built — its classpath from the session's runtime checkout and the
   serving process's dependency jars, its port, which platform-process picks in the clutch's band and
   holds for the preview until it stops — and that a refresh is a sync of that checkout
   followed by a restart. A caller that frames a preview inside its own page reaches it by
   forwarding, so the page keeps one origin; a caller that opens a whole page of the preview asks
   for its loopback URL, so the page and every request it makes are the preview's own. A preview
   process is a dashboard that hosts no side chat.

   A refresh whose sync refuses (the members' working copies conflict) throws and leaves the
   running preview as it was; one whose new process fails to start throws and leaves none, and
   the next forward starts one from the checkout as it then is."
  (Operation forward!
    "Answer a ring request as the session's preview answers it, starting the preview when it is not
     running; a 502 saying why when it will not start or answer, and nil in a preview's own process."
    {:signature [:=> [:catn [:project :any] [:session :string] [:req :map]] [:maybe :map]]})
  (Operation url
    "The loopback URL the session's preview answers on, starting it when it is not running; nil in
     a preview's own process."
    {:signature [:=> [:catn [:project :any] [:session :string]] [:maybe :string]]})
  (Operation refresh! "Sync the session's runtime checkout and restart its preview."
    {:signature [:=> [:catn [:project :any] [:session :string]] :any]})
  (Operation stop!
    "Stop the session's preview, so no process serves it until the next forward or URL starts one."
    {:signature [:=> [:catn [:project :any] [:session :string]] :any]})
  (Operation previewing?
    "Whether this process is itself a preview — a dashboard serving a session's code, which drives
     no side chat and forwards to no preview of its own."
    {:signature [:=> [:catn] :boolean]}))

(Module session-change
  "A session's unlanded change: what it is, sealing and landing it, bringing the worktree onto
   main after a landing, and throwing the change away.

   HIDES the revsets that say what a session has not landed and what it is landing, how a change
   is sealed (the working copy moves to a new change above it), how the worktree is brought onto
   main (a rebase that drops what main's content empties) or onto a named commit, and how such a
   rebase is undone [rebase-is-undoable], how a revert is made, that publishing is the landing
   verb, told the sealed revision and started through platform-kept-run under the label publish,
   and where publish output is kept and which of it is kept. How the process is detached and its
   exit line written are platform-kept-run's."
  (Operation pending
    "The change the session holds that origin's main does not — {:description :files :rev
     :conflicts}, :rev the revision it was read as, :conflicts the paths left conflicted — or nil. Given a sealed revision that is landing or has landed,
     only what the worktree holds above it."
    {:signature [:=> [:catn [:project :any] [:session :string] [:sealed [:? [:maybe :string]]]] [:maybe :map]]})
  (Operation landing
    "What a sealed revision lands — the commits of origin's main..`sealed` taken together, as
     {:description :files} — read from jj when called, or nil when origin's main holds them all."
    {:signature [:=> [:catn [:project :any] [:session :string] [:sealed :string]] [:maybe :map]]})
  (Operation tip-of
    "The revset naming the nearest commit at or below `rev` that carries something — not empty, or a
     merge, which joins its parents even when it adds nothing to them: one commit."
    {:signature [:=> [:catn [:rev :string]] :string]})
  (Operation one-commit
    "The commit id a revset names in the repository at `dir` when it names exactly one commit, else
     nil — also when jj cannot answer."
    {:signature [:=> [:catn [:dir :any] [:revset :string]] [:maybe :string]]})
  (Operation arc-tip
    "The commit id of the newest finished commit — in jj described and not empty — of the change the
     working copy `dir` lies in, a jj workspace or a git worktree, holds beyond origin's main, or nil when
     it holds none. Throws when it cannot be read or holds several side by side."
    {:signature [:=> [:catn [:dir :string]] [:maybe :string]]})
  (Operation seal!
    "Fix the session's change as a revision and start a new change above it, when the change is
     still the revision `rev` a reading of it returned; the sealed commit id, or nil, sealing
     nothing, when it is another revision or there is nothing unlanded."
    {:signature [:=> [:catn [:project :any] [:session :string] [:rev :string]] [:maybe :string]]})
  (Operation onto-main!
    "When origin's main is not an ancestor of the session's working copy, rebase the worktree onto
     it, dropping commits main's content empties; the paths left conflicted, empty when none. Never
     called while the session's agent runs a turn."
    {:signature [:=> [:catn [:project :any] [:session :string]] [:vector :string]]})
  (Operation holds?
    "Whether the session's working copy already contains `commit`, fetching it first when the
     repository does not know it — {:holds? b}, or {:failed reason} when the fetch or the read
     fails, never a throw. The session is named, or given as {:name :path} when its working copy
     is recorded at :path — a unit's recorded cwd, an adopted checkout's included — which is then
     the working copy the three rebase operations act on, never rebuilt from the project's
     worktrees directory. With {:fetch? false} nothing is fetched: a commit the repository does
     not know is one the working copy does not hold, so the answer rests on local evidence alone."
    {:signature [:=> [:catn [:project :any] [:session [:or :string [:map [:name :string] [:path {:optional true} :string]]]] [:commit :string]
                      [:opts [:? [:map [:fetch? {:optional true} :boolean]]]]]
                 [:or [:map [:holds? :boolean]] [:map [:failed :string]]]]})
  (Operation carried
    "The other workspaces whose working copy a rebase-onto! of the session onto the named commit
     would rewrite — {:carried [{:name :path}]}, :path nil where the workspace's root cannot be
     read — empty in a git worktree and where the working copy already holds the commit; or
     {:failed reason}, never a throw. Fetches the commit when the repository does not know it, and
     changes nothing else."
    {:signature [:=> [:catn [:project :any] [:session [:or :string [:map [:name :string] [:path {:optional true} :string]]]] [:commit :string]]
                 [:or [:map [:carried [:vector [:map [:name :string] [:path [:maybe :string]]]]]] [:map [:failed :string]]]]})
  (Operation carried-back
    "The other workspaces an abandon-rebase! of the session would put back on the commit they had —
     {:carried [{:name :path}]}, :path nil where the workspace's root cannot be read — those its
     last rebase not abandoned carried along that still stand where it put them; empty in a git
     worktree and when no rebase is recorded. Or {:failed reason}, never a throw. Changes nothing."
    {:signature [:=> [:catn [:project :any] [:session [:or :string [:map [:name :string] [:path {:optional true} :string]]]]]
                 [:or [:map [:carried [:vector [:map [:name :string] [:path [:maybe :string]]]]]] [:map [:failed :string]]]]})
  (Operation fork-point
    "The newest commit both the session's working copy and the named commit hold — the base the
     working copy sits on, read before it is brought onto that commit — or nil when it cannot be
     read; never a throw. Fetches the commit when the repository does not know it, and changes
     nothing else."
    {:signature [:=> [:catn [:project :any] [:session [:or :string [:map [:name :string] [:path {:optional true} :string]]]] [:commit :string]]
                 [:maybe :string]]})
  (Operation rebase-onto!
    "Bring the session's unlanded arc onto the named commit — in a jj workspace or a plain git
     worktree — answering {:conflicts paths}, the paths left conflicted in its own commits, empty
     when none, or {:failed reason} when it could not, never a throw. While an earlier
     rebase-onto! of the session is not abandoned and its own commits still hold conflicts it
     left, a rebase onto a commit the working copy does not hold answers {:failed reason},
     changing nothing and keeping the record of that earlier rebase. Never onto origin's main by
     another name: the commit it is handed is the one it rebases onto, and it is kept as the one
     the session's last attempt tried however the attempt ends, a failed fetch included. A git
     rebase that stops on a conflict while git holds the working copy's edits aside is undone and
     answers {:failed reason :put-back paths}, the conflicted paths, once the arc is back, or
     :left those paths when undoing it failed. Handed
     {:token t}, the record of the rebase it makes keeps t, which rebase-standing answers while that
     rebase stands, so a caller tells the rebase it made from a later one onto the same commit."
    {:signature [:=> [:catn [:project :any] [:session [:or :string [:map [:name :string] [:path {:optional true} :string]]]] [:commit :string]
                      [:opts [:? [:maybe [:map [:token {:optional true} :string]]]]]]
                 [:or [:map [:conflicts [:vector :string]]]
                      [:map [:failed :string] [:put-back {:optional true} [:vector :string]]
                       [:left {:optional true} [:vector :string]]]]]})
  (Operation abandon-rebase!
    "Return the session's arc to the commits it had before its last rebase-onto!, and put each
     other workspace whose working copy that rebase carried along, and that still stands where the
     rebase put it, back on the commit it had; it changes no other workspace or worktree of the
     repository — {:restored commit}, the commit that rebase tried, only once the arc holds those
     commits again, else {:failed reason}, never a throw."
    {:signature [:=> [:catn [:project :any] [:session [:or :string [:map [:name :string] [:path {:optional true} :string]]]]]
                 [:or [:map [:restored :string]] [:map [:failed :string]]]]})
  (Operation rebase-standing
    "What is kept of the session's rebases — {:onto commit :tried commit} — :onto the commit its
     last rebase that changed the arc was made onto while it is not abandoned, else nil, with :token
     the token its rebase-onto! was handed, where it was handed one; :tried the
     commit its last rebase-onto! tried, however that attempt ended — rebased, refused before it
     changed anything, failed while fetching, or abandoned since — nil when none was; :under-way true
     while that rebase is a git one git has not finished; or {:failed
     reason} when that could not be read, never a throw. Changes nothing."
    {:signature [:=> [:catn [:project :any] [:session [:or :string [:map [:name :string] [:path {:optional true} :string]]]]]
                 [:or [:map [:onto [:maybe :string]] [:tried [:maybe :string]] [:token {:optional true} :string]
                       [:under-way {:optional true} :boolean]] [:map [:failed :string]]]]})
  (Operation revert!
    "Throw the session's unlanded change away, leaving its working copy empty on origin's main."
    {:signature [:=> [:catn [:project :any] [:session :string]] :any]})
  (Operation publish!
    "Land a sealed revision of the session through bb nido:land run in its worktree, calling
     `on-line` with each line it prints; `{:exit :log}` — its exit code, and the path of the file
     its whole output was written to, kept outside the worktree under the home's publishes/ with
     the session's newest ten. The landing runs in a session and scope of
     its own, so the end of the process that publishes it — the dashboard the landing restarts or
     ends after its push — does not end it."
    {:signature [:=> [:catn [:project :any] [:session :string] [:rev :string] [:on-line :any]]
                 [:map [:exit :int] [:log :string]]]
     :delegates [kept-run/start! kept-run/outcome]})
  (Operation latest-output
    "The path of the session's newest kept publish output, which a publish running now is writing,
     or nil when none is kept."
    {:signature [:=> [:catn [:project :any] [:session :string]] [:maybe :string]]}))
