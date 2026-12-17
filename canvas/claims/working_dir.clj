(ns canvas.claims.working-dir
  "The claims the working-directory design commits nido to (defect-7fef07e1e60b5aa1da10d281,
   phoned home by clutch brian): a process nido starts never inherits a working directory that no
   longer exists — a person who runs a session verb from the session home that verb removes is left
   with one, and every child that inherited it failed.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.platform.launch :as launch]
            [canvas.session.postgres :as pg]))

(Claim started-in-an-existing-directory
  "Every process platform-launch starts runs in a directory chosen as it starts: the one its caller gives, entered by its path; else the directory the calling process was started in, entered by its path, so one removed and made again at that path is the one it runs in; else, where no directory is at that path any longer, the calling user's home directory — never a working directory that no longer exists."
  {:evidence "test" :owner launch/platform-launch
   :reads [launch/call! launch/start-attempt! launch/start-service! launch/start-owned! launch/start-tethered!]
   :kind "guarantee" :source "judged"})

(Claim jj-reads-name-the-repo
  "Every jj command the shared cluster's migration reading runs names the repository it reads — by -R, or as the directory it is started in — so which repository and revision it reads never depends on the calling process's working directory."
  {:evidence "test" :owner pg/session-shared-pg
   :reads [pg/list-main-migration-files pg/materialize-one! pg/main-commit pg/offending-migrations]
   :kind "guarantee" :source "judged"})
