(ns canvas.tasks.nido-release
  "Self-spec: `tasks.nido-release` — `bb nido:release`, a person cutting a release of nido.

   A release is a commit of nido's main whose full verification is green, published as a tag
   `release/<yyyy-mm-dd>-<n>` on origin, where every machine's clutch can read it. The mothership's
   services follow main through its landings; every other clutch upgrades only onto releases, so
   this verb is what moves them. Nothing cuts one on a timer: the nightly verification only
   records verdicts."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.platform.clutch :as clutch]
            [canvas.platform.jj :as jj]
            [canvas.platform.project :as project]
            [canvas.platform.verdict :as verdict]
            [fukan.common.typing.malli]))

(Module nido-release
  "`bb nido:release [:rev <commit>]`: release a commit of origin's main.

   HIDES how the tag is made and pushed, and how the next tag's name is read from the release tags
   origin already holds."
  (Operation release
    "Refuse, exit 2, outside the mothership (or the legacy home). Run the rest holding the release
     lock of the nido project's registered checkout: while another release holds it, refuse, exit 2,
     naming that release, having fetched and published nothing. Fetch origin in that checkout; resolve :rev (main@origin when not given) to a full commit id,
     refusing one that is not an ancestor of main@origin. Read its verdict; when it has none, run
     `bb nido:verify :rev <commit>` as a child and read the verdict it recorded. Refuse, naming the
     verdict and its failing tests or why, unless that verdict is green. Refuse a commit a release
     tag already names. Otherwise publish the tag `next-tag` names on the commit, by a push that
     only creates: origin refuses it when it holds that name already, and a release that lost the
     name to another reads origin's tags again and takes the next one, up to ten names; when all ten
     were taken, fail, exit 1, saying on stderr that no free name could be found. Once the tag is
     published, read origin's tags again: when another release tag names the commit — another
     release, from another checkout and on another date, published it at the same time — refuse,
     exit 2, naming the tag that released the commit, and leave both tags as origin holds them: a
     published tag is never moved or deleted. A fetch of origin that fails, before or after the push,
     fails the release, exit 1. Print the tag; exit 0 only once origin holds it, and no other release
     tag, on the commit. Refusals and failures are said on stderr."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [next-tag clutch/current jj/fetch-origin! jj/jj! project/get-project verdict/verdict-of]})
  (Operation next-tag
    "The name of the next release tag cut on `date` (yyyy-mm-dd), given the release tags that
     exist: `release/<date>-<n>`, n one more than the largest n among that date's tags, 1 when there
     is none."
    {:signature [:=> [:catn [:date :string] [:existing [:sequential :string]]] :string]}))
