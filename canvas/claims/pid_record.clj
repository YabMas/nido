(ns canvas.claims.pid-record
  "The claims the pid-record design commits nido to, declared where they live on. Restated by the
   factory design (ws-20261205-0d3cbd) over the service Attempt: a :process service's program runs
   in the foreground of the launcher's exit-keeping wrapper as its service Job's Attempt, in a
   :session Enclosure of its own, and the pid file names that Attempt's process; the detaching
   start it retires is [service-detached-unwatched], which that design breaks.

   Each Claim's name is the claim's id, its docstring the statement, and its :about the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.platform.launch :as launch]
            [canvas.session.service :refer [start-service! stop-service! stop-recorded!]]
            [canvas.session.provisioning :refer [stop-session!]]
            [canvas.session.lifecycle :refer [destroy!]]
            [canvas.session.state :refer [pid-file pid-files]]))

(Claim pid-recorded-as-the-attempt-starts
  "The :process start-service! starts its program as its service Job's Attempt through platform-launch's start-service!, in the exit-keeping wrapper's foreground and never detached from it, so the exit the wrapper keeps is the program's own; the instance's pid file names that Attempt's process."
  {:about [start-service! launch/start-service! pid-file] :evidence "test" :reads [start-service! launch/start-service! pid-file] :kind "guarantee" :source "judged"})

(Claim one-recorded-process-per-service
  "When a :process start-service! starts its service Attempt, no process its instance's pid file named on entry and that started no later than the file was written is still running; if one cannot be stopped, the start throws without starting it."
  {:about [start-service! pid-file] :evidence "test" :reads [start-service! pid-file] :kind "guarantee" :source "judged"})

(Claim ownership-before-signal
  "In the :process service's methods, a process known only through a pid file is signalled only when it started no later than the file's last write; a later-started process is left running and only the stale file is removed; a process whose start instant cannot be read is left running, its file is kept, and the call throws."
  {:about [start-service! stop-service!] :evidence "test" :reads [start-service! stop-service!] :kind "guarantee" :source "judged"})

(Claim record-goes-with-its-process
  "The :process service's methods delete its pid file only when the process it names is not running or is shown not to be this instance's; a process that survives its stop keeps its file and the stop throws."
  {:about [stop-service! stop-recorded! pid-file] :evidence "test" :reads [stop-service! stop-recorded! pid-file] :kind "guarantee" :source "judged"})

(Claim down-reaches-the-record
  "stop-session! is run for a Session's down only once that down is committed [service-launch-unawaited], and stops each process a declared :process service's pid file names that is shown to be this instance's own, whether or not session.edn exists and whether or not session.edn's saved pid is the one the file names; a named process whose ownership cannot be shown, or that survives its stop, is left running with its pid file kept and the failure reported."
  {:about [stop-session!] :evidence "test" :owner stop-session! :reads [stop-session!] :kind "guarantee" :source "judged"})

(Claim destroy-keeps-a-live-record
  "destroy! deletes an instance's state dir only when its stop left no pid file in it; a pid file left names a process the stop could not show was gone, and the dir stays as its record."
  {:about [destroy! pid-files] :evidence "test" :reads [destroy! pid-files] :kind "guarantee" :source "judged"})
