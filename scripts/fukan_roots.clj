(ns scripts.fukan-roots
  "fukan's CLI, with the code read from more than one source root.

   fukan's command line takes one `--src`, and its default composition root registers its fact
   extractor over that one root. nido's code has a second root, libraries/dock/src, outside src/
   because the dock library loads from its own deps.edn. This registers the same extractor fukan
   registers — the Clojure code plane and the Lexicon domain plane — over `--src` and every root
   the worktree's fukan.edn lists as `:extra-src`, then hands the arguments to fukan's CLI
   unchanged. Run from the worktree root, as nido.design.check runs it."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [fukan.cli :as cli]
            [fukan.common.extraction.core :as target]
            [fukan.common.extraction.lexicon :as lexicon]
            [fukan.infra.model]
            [fukan.model.extraction :as extraction]))

(defn- extra-roots []
  (let [f (io/file "fukan.edn")]
    (when (.isFile f)
      (vec (filter #(.isDirectory (io/file %)) (:extra-src (edn/read-string (slurp f))))))))

(defn -main [& args]
  (let [extra (extra-roots)]
    (extraction/register-fact-extractor!
     ;; `root` is what fukan was handed as --src: one source root, or several paths as a vector,
     ;; as fukan's own extractor takes it. The extra roots join a whole-tree reading only — one
     ;; that names a single directory; a reading that names its paths reads those paths alone.
     (fn [root]
       (let [roots (if (sequential? root)
                     (vec root)
                     (into [root] (when (.isDirectory (io/file (str root))) extra)))]
         {:planes {"code"   (:roots (target/extract-roots roots))
                   "domain" (:roots (lexicon/extract-roots roots))}})))
    (apply cli/-main args)))
