(ns canvas.claims.dashboard-own-pages
  "Whose requests the dashboard answers: its own pages', under its own names. The person decided it
   on 2026-12-25, after a form another site could post was shown to press their buttons."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.ui.surface :refer [foreign-refusal start! ui-server wrap-own-pages]]))

(Claim only-its-own-pages-act
  "Every request the dashboard's server gets passes wrap-own-pages before any handler, whatever its path, an event stream's and a session's preview's among them, and one refused reaches none. Refused, with 403, one line saying why and one line in the daemon log, are: any request whose Host is not localhost, 127.0.0.1 or [::1], on whatever port; one of any method but GET and HEAD whose Origin is not that Host, port included, or whose Sec-Fetch-Site is neither same-origin nor none; and a GET or HEAD whose Sec-Fetch-Site is neither of those and whose Sec-Fetch-Dest is not document, so another site's page cannot frame the dashboard or load from it, while a link followed into it opens. A request that carries none of these headers is answered. This holds against web pages, which cannot choose these headers; a program on the machine can send any it likes, and is not held by it."
  {:evidence "test" :owner ui-server :reads [ui-server start! wrap-own-pages foreign-refusal] :kind "guarantee" :source "judged"})
