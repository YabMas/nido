(ns canvas.claims.publish-outcome
  "The claims the publish-outcome design commits nido to, declared where they live on: a Publish that is
   refused or fails says what refused it and how to clear it, keeps the landing's output, and tells the
   chat's agent how it went."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.session.chat :as chat]
            [canvas.ui.chat-change :as change]
            [canvas.ui.surface :as surface]
            [canvas.ui.side-chat :as side-chat]
            [canvas.ui.catalog-chat :as catalog-chat]
            [canvas.tasks.nido-land :as nido-land]))

(Claim publish-keeps-its-output
  "Before it starts the landing, session-change's publish! makes a file under the home's publishes/<project>/<session>/, outside every worktree, whose name sorts by when the publish started and carries the revision it lands; the landing's whole output — its own lines and every check and test run's — goes to it, and once the landing exits a process in the landing's own session appends `publish exited · <code>`, whether or not the publisher still runs. publish! returns {:exit :log}, :log that path; it throws only before it starts anything, and once a landing has started, nothing its follower does with a line loses the landing's end. The session keeps its newest ten such files: at each publish's start the older ones are deleted, and one that cannot be deleted then goes at a later start, never stopping the publish."
  {:evidence "round" :owner chat/publish! :reads [chat/publish!] :kind "guarantee" :source "judged"})

(Claim publish-keeps-its-output-nothing-else-deletes
  "Nothing but publish!'s deletion at each publish's start, of the session's files beyond its newest ten, deletes a publish's output file."
  {:evidence "round" :owner chat/session-change :reads [chat/publish! chat/session-change] :kind "guarantee" :source "judged"})

(Claim refusal-read-whole
  "ui-chat-change reads a refusal in a landing's output as a block: a line `<verb> REFUSED · <headline>` or `<verb> INCOMPLETE · <headline>`, for any verb, opens one, and it holds every line after it up to the next line that is a verdict (`<verb> ok · …`, `<verb> REFUSED · …` or `<verb> INCOMPLETE · …`), a step (`land · …`), a push (`land pushed · …`), or the output's end, less blank lines at its end."
  {:evidence "round" :owner change/ui-chat-change :reads [change/publish! change/ui-chat-change] :kind "guarantee" :source "judged"})

(Claim refusal-read-whole-publish-carries-every-block
  "A publish's outcome carries every refusal block the landing's output holds, in the order printed."
  {:evidence "round" :owner change/publish! :reads [change/publish!] :kind "guarantee" :source "judged"})

(Claim refusal-said-whole
  "A publish whose landing ran and did not land, or landed and then exited non-zero, ends with a chat note and a bar state that carry each refusal block of its outcome [refusal-read-whole] line for line and its kept output's path [publish-keeps-its-output], with how the landing ended in place of the blocks when the output holds none: the exit code it recorded or, where it recorded none of its own, how its Job ended. One that landed and exited zero says `Published to main as <commit>.` with no refusal, and the bar says beside it an upgrade that did not complete [published-says-an-upgrade-that-did-not-complete]. A Publish that starts no landing — another chat's publish runs, the change cannot be sealed, or its output file cannot be made — has no output: its note and the bar say why it did not start, naming no path, and the bar holds that only until the next publish or a dashboard restart."
  {:evidence "round" :owner change/ui-chat-change :reads [change/publish! change/bar] :kind "guarantee" :source "judged"})

(Claim outcome-read-from-the-output
  "ui-chat-change's bar shows how the session's last landing run went as its newest kept output [publish-keeps-its-output] stands when the bar is drawn, by the reader of [refusal-read-whole], an earlier reading used again only while the file is unchanged; so the end or restart of the dashboard that ran the publish changes nothing the bar shows of that run. A Publish that starts no landing changes nothing of it either, and what the bar says of such an attempt is [refusal-said-whole]'s. When the publisher ended before the landing did, the note [refusal-said-whole] owes is written by ui-chat-change at the session's first rejoin, with no turn or publish running, after the output records an end, unless the conversation's transcript already holds a note naming that output's path."
  {:evidence "round" :owner change/ui-chat-change :reads [change/bar change/rejoin!] :kind "guarantee" :source "judged"})

