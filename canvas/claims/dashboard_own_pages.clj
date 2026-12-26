(ns canvas.claims.dashboard-own-pages
  "Whose requests the dashboard answers: its own pages', under its own names. The person decided it
   on 2026-12-25, after a form another site could post was shown to press their buttons.

   That decision is `only-its-own-pages-act`. The exceptions for the pages the dashboard frames, in
   `framed-pages-are-answered-in-their-frames-alone`, are no part of it: they were added with nido's
   container runtime, which has a browser hold those pages as pages of no origin, and wait for the
   person's word. Struck, the framed explorers, session apps and catalog scenes load nothing."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.ui.surface :refer [foreign-refusal start! ui-server wrap-own-pages]]))

(Claim only-its-own-pages-act
  "Every request the dashboard's server gets passes wrap-own-pages before any handler, whatever its path, an event stream's and a session's preview's among them, and one refused reaches none. Refused, with 403, one line saying why and one line in the daemon log, are: any request whose Host is not exactly one the dashboard is reached by, on whatever port — localhost, 127.0.0.1 or [::1], in nido's runtime also the name of the dashboard's own container, and in a preview's process the preview's own names; one of any method but GET and HEAD whose Origin is not that Host, port included, or whose Sec-Fetch-Site is neither same-origin nor none; and a GET or HEAD whose Sec-Fetch-Site is neither of those and whose Sec-Fetch-Dest is not document, so another site's page cannot frame the dashboard or load from it, while a link followed into it opens. The one exception is what framed-pages-are-answered-in-their-frames-alone says. A request that carries none of these headers is answered. This holds against web pages, which cannot choose these headers; a program on the machine can send any it likes, and is not held by it."
  {:evidence "test" :owner ui-server :reads [ui-server start! wrap-own-pages foreign-refusal] :kind "guarantee" :source "judged"})

(Claim framed-pages-are-answered-in-their-frames-alone
  "A page the dashboard frames as one of no origin asks as another site's page would, so two kinds of request are answered whose Origin is absent or null whatever their Sec-Fetch-Site says: one under the address the dashboard framed that page at, which goes on as one for the one project's explorer or session app, or for the catalog's scene page and its controls' posts, that address stands for, and reaches no other route, dots and encoded slashes in it included; and a read of Datastar's script, a file of the release, which any site can load. Any other request of such a page is refused as another site's, the scene page and its posts at their plain addresses included, and so is one whose Origin names a session app. What stays open: a framed page knows its own address and can send it elsewhere, and a program that can ask the dashboard for a page can read the addresses in it; whoever has one can ask of that one explorer, app or scene page until the dashboard's key changes, and of nothing else. While the catalog's design chat has started, that chat's preview answers the scene page and its posts, running the change's own code in a container without secrets or control access."
  {:evidence "test" :owner ui-server :reads [ui-server start! wrap-own-pages foreign-refusal] :kind "guarantee" :source "judged"})
