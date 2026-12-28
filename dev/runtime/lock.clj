;; What two containers of a clutch do with one of nido's named locks (`nido.platform.lock`), whose
;; files stand on the clutch's machine volume. Run by verify-clutch.sh in containers of the clutch:
;;   bb --config /opt/nido/src/bb.edn dev/runtime/lock.clj hold <name>   hold it until killed, 100 s at most
;;   … lock.clj ask <name>           whether it was taken, and who held it as it was not; a taken one is dropped
;;   … lock.clj plant <rounds>       a race's rounds: in turn no file, a dead holder's claim, a torn one
;;   … lock.clj race <rounds> <at> [free]   at <at> (ms) and every 20 ms on, take the round's lock and look
;;                                   whether another is inside; `free` goes in without the lock
;;   … lock.clj clean                what a race left
(require '[babashka.fs :as fs] '[nido.platform.lock :as lock])

(def ^:private inside (fs/path (lock/locks-dir) "verify-inside"))
(defn- round-lock [n] (str "verify-race-" n))
(defn- round-file [n] (fs/path (lock/locks-dir) (str (round-lock n) ".lock")))

(defn- race [rounds at free?]
  (let [said (atom {:taken 0 :refused 0 :doubles 0 :late 0})
        note #(swap! said update % inc)]
    (dotimes [n rounds]
      (let [wait (- (+ at (* 20 n)) (System/currentTimeMillis))]
        (if (neg? wait) (when (< wait -10) (note :late)) (Thread/sleep wait)))
      ;; -1: refused at once, where 0 may look once more, 2 s later
      (if-not (or free? (lock/acquire! (round-lock n) "verify's race" {:wait-ms -1}))
        (note :refused)
        (let [mine (fs/path inside (str n))]
          (note :taken)
          (try (fs/create-file mine) (Thread/sleep 6) (fs/delete-if-exists mine)
               (catch java.nio.file.FileAlreadyExistsException _ (note :doubles)))
          (when-not free? (lock/release! (round-lock n))))))
    (let [{:keys [taken refused doubles late]} @said]
      (println "race: taken" taken "refused" refused "doubles" doubles "late" late))))

(let [[mode a b c] *command-line-args*]
  (case mode
    "hold"  (if (lock/acquire! a "verify's holder" {})
              (do (println "held by pid" (:pid (lock/holder a))) (flush) (Thread/sleep 100000))
              (println "not taken"))
    "ask"   (if (lock/acquire! a "verify's asker" {})
              (do (lock/release! a) (println "ask: taken"))
              (let [{:keys [label host pid]} (lock/holder a)] (println "ask: refused, held by" label "in" host "pid" pid)))
    "plant" (do (fs/create-dirs inside)
                (dotimes [n (parse-long a)]
                  (case (mod n 3)
                    0 nil
                    1 (spit (str (round-file n)) (pr-str {:pid 1 :host "gone" :label "killed" :since "2020-01-01T00:00:00Z"}))
                    2 (spit (str (round-file n)) "")))
                (println "planted"))
    "race"  (race (parse-long a) (parse-long b) (= "free" c))
    "clean" (do (fs/delete-tree inside)
                (run! fs/delete-if-exists (fs/glob (lock/locks-dir) "verify-*.lock"))
                (println "clean"))))