(Claim bar-shows-refusal-whole
  "For a publish whose landing ran, the change bar renders a refusal as its headline line followed by each refusal block, every line of it as printed, and the kept output's path, and renders the same blocks and path under a landing that pushed and then failed, and the words and the output's path of an upgrade that did not complete under a landing that pushed, from the state ui-chat-change's bar reads from the kept output [outcome-read-from-the-output], as much after a dashboard restart as before one; it builds them from the house components, with no inline style."
  {:evidence "round" :owner surface/ui-components-chat :reads [surface/ui-components-chat] :kind "guarantee" :source "judged"})

(Claim agent-hears-its-publish
  "outcome-refs tells the agent, at each send, how the session's newest landing run stands in its kept output [publish-keeps-its-output], by the reader of [refusal-read-whole]: the file's path; whether that run has recorded an end, with the exit code it recorded or, where the landing recorded none of its own, how its Job ended; the commit of any push it made; and every refusal block it holds, whether or not it pushed; and, beside the file, an upgrade onto what it pushed that did not complete, as the bar says it [published-says-an-upgrade-that-did-not-complete]. What it says of the file is always that of the file as it stands at that send — an earlier reading is used again only while the file is unchanged — so a dashboard restart changes nothing of it; and it answers none when the session has no kept output."
  {:evidence "round" :owner change/ui-chat-change :reads [change/outcome-refs change/ui-chat-change] :kind "guarantee" :source "judged"})

(Claim a-landing-nobody-can-tell-of-is-said-so
  "Where a session's newest kept output [publish-keeps-its-output] records no push and says, in place of an exit of the landing's own, that the landing may have pushed, ui-chat-change says that whether it published is not known, with the output's words of how the landing ended, in the publish's note and in what outcome-refs tells the agent, and marks bar's outcome so. It gives there any refusal block the output holds, and says in neither that the landing as a whole was refused or that nothing was pushed."
  {:evidence "round" :owner change/ui-chat-change :reads [change/outcome-refs change/bar change/ui-chat-change] :kind "guarantee" :source "judged"})

(Claim a-landing-nobody-can-tell-of-is-shown-so
  "The change bar shows an outcome marked as one nobody can tell the publishing of [a-landing-nobody-can-tell-of-is-said-so] as not known, with how the landing ended, each refusal block it printed and the kept output's path, and not as not published."
  {:evidence "round" :owner surface/ui-components-chat :reads [surface/ui-components-chat] :kind "guarantee" :source "judged"})

(Claim agent-hears-its-publish-side-chat
  "Every send a UI specialist's chat accepts carries, among its references, what ui-chat-change's outcome-refs reads at that send."
  {:evidence "round" :owner side-chat/handle! :reads [side-chat/handle!] :kind "guarantee" :source "judged"})

(Claim agent-hears-its-publish-side-chat-instructions-say
  "A UI specialist agent's instructions in the side chat say that a send carries how the session's last landing run went and name the directory its kept outputs are in."
  {:evidence "round" :owner side-chat/ui-side-chat :reads [side-chat/handle! side-chat/ui-side-chat] :kind "guarantee" :source "judged"})

(Claim agent-hears-its-publish-catalog-chat
  "Every send the catalog chat accepts carries, among its references, what ui-chat-change's outcome-refs reads at that send."
  {:evidence "round" :owner catalog-chat/handle! :reads [catalog-chat/handle!] :kind "guarantee" :source "judged"})

(Claim agent-hears-its-publish-catalog-chat-instructions-say
  "The catalog chat agent's instructions say that a send carries how the session's last landing run went and name the directory its kept outputs are in."
  {:evidence "round" :owner catalog-chat/ui-catalog-chat :reads [catalog-chat/handle! catalog-chat/ui-catalog-chat] :kind "guarantee" :source "judged"})

(Claim a-live-dashboard-tells-the-landings-end
  "A dashboard looks, every few seconds, at the latest kept landing output of each chat whose change bar it drew since it started, until the chat is closed, its close is taken or the dashboard restarts, and, once that landing has an end that no note in the conversation names — its output's exit line, or, where it records none, the end the core holds of the Job it ran as, which the look writes into the output — says it in the conversation and redraws the chat's change bar, without the chat being opened again. The look reads only the kept output, and the core where it records no end; the rejoin that says it, which may bring the worktree onto main with jj, runs on a task of its own, one per chat at a time, never on the look's thread."
  {:evidence "round" :owner change/ui-chat-change :reads [change/ui-chat-change change/rejoin! change/bar] :kind "guarantee" :source "judged"})

