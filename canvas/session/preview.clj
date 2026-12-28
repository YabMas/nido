(ns canvas.session.preview
  "Self-spec: a preview of a session's code. It outlives any one request, which is why it sits here
   rather than in the dashboard: a page frames it, and it does not die with the page."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.vocab.claim :refer [Claim]]
            [fukan.common.typing.malli]))

(Module session-preview
  "A session's code, served as a dashboard by a process of its own.

   It is admitted like any start, as a :preview a person waits on: one that waits for memory is
   answered so, and starts by itself once admitted. It ends with what it was opened for — its chat's
   close, its session's down or destroy, its clutch's down — and by itself once nobody has used it
   for half an hour.

   HIDES how a preview is built — its classpath: the session's worktree, then the serving
   process's dependencies; where it runs: in nido's runtime a Job's container of its own, on a host a
   process of the operator Enclosure; its port, which platform-process picks in the clutch's band and
   holds for the preview until it stops; what it is recorded as, so one a replaced dashboard left is
   found and stopped; and that a refresh is a restart. A caller that frames a preview inside its own
   page reaches it by forwarding; a caller that opens a whole page of the preview asks for its URL,
   so the page and every request it makes are the preview's own — in nido's runtime a host name of
   its own on the dashboard's published port, the one port of the clutch a browser reaches. A preview
   process is a dashboard that hosts no side chat.

   Forwarding starts none. A start whose process does not come up throws and leaves none."
  (Claim a-preview-is-opened-on-the-dashboards-port
    "In nido's runtime the URL a person is given for a session's preview is a host name of its own on the port the clutch's dashboard is published on, never a port of the dashboard's container."
    {:evidence "test" :reads [session-preview url] :kind "guarantee" :source "judged"})
  (Claim a-preview-runs-beside-no-secret
    "In nido's runtime a session's preview, which runs the session's code, runs in a container of its own that mounts neither the clutch's secrets nor its control volume, never in the dashboard's."
    {:evidence "test" :reads [session-preview url refresh! ensure!] :kind "guarantee" :source "judged"})
  (Claim a-preview-is-admitted
    "No preview's process starts before admission leased it as a start of the :preview kind; one that waits longer than a few seconds says so to whoever asked for it, and starts once admitted with nothing asked again, unless it was ended meanwhile."
    {:evidence "test" :reads [session-preview ensure! refresh! waiting? standing] :kind "guarantee" :source "judged"})
  (Claim a-preview-ends
    "A preview is ended with the chat it was opened from, with its session's down or destroy, and in nido's runtime with its clutch's down; and one no request, page or person has used for half an hour is stopped, whichever dashboard started it, counted from when the dashboard that runs now first saw it. One that could not be ended is tried again each minute by the clutch's dashboard until it is, and whoever ran the down or the destroy is told of it. None is stopped as unused while a connection is joined to it: one that opens as it is being stopped waits, and finds none running."
    {:evidence "test" :reads [session-preview stop! hold! unless-destroyed watch! joined!] :kind "guarantee" :source "judged"})
  (Claim a-recorded-preview-is-ended-only-as-itself
    "A preview recorded by its pid is ended only while the process of that pid on this host is the one recorded, by when it started; any other is forgotten and never signalled."
    {:evidence "test" :reads [session-preview stop!] :kind "guarantee" :source "judged"})
  (Operation forward!
    "Answer a ring request as the session's running preview answers it: a 503 where none runs, a 502
     where it does not answer or answers more than nido holds, and nil in a preview's own process.
     Starts none."
    {:signature [:=> [:catn [:project :any] [:session :string] [:req :map]] [:maybe :map]]})
  (Operation for-a-guest?
    "Whether a request reached this preview by a dashboard's forward, and so is asked by the frame that
     shows it, not by a person who has it open under its own name. Pure."
    {:signature [:=> [:catn [:req :map]] :boolean]})
  (Operation standing
    "How the session's preview stands now: serving, starting, waiting for memory, failed and why, none
     starting since the session has ended, or stopped. Starts none."
    {:signature [:=> [:catn [:project :any] [:session :string]]
                 [:map [:status [:enum :serving :starting :waiting :failed :ended :stopped]] [:why {:optional true} :string] [:run {:optional true} :string]]]})
  (Operation ensure!
    "Start the session's preview where none answers, and answer whether it started one."
    {:signature [:=> [:catn [:project :any] [:session :string]] :boolean]})
  (Operation url
    "The URL the person's browser reaches the session's preview on, starting it when it is not
     running; nil in a preview's own process."
    {:signature [:=> [:catn [:project :any] [:session :string]] [:maybe :string]]})
  (Operation running-at
    "Where the running preview of the session a host name's part names is reached, or nil. Starts none."
    {:signature [:=> [:catn [:part :string] [:project :string]] [:maybe [:map [:host :string] [:port :int]]]]})
  (Operation joined!
    "Run a function while a connection is joined to the preview a host name's part names, which keeps
     that preview in use."
    {:signature [:=> [:catn [:part :string] [:project :string] [:f fn?]] :any]})
  (Operation waiting? "Whether what a start threw says the preview waits for memory. Pure."
    {:signature [:=> [:catn [:e :any]] :boolean]})
  (Operation watch! "Have this process, a dashboard, end the previews nobody uses."
    {:signature [:=> [:catn] :any]})
  (Operation refresh! "Restart the session's preview on its worktree as it is."
    {:signature [:=> [:catn [:project :any] [:session :string]] :any]})
  (Operation stop!
    "Stop the session's preview, whichever process of the clutch started it, so none serves it until
     something starts one again."
    {:signature [:=> [:catn [:project :any] [:session :string]] :any]})
  (Operation hold!
    "Say that a session ends, by a down or a destroy: no preview of it starts from here on, whoever
     asks, until one is allowed again."
    {:signature [:=> [:catn [:project :any] [:session :string] [:verb [:enum :down :destroy]]] :any]})
  (Operation allow! "Say that previews of a session may start again, as its up does."
    {:signature [:=> [:catn [:project :any] [:session :string]] :any]})
  (Operation unless-destroyed
    "Run a function that acts on a session's worktree, unless its destroy has begun or its worktree is
     gone; a destroy waits for one that runs."
    {:signature [:=> [:catn [:project :any] [:session :string] [:f fn?]] :any]})
  (Operation previewing?
    "Whether this process is itself a preview — a dashboard serving a session's code, which drives
     no side chat and forwards to no preview of its own."
    {:signature [:=> [:catn] :boolean]})
  (Operation own-names
    "The host names this process, a preview, was started to be reached by; none in any other."
    {:signature [:=> [:catn] [:vector :string]]}))
