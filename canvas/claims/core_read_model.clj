(ns canvas.claims.core-read-model
  "The claims the core read model commits nido to: what runs on a workstream is read from the core,
   never from a lock a process holds or a session being up. Each Claim's name is the claim's id,
   its docstring the statement, and its :reads the elements it is about."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.lane.drive :refer [status]]
            [canvas.coordinator.view.activity :refer [of observe]]
            [canvas.coordinator.work :refer [coordinator-work list-workstreams]]))

(Claim what-runs-from-the-core
  "An open workstream row's :live and the core's part of its :doing are read from the core's committed state of its workstream: :live exactly while the core's activity on it is :working, :waiting-memory, :deciding or :starting and no pause stands; :doing is the core's activity — labelled, while that activity is :working, by what the activity claim says [claim-labels-a-working-turn] — or, while the core does nothing on a :shipping row, a merge waiting its turn, which is underway but not live; :needs-you holds whenever the core holds an operator ask open, owed-by then being :person, and besides for what the activity's other categories name (owed-by-the-person-is-needs-you); :paused while a person's pause stands or a person holds every open unit. No Run, Run lock, activity claim or session being up makes a row :live or underway."
  {:evidence "test" :owner canvas.coordinator.view.activity/view-activity :reads [of canvas.coordinator.view.activity/Activity] :kind "guarantee" :source "judged"})

(Claim what-runs-from-the-core-status-says-no-runs
  "status answers the position, owed-by, activation and pause a workstream's work records say, and nothing about what runs."
  {:evidence "test" :owner canvas.coordinator.lane.drive/lane-pipeline :reads [status] :kind "guarantee" :source "judged"})

(Claim claim-labels-a-working-turn
  "While the core's activity on an open workstream is :working, a held activity claim against it is what the row's :doing says, with its review round's :progress when its report can be read; at any other time no claim is read, and a row whose claim it shows is recomputed when the claim's report is rewritten."
  {:evidence "test" :owner canvas.coordinator.view.activity/view-activity :reads [of observe] :kind "guarantee" :source "judged"})

(Claim stall-is-the-cores
  "An open workstream's row reads :stalled exactly when the observation coordinator-work builds of it meets the stall condition [stall-needs-you-as-error] states, and then needs the person as a :system-error; a move the person owes, a release candidate's landing included, and a session that failed to start need the person otherwise, a move nobody owes waits on nothing, and a row whose :waits-on names a deliberate wait waits on it, none of them stalled."
  {:evidence "test" :owner canvas.coordinator.view.activity/view-activity :reads [of canvas.coordinator.view.activity/Observation] :kind "guarantee" :source "judged"})
