(ns canvas.claims.dashboard-own-pages
  "What a page reaches: what it was handed says, and nothing else does.

   There are two kinds of page. The dashboard's OWN pages are nido's code; they are of its origin,
   hold the person's key and act on nido. A GUEST page is a project's or a session's code, which the
   dashboard only shows: fukan's explorer, a session's app, the catalog's preview. It holds one guest
   address and reaches the one app that address stands for. A page handed neither, another site's,
   reaches nothing.

   Both are the person's decisions. On 2026-12-25, after a form another site could post was shown to
   press their buttons: only the dashboard's own pages act, `only-its-own-pages-act`. On 2026-12-26 the
   guest rule, in these words: \"Only nido's own pages can read nido or act on it. The dashboard may
   also show guest pages, which come from a project or session. A guest page reaches only its own app,
   never nido.\" `a-guest-reaches-its-own-app-alone` says how that is held; its details are not what
   they agreed to."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.ui.surface :refer [foreign-refusal handle-request start! ui-server ui-views wrap-own-pages]]))

(Claim only-its-own-pages-act
  "Of all web pages only the dashboard's own, those of its own origin, read nido or act on it. Every request the dashboard's server gets, a guest's among them, passes wrap-own-pages before any handler, whatever its path, an event stream's and a session's preview's among them, and one refused reaches none. Refused, with 403, one line saying why and one line in the daemon log, are: any request whose Host is not exactly one the dashboard is reached by, on whatever port — localhost, 127.0.0.1 or [::1], in nido's runtime also the name of the dashboard's own container, and in a preview's process the preview's own names; and, of the requests that are not a guest's — a guest's is one under a guest address whose Origin is absent or null, and a-guest-reaches-its-own-app-alone says where it goes — one of any method but GET and HEAD whose Origin is not that Host, port included, or whose Sec-Fetch-Site is neither same-origin nor none; and a GET or HEAD whose Sec-Fetch-Site is neither of those and whose Sec-Fetch-Dest is not document, so another site's page cannot frame the dashboard or load anything from it, Datastar's script included, while a link followed into it opens. A request that carries none of these headers is answered. This holds against web pages, which cannot choose these headers; a program on the machine can send any it likes, and is not held by it."
  {:evidence "test" :owner ui-server :reads [ui-server start! wrap-own-pages foreign-refusal] :kind "guarantee" :source "judged"})

(Claim a-guest-reaches-its-own-app-alone
  "A guest page, a project's or a session's code that the dashboard only shows, reaches the one app its guest address stands for and nothing of nido. A request under a guest address, to a Host the dashboard is reached by, whose Origin is absent or null goes to that app whatever its Sec-Fetch-Site says and whatever its path goes on with, dots and encoded slashes included: one project's explorer, one project's session app, or, of the preview of the catalog's design session, the scene page, its script and its controls' posts, which the preview's own code answers: the dashboard passes on no other request to a preview, and a preview that runs this code answers no other that a dashboard passed on, while the person who opens it under its own host name sees it whole. It is answered with what that app answers, with a notice in its place while it starts or where none runs, or with a refusal; no handler of the dashboard's own sees it, so it reads and acts on nothing of nido, and it is asked for no key. The dashboard follows no redirect for it: one within its app is written under the guest's own address, and one that leads out of the app is refused. All it sets going is its own app: an explorer that is not running is started, reading what it draws first. Nor does it reach another app by the host name a session's app or preview has on the dashboard's port, where each request a page elsewhere sent is refused before the app gets it (an-app-is-asked-by-no-page-elsewhere). Under any other Host it is refused as every request is. At any other address a guest is another site's page, and refused as one; so is a request under a guest address whose Origin names a site, a session app's own among them. The address is all that tells a guest from another site's page: a guest can give its own away, and a program that can ask the dashboard for a page can read those in it, and whoever has one reaches that one app until the dashboard's key changes, and nothing else."
  {:evidence "test" :owner ui-server :reads [ui-server start! wrap-own-pages foreign-refusal handle-request] :kind "guarantee" :source "judged"})

(Claim no-value-is-code-in-a-page
  "Nothing a request names or a record holds is code in a page of the dashboard. A value stands in a Datastar expression as a quoted string, as an encoded part of a request's URL or as a seeded signal's value, each written by the library's one spelling of it, or as part of a signal's name, spelled in letters, digits and underscores; and a project, a workstream or a scope a request names is read only where it has the form of a name."
  {:evidence "test" :owner ui-views :reads [ui-views] :kind "guarantee" :source "judged"})
