(ns canvas.claims.devbox-move
  "The claims the devbox-move design commits nido to: nido runs whole on a Linux host, and the
   person drives it from another machine through the desk.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the modules
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.boot.attention :refer [boot-attention]]
            [canvas.coordinator.daemon.lifecycle :refer [daemon-launchctl daemon-supervisor]]
            [canvas.platform.desk :refer [Effect platform-desk]]
            [canvas.platform.process :refer [platform-process]]
            [canvas.platform.secrets :refer [platform-secrets]]
            [canvas.session.lifecycle :refer [session-lifecycle]]
            [canvas.session.postgres :refer [services-postgresql]]
            [canvas.session.support :refer [session-commands session-template]]
            [canvas.tasks.nido-clutch :as clutch-tasks]
            [canvas.ui.surface :refer [ui-server ui-tui]]))

(Claim desk-reads-no-record
  "A desk on the person's machine reads and writes no file under nido-home on nido's host; it receives effect requests only as a stream a process on nido's host writes."
  {:evidence "round" :owner platform-desk :reads [platform-desk] :kind "guarantee" :source "judged"})

(Claim effects-go-through-the-desk
  "Opening a terminal tab, opening a URL and posting a notification are Effects requested of platform-desk, which performs them."
  {:evidence "round" :owner platform-desk :reads [canvas.platform.desk/request! canvas.platform.desk/perform! Effect] :kind "guarantee" :source "judged"})

(Claim desk-performs-where-the-person-is
  "When nido's host is the person's machine, an effect is performed in place, as today. Otherwise it is performed by the desk on the person's machine, and a terminal effect opens a local tab that runs `ssh -t <nido's host>` into the requested directory and command."
  {:evidence "round" :owner platform-desk :reads [platform-desk] :kind "guarantee" :source "judged"})

(Claim desk-parses-every-request
  "The desk performs an effect only after it parses as an Effect — a closed map of the terminal, url or notify kind, a url effect's URL being http or https — and drops, logging, any request that does not. A terminal effect's command runs on nido's host: in place when nido's host is the person's machine, inside the ssh session the desk opens otherwise; a desk never runs a requested command in a local shell of a machine that is not nido's host."
  {:evidence "round" :owner platform-desk :reads [platform-desk Effect] :kind "guarantee" :source "judged"})

(Claim no-stale-tabs
  "A desk performs terminal and URL effects requested after it connected, never older ones; notifications missed while no desk was connected are not replayed one by one."
  {:evidence "round" :owner platform-desk :reads [platform-desk] :kind "guarantee" :source "judged"})

(Claim one-supervisor-door
  "With the services installed through daemon-supervisor — under launchd on macOS, systemd --user on Linux — each of a clutch's three supervised services, the core, the intake host and the dashboard, is started again after a crash and after a reboot."
  {:evidence "round" :owner daemon-supervisor :reads [daemon-supervisor canvas.coordinator.daemon.lifecycle/install!] :kind "guarantee" :source "judged"})

(Claim dashboard-behind-the-desk
  "The dashboard ui-server starts listens on the loopback interface of nido's host only."
  {:evidence "round" :owner canvas.ui.surface/start! :reads [canvas.ui.surface/start!] :kind "guarantee" :source "judged"})

(Claim dashboard-behind-the-desk-forwarded
  "From another machine the dashboard is reached through a port platform-desk forwards over its ssh connection."
  {:evidence "round" :owner platform-desk :reads [platform-desk] :kind "guarantee" :source "judged"})

(Claim host-boot-everywhere
  "host-boot answers an identity that is stable within one boot and new after each reboot, and its start instant, on macOS and Linux; load-average answers on both."
  {:evidence "round" :owner platform-process :reads [platform-process] :kind "guarantee" :source "judged"})

(Claim java-home-everywhere
  "Resolving a JDK home for a project command answers a home or nil on macOS and Linux; a probe that only macOS has is never what makes a project command fail."
  {:evidence "round" :owner session-commands :reads [session-commands] :kind "guarantee" :source "judged"})

(Claim clone-is-cheap-where-the-filesystem-allows
  "clone-pgdata! clones a stopped cluster's directory with the filesystem's copy-on-write (clonefile on APFS, reflink elsewhere) and falls back to a full copy only where the filesystem has none, saying so in the session's log; the clone never fails because copy-on-write is missing."
  {:evidence "round" :owner canvas.session.postgres/clone-pgdata! :reads [canvas.session.postgres/clone-pgdata!] :kind "guarantee" :source "judged"})

(Claim pg-found-on-linux
  "Postgres binaries are found on PATH, under a Homebrew keg, or under a Debian-layout /usr/lib/postgresql/<major>/bin, the highest major first."
  {:evidence "round" :owner services-postgresql :reads [services-postgresql] :kind "guarantee" :source "judged"})

(Claim secrets-one-door
  "Notion and Slack credentials are read and stored only through platform-secrets; nothing else runs `security`, and on a host without a Keychain they live in an owner-only file under nido-home."
  {:evidence "round" :owner platform-secrets :reads [platform-secrets] :kind "guarantee" :source "judged"})

(Claim one-writer-across-cutover
  "A clutch carried to another machine never has its services running on both against the records it had at the move. Export copies its home only while none of its services runs, and ends ok only once they are uninstalled there, so no boot or login starts one again; it fails, saying which, when one ran by the end of the copy or could not be uninstalled, and a copy it failed on is one no import takes. On the other machine its services are installed only by an import of that copy, into a home that did not exist there. Installing them again at the source is the person's act."
  {:evidence "round" :owner clutch-tasks/nido-clutch :reads [clutch-tasks/export-cmd clutch-tasks/import-cmd] :kind "guarantee" :source "judged"})
