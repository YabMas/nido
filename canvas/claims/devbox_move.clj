(ns canvas.claims.devbox-move
  "The claims the devbox-move design commits nido to: nido runs whole on a Linux host, and the
   person drives it from another machine through the desk.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the modules
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.boot.attention :refer [boot-attention]]
            [canvas.platform.desk :refer [Effect platform-desk]]
            [canvas.platform.process :refer [platform-process]]
            [canvas.platform.secrets :refer [platform-secrets]]
            [canvas.session.lifecycle :refer [session-lifecycle]]
            [canvas.session.support :refer [session-commands]]
            [canvas.tasks.nido-clutch :as clutch-tasks]
            [canvas.tasks.nido-retire :as retire-tasks]
            [canvas.ui.surface :refer [ui-server ui-tui]]))

(Claim desk-reads-no-record
  "A desk on the person's machine reads and writes no file under nido-home on nido's host; it receives effect requests only as a stream a process on nido's host writes."
  {:evidence "round" :owner platform-desk :reads [platform-desk] :kind "guarantee" :source "judged"})

(Claim effects-go-through-the-desk
  "A terminal tab, a URL or a notification nido opens for the person in the course of its work is an Effect requested of platform-desk, which performs it or hands it to the desk where the person is. The notifier's installer alone posts directly, one test notification, since what it tests is whether this machine lets nido post."
  {:evidence "round" :owner platform-desk :reads [canvas.platform.desk/request! canvas.platform.desk/perform! Effect] :kind "guarantee" :source "judged"})

(Claim desk-performs-where-the-person-is
  "In nido's runtime the person is always elsewhere: an effect is recorded in the clutch's home and, asked while the desk on the person's machine is connected, performed by that desk, which reads it from the clutch's cli container — over docker exec on that machine's runtime, over ssh for another machine's — and a terminal effect opens a local tab running the requested command, or a shell where it asks for none, in the session's container at the requested directory (the host's `nido shell`, or over `ssh -t <host>` the same docker exec there), or in the cli container for an effect that names no session. Outside the runtime, where nido's host is the person's machine an effect is performed in place; otherwise the desk on the person's machine performs it, and a terminal effect opens a tab that runs the requested command in the requested directory on nido's host: in the tab's own shell only where the machine that shell runs on is nido's host, by the name the host gave over the desk's connection, as when Warp opens a tab from an ssh session, and through `ssh -t <nido's host>` everywhere else, whatever directories the machine holds, and whenever the host's name is not known or is the person's machine's too."
  {:evidence "round" :owner platform-desk :reads [platform-desk] :kind "guarantee" :source "judged"})

(Claim desk-parses-every-request
  "The desk performs an effect only after it parses as an Effect — a closed map of the terminal, url or notify kind, a url effect's URL being http or https — and drops, logging, any request that does not. A terminal effect's command runs where nido runs: in a container of its runtime, through docker exec (over ssh where that runtime is another machine's), or outside the runtime on nido's host; a desk never runs a requested command in a local shell of a machine nido does not run on [desk-performs-where-the-person-is]."
  {:evidence "round" :owner platform-desk :reads [platform-desk Effect] :kind "guarantee" :source "judged"})

(Claim no-stale-tabs
  "A desk performs terminal and URL effects requested after it connected, never older ones; notifications missed while no desk was connected are not replayed one by one."
  {:evidence "round" :owner platform-desk :reads [platform-desk] :kind "guarantee" :source "judged"})

(Claim dashboard-behind-the-desk
  "The dashboard ui-server starts is reachable on the loopback interface of nido's host only: it listens there itself, unless NIDO_UI_BIND names another interface; or in nido's runtime, where it listens on every interface of its own container, is published on the host's 127.0.0.1 alone. There the clutch's other containers reach it too, over the clutch's own network."
  {:evidence "round" :owner canvas.ui.surface/start! :reads [canvas.ui.surface/start!] :kind "guarantee" :source "judged"})

(Claim dashboard-behind-the-desk-forwarded
  "From another machine the dashboard is reached through a port platform-desk forwards over its ssh connection."
  {:evidence "round" :owner platform-desk :reads [platform-desk] :kind "guarantee" :source "judged"})

(Claim host-boot-everywhere
  "host-boot answers an identity that is stable within one boot of the runtime's kernel and new after each reboot, and its start instant, read from /proc; load-average answers from /proc too."
  {:evidence "round" :owner platform-process :reads [platform-process] :kind "guarantee" :source "judged"})

(Claim java-home-everywhere
  "Resolving a JDK home for a project command answers a home or nil on macOS and Linux; a probe that only macOS has is never what makes a project command fail."
  {:evidence "round" :owner session-commands :reads [session-commands] :kind "guarantee" :source "judged"})

(Claim secrets-one-door
  "A clutch's Notion and Slack credentials are read and stored only through platform-secrets, and they live in an owner-only file: the clutch's secrets directory on a host, in nido's runtime its secrets volume, whose owner is nido-keep's user. A Job or a session handed one by env is handed what nido read there, and `nido:clutch:adopt` moves the files as they are, with their home. Two verbs read them elsewhere, both to carry a clutch to another machine, and write them into its export, each an owner-only file, from which the import stores them through platform-secrets: `nido:clutch:export` reads the files of the home it exports itself, refusing a link there, since in the release image platform-secrets reaches no host's; and `nido:runtime:carry-credentials`, which a person runs on the host a clutch leaves and which refuses in nido's runtime, reads those the export lacks from that host's Keychain, with the only `security` nido runs."
  {:evidence "round" :owner platform-secrets :reads [platform-secrets] :kind "guarantee" :source "judged"})

