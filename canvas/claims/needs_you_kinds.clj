(ns canvas.claims.needs-you-kinds
  "The claims the needs-you-kinds design commits nido to: the dashboard says what needs the person
   as four kinds — ask, landing, system error and unread chat — each with its own top-bar icon,
   count and list, scoped to the focused project.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements it
   is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.work :refer [coordinator-work read-gates Gate all-gates]]
            [canvas.boot.attention :refer [boot-attention]]
            [canvas.ui.side-chat :refer [ui-side-chat unseen]]
            [canvas.ui.surface :refer [ui-components-state ui-components-row needs-page needs-fragment
                                       ui-server ui-views shell rail-status-fragment]]))

(Claim kind-marks-in-state-level
  "Each kind has one mark in the state level, and every surface says that kind with it: a raised hand for an ask, a rocket for a landing, an octagon with an exclamation for a system error, and a speech bubble for an unread chat; each is a 24-unit stroked SVG in currentColor, coloured --needs, titled with the kind's needs-words unless its caller says how this one waits."
  {:evidence "round" :owner ui-components-state :reads [canvas.ui.surface/kind-mark canvas.ui.surface/needs-kind-mark] :kind "guarantee" :source "judged"})

(Claim gate-kinds-unchanged
  "read-gates and its Gate are unchanged by this: every card carries its :project and exactly one :needs of :ask, :landing or :system-error, and the three gate kinds the chrome counts and lists are those cards grouped by :needs."
  {:evidence "round" :owner coordinator-work :reads [read-gates Gate] :kind "guarantee" :source "judged"})

(Claim chat-kind-is-unseen
  "The unread-chat kind is exactly what unseen publishes, unchanged: one item per workstream with a side chat pinned to it that ended a turn, or began waiting on a permission, after the person last had it open, counted under that workstream's project. Having the chat open in the side panel is what reads it; an item also leaves when nothing is left for the person there — its permission answered — or when its chat no longer belongs to the workstream, closed or unpinned. A chat that follows the person or is pinned to a page, and the conductor's workstream chat, count nowhere."
  {:evidence "round" :owner ui-side-chat :reads [unseen ui-side-chat] :kind "guarantee" :source "judged"})

(Claim list-per-kind
  "The home page lists the focused project's items only. With no kind named, it shows one section per kind, in the icons' order, each headed by its kind's mark and count; with a kind named in the request, it shows that kind's section alone. An unread-chat item links to the workstream its chat is pinned to."
  {:evidence "round" :owner ui-views :reads [needs-page needs-fragment] :kind "guarantee" :source "judged"})

(Claim notifications-read-all-gates
  "The daemon announces desktop notifications from coordinator-work's all-gates, every project's, and reads nothing of the dashboard: no focus, no scope, no tally and no side chat's news reaches them."
  {:evidence "round" :owner boot-attention :reads [boot-attention canvas.boot.attention/items] :kind "guarantee" :source "judged"})

(Claim one-tally
  "For every page and fragment handed the tally, ui-server counts what needs the person once for that request, into a tally by project and kind; every kind's top-bar count, every home section and every drop-down mark rendered there is read from it, and rail-status-fragment patches the counts and the drop-down marks from the same tally."
  {:evidence "round" :owner ui-server :reads [canvas.ui.surface/handle-request ui-server] :kind "guarantee" :source "judged"})

(Claim icon-per-kind
  "Wherever a page is handed the tally, the top bar shows four icons — ask, landing, system error, unread chat, in that order — each beside the focused project's count of that kind alone and linking to the home page's list of that kind for that project. An icon is always shown, dimmed with the zero-style count when its kind has nothing."
  {:evidence "round" :owner ui-views :reads [shell ui-views] :kind "guarantee" :source "judged"})

(Claim switcher-marks-needs
  "Where shell is handed the projects and the tally, each drop-down entry for a project with at least one item of any of the four kinds carries the --needs needs-you dot and that project's count summed over the kinds; an entry for a project with none carries no dot."
  {:evidence "round" :owner ui-views :reads [ui-views] :kind "guarantee" :source "judged"})

(Claim unreadable-is-never-zero
  "A project whose gates could not be read is never shown as having nothing for the person: wherever its gate kinds' counts or its drop-down entry are shown, they are marked not fully read (a trailing ?), and its home list names it as not loaded."
  {:evidence "round" :owner ui-views :reads [rail-status-fragment needs-fragment ui-views] :kind "guarantee" :source "judged"})
