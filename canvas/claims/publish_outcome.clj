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
  "Before it starts the landing, session-change's publish! makes a file under the home's publishes/<project>/<session>/, outside every worktree, whose name sorts by when the publish started and carries the revision it lands; the landing's whole output — its own lines and every check and test run's — goes to it, and once the landing exits a process in the landing's own session appends `publish exited · <code>`, whether or not the publisher still runs. publish! returns {:exit :log}, :log that path; it throws, starting nothing, only when the file cannot be made. At each publish's start the session's files beyond its newest ten are deleted, and nothing else deletes one."
  {:about [chat/publish!] :evidence "round" :owner chat/publish! :reads [chat/publish!] :kind "guarantee" :source "judged"})

(Claim refusal-read-whole
  "ui-chat-change reads a refusal in a landing's output as a block: a line `<verb> REFUSED · <headline>`, for any verb, opens one, and it holds every line after it up to the next line that is a verdict (`<verb> ok · …` or `<verb> REFUSED · …`), a step (`land · …`), a push (`land pushed · …`), or the output's end, less blank lines at its end. A publish's outcome carries every block the output holds, in the order printed."
  {:about [change/publish!] :evidence "round" :owner change/publish! :reads [change/publish!] :kind "guarantee" :source "judged"})

(Claim refusal-said-whole
  "A publish whose landing ran and did not land, or landed and then exited non-zero, ends with a chat note and a bar state that carry each refusal block of its outcome [refusal-read-whole] line for line and its kept output's path [publish-keeps-its-output], with the exit code in place of the blocks when the output holds none. One that landed and exited zero says `Published to main as <commit>.` with no refusal. A Publish that starts no landing — another chat's publish runs, the change cannot be sealed, or its output file cannot be made — has no output: its note and the bar say why it did not start, naming no path, and the bar holds that only until the next publish or a dashboard restart."
  {:about [change/publish! change/bar] :evidence "round" :reads [change/publish! change/bar] :kind "guarantee" :source "judged"})

(Claim outcome-read-from-the-output
  "ui-chat-change's bar reads how the session's last landing run went, at each read, from the session's newest kept output [publish-keeps-its-output] by the reader of [refusal-read-whole], so the end or restart of the dashboard that ran the publish changes nothing the bar shows of that run; a Publish that starts no landing changes nothing of it either, and what the bar says of such an attempt is [refusal-said-whole]'s. When the publisher ended before the landing did, the note [refusal-said-whole] owes is written by ui-chat-change at the session's first rejoin, with no turn or publish running, after the output records an end, unless the conversation's transcript already holds a note naming that output's path."
  {:about [change/bar change/rejoin!] :evidence "round" :reads [change/bar change/rejoin!] :kind "guarantee" :source "judged"})

(Claim bar-shows-refusal-whole
  "For a publish whose landing ran, the change bar renders a refusal as its headline line followed by each refusal block, every line of it as printed, and the kept output's path, and renders the same blocks and path under a landing that pushed and then failed, from the state ui-chat-change's bar reads from the kept output [outcome-read-from-the-output], as much after a dashboard restart as before one; it builds them from the house components, with no inline style."
  {:about [surface/ui-components-chat] :evidence "round" :owner surface/ui-components-chat :reads [surface/ui-components-chat] :kind "guarantee" :source "judged"})

(Claim agent-hears-its-publish
  "Every send a UI specialist's chat or the catalog chat accepts carries, among its references, what ui-chat-change's outcome-refs reads at that send from the session's newest kept output [publish-keeps-its-output] by the reader of [refusal-read-whole] over the landing's output before its exit line: the file's path; whether that landing run has recorded an end, with the exit code it recorded; the commit of any push it made; and every refusal block it holds, whether or not it pushed. It is read from that file at each send and kept nowhere else, so a dashboard restart since changes nothing it says; it carries none when the session has no kept output. The agent's instructions in both chats say that a send carries how the session's last landing run went and name the directory its kept outputs are in."
  {:about [change/outcome-refs side-chat/ui-side-chat catalog-chat/ui-catalog-chat] :evidence "round" :reads [change/outcome-refs side-chat/ui-side-chat catalog-chat/ui-catalog-chat] :kind "guarantee" :source "judged"})

(Claim reader-pinned-to-the-check
  "A test hands ui-chat-change's reader the lines that nido-land's check printed itself for a refusal — not lines the test writes — and fails unless the outcome carries that refusal's headline, detail and way-out."
  {:about [change/publish! nido-land/check] :evidence "round" :reads [change/publish! nido-land/check] :kind "guarantee" :source "judged"})
