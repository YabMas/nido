(ns nido.test.locks
  "Other processes that take nido's named locks, for tests of what two processes do with one."
  (:require
   [babashka.classpath :as cp]
   [babashka.fs :as fs]
   [babashka.process :as p]))

(defn process
  "Start a bb process that evaluates `form` with `lock` as `nido.platform.lock`, its locks under `dir`."
  [dir form]
  (p/process ["bb" "--classpath" (cp/get-classpath) "-e"
              (pr-str (list 'do '(require '[nido.platform.lock :as lock] '[babashka.fs :as fs])
                            (list 'with-redefs ['lock/locks-dir (list 'constantly (list 'fs/path (str dir)))] form)))]
             {:out :string :err :string}))

(defn held-elsewhere
  "The answer of `f`, called with the pid of another process that holds lock `lock-name` as `label`
   under `dir` meanwhile, and that is killed after."
  [dir lock-name label f]
  (let [up    (str (fs/create-temp-file {:prefix "nido-held-elsewhere"}))
        _     (fs/delete up)
        other (process dir (list 'when (list 'lock/acquire! lock-name label {})
                                 (list 'spit up "held") '(Thread/sleep 120000)))]
    (try
      (loop [n 0]
        (cond (fs/exists? up) nil
              (or (< 1200 n) (not (p/alive? other)))
              (throw (ex-info "the other process did not take the lock" {:lock lock-name}))
              :else (do (Thread/sleep 50) (recur (inc n)))))
      (f (.pid ^java.lang.Process (:proc other)))
      (finally (.destroyForcibly ^java.lang.Process (:proc other))
               (.waitFor ^java.lang.Process (:proc other))
               (fs/delete-if-exists up)))))