(Claim one-writer-across-cutover
  "No verb of nido's has the services of a clutch carried to another machine running on both against the records it had at the move; starting them again at the source is the person's act. The person ends them at the source first — nido:runtime:retire-host for a host's own services, nido:runtime:down for a clutch's containers. Export is made only while none of its services runs, and fails, saying which, when one ran at any time while it was made, by what each writes in the home; a dashboard run in the foreground writes nothing there, so one is seen only where it answers as the export begins or ends. An export that failed is one no import takes. It leaves the home where it lies, and the import copies it from there. One import of a clutch writes at a time. Import goes only where a clutch of its name has no home and no code but what that same import put there, refuses an export whose old home shows by the same traces, each read as its size and the second it was last written, that a service ran on it since, asked before it copies anything and again once the home is copied. No import starts the clutch's services here before its home is in: nido:runtime:import starts them then. What moves the home in, nido:clutch:import, is a step of that verb's: it starts none, and refuses, changing nothing, where it is called without the claim that verb takes for the one import and hands it. A person who makes up a claim to run that step by hand is outside this."
  {:evidence "round" :owner clutch-tasks/nido-clutch :reads [clutch-tasks/export-cmd clutch-tasks/import-cmd clutch-tasks/runtime-import-cmd clutch-tasks/claim-import! clutch-tasks/volumes-hold clutch-tasks/held-refusal clutch-tasks/sources-argv clutch-tasks/home-in-argv] :kind "guarantee" :source "judged"})

(Claim an-imported-clutch-phones-the-mothership-named
  "Where import-cmd is given :mothership, it registers a clutch that was no mothership where it was exported as one that phones that mothership, or refuses before it moves anything: where the argument names no host and absolute home, where the clutch was the mothership, or where this machine's list already names another. Given none, where the export names none either and the machine has none, the clutch becomes this machine's mothership, and the import's :check says so of one that was none where it was exported. The machine's list is read for this before anything is moved, and the clutch is registered after, with no lock held between: where the list named no mothership and another clutch is registered on the machine while the import runs, the machine keeps the mothership that registration gave it, and the imported clutch phones that one, whatever :mothership named."
  {:evidence "test" :owner clutch-tasks/import-cmd :reads [clutch-tasks/import-cmd] :kind "guarantee" :source "judged"})

(Claim a-moved-clutch-finds-what-was-carried
  "What a clutch's move carries is found where the clutch then looks for it. Each directory the import copies lies where every path recorded under it is relocated to and where nido looks for it, the person's own home directory being the one the export was told, or, where it ran outside nido's runtime and was told none, its own; where that cannot be, where two directories would lie in one place, or where nothing copied accounts for a project's worktrees and a session the export records lay in them or the project names a directory of its own for them, the import refuses, naming them, before it copies anything; worktrees nothing copied accounts for in the directory every project has unless it names one, where the export records no session, it names, before it copies anything, and goes on. A path is relocated only where it is written whole, a file URL's among them, never where a longer name begins with it; in text one whose name goes on with what ends a path there, as a space, a quote or a comma does, is read as that. In the code the import copies, however deep, every file of git's or jj's own by which a repository or a workspace finds another copied directory names it where it now lies, and every link that is outside a working copy, or is a .git or in one, leads there; a path is read by its words, any .. in it worked out and no link followed. Left as they are, though they may name one: what a git or jj config writes relative or from ~, but the worktree a repository's own git config gives it, which is followed where it is written relative too; a remote at host:path, which is on another machine; a hook, and a file a config includes; what a log or FETCH_HEAD says something came from; what a link among a repository's own files leads to, since nothing is written through one; and the settings jj keeps in the person's own configuration directory, which no move carries. Nothing in that code a repository says it tracks is changed, and nothing in a working copy whose git or jj does not say whether it tracks it, but the files by which that very repository or workspace is itself found: any other file by which a repository finds a directory is then left and named; a link inside a working copy that is a session's worktree, by where a session lay or as an entry of a project's worktrees directory, follows where git and jj say they do not track it, and any other that leads to where a moved directory was is left and named; what could not be read is named too. The first that cannot be written ends the import, named, before the clutch is registered or the home recorded as moved in, and is itself whole, as it was or as it is to be. What of the person's agent files cannot be read stops the import, named. A credential the old home keeps as a file arrives byte for byte, an ssh file never without its last newline; one the export asks nido-keep for, and a Claude account's token, arrives without the blank space around it, which nido leaves off whenever it reads one."
  {:evidence "round" :owner clutch-tasks/nido-clutch :reads [clutch-tasks/export-cmd clutch-tasks/user-home-refusal clutch-tasks/agent-dirs-in-argv clutch-tasks/whole-credential clutch-tasks/code-plan clutch-tasks/import-cmd clutch-tasks/runtime-import-cmd] :kind "guarantee" :source "judged"})

(Claim a-retire-ends-only-what-is-the-clutch-s
  "Retiring a clutch's host takes the clutch's three services out of the host's supervisor by their names, which ends them, and ends any other process only where it is shown to be one the clutch recorded: by its pid, its start no later than the time given by the entry that names it, or by a pid file's own last write, but for the two seconds by which two clocks' readings of one start may differ, and a command line or directory that names the clutch. One that is not so shown is never signalled; where it may still be the clutch's it is named, and the retire is not recorded until it is gone or the person says it is not the clutch's. Nor is it recorded while a login would start one of the clutch's services again."
  {:evidence "round" :owner retire-tasks/nido-retire :reads [retire-tasks/standing-of retire-tasks/host-processes retire-tasks/end-processes! retire-tasks/retire-host-cmd] :kind "guarantee" :source "judged"})
