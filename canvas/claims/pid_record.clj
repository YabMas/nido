(ns canvas.claims.pid-record
  "The claims the pid-record design commits nido to, declared where they live on. Restated by the
   factory design (ws-20261205-0d3cbd) over the service Attempt: a :process service's program runs
   in the foreground of the launcher's exit-keeping wrapper as its service Job's Attempt, in a
   :session Enclosure of its own, and the pid file names that Attempt's process; the detaching
   start it retires is [service-detached-unwatched], which that design breaks.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.platform.launch :as launch]
            [canvas.session.service :refer [session-service start-service! stop-service! stop-recorded!]]
            [canvas.session.provisioning :refer [session-engine stop-session! start-session! restart-session!]]
            [canvas.session.lifecycle :refer [destroy!]]
            [canvas.session.state :refer [pid-file pid-files]]))

(Claim pid-recorded-as-the-attempt-starts
  "The :process start-service! starts its program as its service Job's Attempt through platform-launch's start-service!, in the exit-keeping wrapper's foreground and never detached from it, so the exit the wrapper keeps is the program's own; the instance's pid file names that Attempt's process."
  {:evidence "test" :owner start-service! :reads [start-service!] :kind "guarantee" :source "judged"})

(Claim one-recorded-process-per-service
  "When a :process start-service! starts its service Attempt, no process its instance's pid file named on entry and that started no later than the file was written is still running; if one cannot be stopped, the start throws without starting it."
  {:evidence "test" :owner start-service! :reads [start-service!] :kind "guarantee" :source "judged"})

(Claim ownership-before-signal
  "In the :process service's methods, a process known only through a pid file is signalled only when it started no later than the file's last write; a later-started process is left running and only the stale file is removed; a process whose start instant cannot be read is left running, its file is kept, and the call throws."
  {:evidence "test" :owner session-service :reads [start-service! stop-service!] :kind "guarantee" :source "judged"})

(Claim record-goes-with-its-process
  "The :process service's methods delete its pid file only when the process it names is not running or is shown not to be this instance's; a process that survives its stop keeps its file and the stop throws."
  {:evidence "test" :owner session-service :reads [stop-service! stop-recorded!] :kind "guarantee" :source "judged"})

(Claim down-reaches-the-record
  "stop-session! stops each process a declared :process service's pid file names that is shown to be this instance's own, whether or not session.edn exists and whether or not session.edn's saved pid is the one the file names, once the core has committed the runtime's down or it is shown that its Session holds no service Job; while neither is so and the runtime may run a service Job, it stops nothing and throws, saying why [service-launch-unawaited]. A named process whose ownership cannot be shown, or that survives its stop, is left running with its pid file kept and the failure reported."
  {:evidence "test" :owner stop-session! :reads [stop-session!] :kind "guarantee" :source "judged"})

(Claim failed-move-keeps-its-chats-destination
  "Where a move whose start failed left the session's chat running on the runtime it was moving to, stop-session! forgets that runtime only once the core has committed a down of its Session, or it is shown that there is no such Session or that the runtime runs for other sessions; while the down is not committed it throws, saying why, and the next stop finds the chat there still."
  {:evidence "test" :owner stop-session! :reads [stop-session!] :kind "guarantee" :source "judged"})

(Claim running-chat-keeps-its-home
  "A move or a restart that leaves the session's chat running, to keep it or because another session's chat shares its Enclosure, keeps its session home, with the hooks it put in the worktree, until the start that follows writes them again, and so where that start fails too."
  {:evidence "test" :owner session-engine :reads [stop-session! start-session! restart-session! session-engine] :kind "guarantee" :source "judged"})

(Claim down-reaches-the-record-after-down-committed
  "stop-session! stops a runtime's services for a Session's down only once that down is committed [service-launch-unawaited], unless the down's answer shows the runtime's Session holds no Job, or none of the runtime's services runs as a service Job: then nothing the core holds waits on the down, and the services are stopped whether or not it committed. A stop that a start follows, a move's or a restart's, is no such case, whatever the services run as: its down says what becomes of the session's chat, so where that answer does not show there is no such Session, nothing is stopped until it is committed."
  {:evidence "test" :owner session-engine :reads [stop-session! session-engine] :kind "guarantee" :source "judged"})

(Claim destroy-keeps-a-live-record
  "destroy! deletes an instance's state dir only when its stop left no pid file in it (session-state's pid-files); a pid file left names a process the stop could not show was gone, and the dir stays as its record."
  {:evidence "test" :owner destroy! :reads [destroy!] :kind "guarantee" :source "judged"})
