(ns canvas.claims.recovery-overview
  "The claims the session-recovery overview design commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the modules
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.source.start-failures :refer [source-start-failures]]
            [canvas.coordinator.view.recoveries :refer [view-recoveries]]
            [canvas.coordinator.work :refer [coordinator-work]]
            [canvas.ui.surface :refer [ui-server ui-views]]))

(Claim overview-derived-on-read
  "session-recovery reads kept failures and the recovery source's readings of its recoveries — recovery runs, archived recovery holders and the recovery journal — on each call and derives the whole overview from them through view-recoveries."
  {:evidence "round" :owner coordinator-work :reads [coordinator-work canvas.coordinator.work/session-recovery] :kind "guarantee" :source "judged"})

(Claim overview-derived-on-read-pure
  "view-recoveries reads nothing itself and stores nothing: its overview is derived from what it is handed."
  {:evidence "round" :owner view-recoveries :reads [view-recoveries canvas.coordinator.view.recoveries/overview] :kind "guarantee" :source "judged"})

(Claim overview-uses-the-sources-decisions
  "The overview's owed failures, in-flight causes and next-due times are the recovery source's owed, in-flight? and due-at applied to the same records and the pacing the clutch's recovery source runs with."
  {:evidence "round" :owner view-recoveries :reads [view-recoveries canvas.coordinator.view.recoveries/overview] :kind "guarantee" :source "judged"})

(Claim feed-is-the-records-in-order
  "The activity feed holds one event for each failure kept, recovery Run fired, recovery Run ended :done or :failed, :session-diagnosis, :session-restored, :blocker, :merged and :pr-opened entry and recovery closure (a close its records hold, or a person's dismissal of it) there is, each at the time its own record carries, ordered newest first with equal times in a fixed order; a page of it is the at most eighty events that follow a position in that order, from the newest when there is none, and names the position of the next older page when events remain, so over the same records following older pages from the newest reaches every event exactly once."
  {:evidence "round" :owner view-recoveries :reads [view-recoveries] :kind "guarantee" :source "judged"})

(Claim operations-carries-recovery-in-one-poll
  "The recovery page (/operations/recovery) and its five-second poll render the recovery section from work/session-recovery, the poll as one SSE event patching #recovery."
  {:evidence "round" :owner ui-server :reads [ui-server canvas.ui.surface/page-routes] :kind "guarantee" :source "judged"})

(Claim operations-carries-recovery-in-one-poll-unreadable
  "When recovery cannot be read the recovery section says so, and the Operations home's recovery card says so too rather than counting zero."
  {:evidence "round" :owner ui-views :reads [ui-views canvas.ui.surface/recovery-fragment canvas.ui.surface/operations-home-cards] :kind "guarantee" :source "judged"})

(Claim feed-page-kept-across-polls
  "The recovery page (/operations/recovery) serves the feed page at the position its URL names, the newest when it names none, and its five-second poll requests that same position, so a person reading an older page is not returned to the newest."
  {:evidence "round" :owner ui-server :reads [ui-server canvas.ui.surface/page-routes] :kind "guarantee" :source "judged"})

(Claim feed-page-kept-across-polls-links
  "The feed page links to the next older page when the view names one and to the newest when it is not on it."
  {:evidence "round" :owner ui-views :reads [ui-views canvas.ui.surface/recovery-fragment] :kind "guarantee" :source "judged"})

(Claim one-row-one-state
  "Each cause with an owed failure or a recovery run not yet over is one row with exactly one state — needs-you when its latest recovery run stopped for a person, else recovering when one is queued or running, else waiting when its next due time is after now, else owed — and a cause with neither is a row only when its latest recovery ended within the last seven days, restored when it ended :done and dismissed otherwise."
  {:evidence "round" :owner view-recoveries :reads [view-recoveries] :kind "guarantee" :source "judged"})

(Claim due-at-answers-when
  "due-at answers when a cause may next be recovered from its recovery runs, oldest first: after k runs in a row at the end that left it owed, the last one's end plus the poll interval doubled k-1 times, capped at the ceiling; nil when the latest did not leave it owed. due? holds exactly when due-at is nil or not after the given time."
  {:evidence "round" :owner source-start-failures :reads [source-start-failures] :kind "guarantee" :source "judged"})
