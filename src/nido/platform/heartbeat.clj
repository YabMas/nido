(ns nido.platform.heartbeat
  "A session container's heartbeat: the file its supervisor touches in the session's state directory
   (`nido.session.container/supervise-script`), which every container of the clutch reads without
   the runtime. Here because the core reads it too, and reaches no band a session is made in.

   HIDES the file's name, and how a heartbeat that stopped is told from one that cannot be read."
  (:require [nido.platform.core :as core])
  (:import (java.nio.file Files LinkOption NoSuchFileException Path)))

(def ^{:malli/schema :int} beat-s
  "How often a container touches its heartbeat, in seconds."
  15)

(def ^{:malli/schema :int} span-ms
  "How long after its last heartbeat a container still reads as running: four beats."
  60000)

(defn ^{:malli/schema [:=> [:cat :Path] :Path]} file
  "The heartbeat of the session whose state directory is `state-dir`."
  [state-dir]
  (str state-dir "/alive"))

(defn ^{:malli/schema [:=> [:cat :Path] [:maybe :int]]} last-beat
  "When the session whose state directory is `state-dir` last touched its heartbeat, in epoch ms;
   nil where there is no such file. Throws where the file system answers anything else."
  [state-dir]
  (try (.toMillis (Files/getLastModifiedTime (Path/of (file state-dir) (into-array String []))
                                             (make-array LinkOption 0)))
       (catch NoSuchFileException _ nil)))

(defn ^{:malli/schema [:=> [:cat :Path [:sequential [:tuple :string :string]]] [:map-of [:tuple :string :string] [:maybe :int]]]}
  beats
  "{[project session] last-beat} of `sessions`, each a [project session], under the nido home
   `home`. A missing file is a nil, a session that is silent; one the file system does not answer
   for is left out. Throws where no session's state directory is there at all, which is a volume gone
   and says nothing of who runs."
  [home sessions]
  (let [root (java.io.File. (str home) "state")]
    (when-not (some #(.isDirectory ^java.io.File %) (.listFiles root))
      (throw (ex-info (str "no session's state is to be seen in " root) {:root (str root)})))
    (into {} (keep (fn [[project session :as k]]
                     (try [k (last-beat (str root "/" (core/keyed-id project session)))]
                          (catch java.io.IOException _ nil))))
          sessions)))
