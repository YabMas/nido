(ns nido.core.legacy-store-move-test
  (:require [clojure.edn]
            [next.jdbc]
            [next.jdbc.result-set]
            [clojure.string]
            [clojure.pprint]
            [clojure.test :refer [deftest is testing]]
            [nido.core.domain :as d]
            [nido.core.domain-test :as dt]
            [nido.core.legacy-store :as store])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn- temp-dir [] (str (Files/createTempDirectory "nido-move-" (make-array FileAttribute 0))))

(defn- commit! [s ws key command]
  (let [before (store/state s ws)
        [state events refused] (d/step before (dt/resolve-command before command))]
    (store/commit! s [{:key key :ws ws :events (or events []) :state state
                       :outcome (or refused {:events (count events)})}])))

(defn- open-unit [s ws k u] (commit! s ws k {:command :open-unit :unit u :project "p" :goal "g"}))

(deftest a-project-group-moves-whole-and-nothing-else-does
  (let [dir (temp-dir)
        from (store/open (str dir "/a.db"))
        to   (store/open (str dir "/b.db"))]
    (try
      (open-unit from "brian/ws-1" "k1" "u1")
      (open-unit from "work:brian/r-1" "k2" "u2")
      (open-unit from "journal:brian/recovery" "k3" "u3")
      (open-unit from "nido/ws-9" "k4" "u4")
      (open-unit from "brianx/ws-2" "k5" "u5")
      (open-unit to "babel/ws-0" "k0" "u0")
      (let [r (store/move-workstreams! from to ["brian"])]
        (is (= ["brian/ws-1" "journal:brian/recovery" "work:brian/r-1"] (sort (:moved r))))
        (is (= ["babel/ws-0" "brian/ws-1" "journal:brian/recovery" "work:brian/r-1"] (store/workstreams to)))
        (is (= ["brianx/ws-2" "nido/ws-9"] (store/workstreams from)) "a project sharing a prefix stays")
        (is (= {:events 1} (store/command-outcome to "k1")))
        (is (nil? (store/command-outcome from "k1")))
        (is (= :open (get-in (store/state to "brian/ws-1") [:units "u1" :status])))
        (is (empty? (store/verify to)))
        (is (empty? (store/verify from)))
        (testing "a re-run moves nothing more"
          (is (= [] (:moved (store/move-workstreams! from to ["brian"]))))))
      (finally (store/close from) (store/close to)))))

(deftest a-destination-holding-a-key-otherwise-refuses-and-changes-neither
  (let [dir (temp-dir)
        from (store/open (str dir "/a.db"))
        to   (store/open (str dir "/b.db"))]
    (try
      (open-unit from "brian/ws-1" "k1" "u1")
      (open-unit to "brian/ws-1" "kx" "other")
      (is (= :held-otherwise
             (try (store/move-workstreams! from to ["brian"]) nil
                  (catch clojure.lang.ExceptionInfo e (:refused (ex-data e))))))
      (is (= ["brian/ws-1"] (store/workstreams from)))
      (is (= :open (get-in (store/state to "brian/ws-1") [:units "other" :status])))
      (finally (store/close from) (store/close to)))))

(deftest a-move-cut-after-the-copy-is-completed-by-a-rerun
  (let [dir (temp-dir)
        from (store/open (str dir "/a.db"))
        to   (store/open (str dir "/b.db"))]
    (try
      (open-unit from "brian/ws-1" "k1" "u1")
      (open-unit to "brian/ws-1" "k1" "u1")
      (is (= ["brian/ws-1"] (:moved (store/move-workstreams! from to ["brian"]))))
      (is (empty? (store/workstreams from)))
      (is (= 1 (count (store/events to "brian/ws-1"))) "held identically, so not copied twice")
      (finally (store/close from) (store/close to)))))

(deftest a-moved-store-gives-out-no-position-the-source-used
  ;; Keys are derived from positions (buffer/wake/conductor-<pos>): a destination counting from its
  ;; own would reach a position a moved key already names, and answer that key's history instead.
  (let [dir (temp-dir)
        from (store/open (str dir "/a.db"))
        to   (store/open (str dir "/b.db"))]
    (try
      (dotimes [i 20] (open-unit from (str "nido/ws-" i) (str "n" i) (str "n" i)))
      (open-unit from "brian/ws-1" "k1" "u1")
      (let [src-max (store/position from)]
        (store/move-workstreams! from to ["brian"])
        (is (< src-max (store/position to)) "the copied event lies beyond every source position")
        (store/close to)
        (let [to2 (store/open (str dir "/b.db"))]
          (try
            (open-unit to2 "babel/ws-0" "k0" "u0")
            (is (= "babel/ws-0" (:ws (last (store/changed-since to2 0)))))
            (is (< (inc src-max) (store/position to2))
                "and so does the next commit, after a restart")
            (finally (store/close to2)))))
      (finally (store/close from)))))

(deftest a-typed-entry-body-names-its-home-s-files-where-it-is-moved
  (let [dir  (temp-dir)
        ha   (str dir "/home a")
        hb   (str dir "/home-b")
        from (store/open (str ha "/core/core.db"))
        to   (store/open (str hb "/core/core.db"))
        body (fn [h] (with-out-str (clojure.pprint/pprint {:format :review :report-path (str h "/runs/r/report.json")
                                                           :note (str "read " h "/runs/r/report.json")})))
        prose (str "# Review\n\nSee " ha "/runs/r/report.json")]
    (try
      (open-unit from "p/ws-1" "k1" "u1")
      (let [evs [{:event :entry-appended :row {:seq 1 :kind :review} :content (body ha)}
                 {:event :entry-appended :row {:seq 2 :kind :note} :content prose}]]
        (store/commit! from [{:key "k2" :ws "p/ws-1" :outcome {:events 2} :events evs
                              :state (d/fold (into (store/events from "p/ws-1") evs))}]))
      (is (= (body ha) (get (store/entry-contents from "p/ws-1" [1]) 1)) "read back as it was written")
      (is (empty? (store/verify from)) "a store keeping an encoded body verifies against its events")
      (store/move-workstreams! from to ["p"])
      (let [{typed 1 md 2} (store/entry-contents to "p/ws-1" [1 2])
            v (clojure.edn/read-string typed)]
        (is (= (str hb "/runs/r/report.json") (:report-path v)) "a whole path names the home it moved into")
        (is (= (str "read " ha "/runs/r/report.json") (:note v)) "a path inside prose is kept as written")
        (is (= prose md) "an untyped entry's text is kept as written"))
      (is (empty? (store/verify to)) "…and so does the store it moved into")
      (store/rebuild! to)
      (is (empty? (store/verify to)) "…and after a rebuild")
      (finally (store/close from) (store/close to)))))

(deftest every-entry-body-reads-back-exactly-as-it-was-appended
  (let [dir    (temp-dir)
        h      (str dir "/home c")
        s      (store/open (str h "/core/core.db"))
        p      (str h "/runs/r/report.json")
        bodies [p                                                  ; wholly a path
                (str "# Review\n\n" p)                             ; prose naming one
                (pr-str {:report-path p})                          ; data as pr-str writes it
                (with-out-str (clojure.pprint/pprint {:report-path p :n [1 2]})) ; as pprint writes it
                (str "{:report-path \"" p "\"   }")                ; data in no form nido writes
                ""]]
    (try
      (open-unit s "p/ws-1" "k1" "u1")
      (let [evs (vec (map-indexed (fn [i b] {:event :entry-appended :row {:seq (inc i) :kind :note} :content b}) bodies))]
        (store/commit! s [{:key "k2" :ws "p/ws-1" :outcome {:events (count evs)} :events evs
                           :state (d/fold (into (store/events s "p/ws-1") evs))}]))
      (is (= (zipmap (range 1 (inc (count bodies))) bodies)
             (store/entry-contents s "p/ws-1" (range 1 (inc (count bodies))))))
      (is (empty? (store/verify s)))
      (store/rebuild! s)
      (is (empty? (store/verify s)) "…and after a rebuild")
      (finally (store/close s)))))

(deftest a-store-at-format-0-is-refused-and-never-converted
  ;; A store a release before format 1 wrote is converted once, outside the core, by the one-off
  ;; job; `open` refuses it rather than write format-1 rows beside its raw entry bodies.
  (let [dir (temp-dir)
        h   (str dir "/home-d")
        db  (str h "/core/core.db")
        p   (str h "/runs/r/report.json")
        s   (store/open db)]
    (try
      (open-unit s "p/ws-1" "k1" "u1")
      (let [evs [{:event :entry-appended :row {:seq 1 :kind :note} :content p}]]
        (store/commit! s [{:key "k2" :ws "p/ws-1" :outcome {:events 1} :events evs
                           :state (d/fold (into (store/events s "p/ws-1") evs))}]))
      ;; as a release before the encoding kept it: the raw text
      (next.jdbc/execute! (:conn s) ["UPDATE entries SET content = ?" p])
      (next.jdbc/execute! (:conn s) ["PRAGMA user_version = 0"])
      (is (= {1 p} (store/entry-contents s "p/ws-1" [1])) "read raw while at format 0")
      (finally (store/close s)))
    (let [e (try (store/open db) nil (catch clojure.lang.ExceptionInfo e e))]
      (is (= {:refused :store-format :format 0 :wants store/format-version}
             (select-keys (ex-data e) [:refused :format :wants])))
      (is (clojure.string/includes? (ex-message e) "scripts/oneoff/2026-12-core-store-format-1")
          "the refusal names the job that converts it"))
    (with-open [c (next.jdbc/get-connection {:dbtype "sqlite" :dbname db})]
      (let [q #(next.jdbc/execute! c [%] {:builder-fn next.jdbc.result-set/as-unqualified-lower-maps})]
        (is (= [p] (map :content (q "SELECT content FROM entries"))) "nothing was rewritten")
        (is (= 0 (:user_version (first (q "PRAGMA user_version")))))))))

(deftest a-new-store-is-created-at-the-format-it-writes
  (let [db (str (temp-dir) "/home-n/core/core.db")]
    (store/close (store/open db))
    (with-open [c (next.jdbc/get-connection {:dbtype "sqlite" :dbname db})]
      (is (= store/format-version
             (:user_version (next.jdbc/execute-one! c ["PRAGMA user_version"]
                                                    {:builder-fn next.jdbc.result-set/as-unqualified-lower-maps})))))
    (store/close (store/open db))))

(deftest a-store-converted-back-reads-as-the-release-before-the-encoding-wrote-it
  ;; A rollback onto a release from before format 1 runs that release over this store: every
  ;; column must hold plain EDN with absolute paths again, and each entry body its raw text.
  (let [dir (temp-dir)
        h   (str dir "/home-r")
        db  (str h "/core/core.db")
        p   (str h "/runs/r/report.json")
        s   (store/open db)]
    (try
      (open-unit s "p/ws-1" "k1" "u1")
      (let [evs [{:event :entry-appended :row {:seq 1 :kind :note} :content p}
                 {:event :entry-appended :row {:seq 2 :kind :note} :content "plain prose"}]]
        (store/commit! s [{:key "k2" :ws "p/ws-1" :outcome {:events 2 :at p} :events evs
                           :state (d/fold (into (store/events s "p/ws-1") evs))}]))
      (finally (store/close s)))
    (is (pos? (store/decode-store! db)))
    (is (zero? (store/decode-store! db)) "a store already at format 0 is left as it is")
    (with-open [c (next.jdbc/get-connection {:dbtype "sqlite" :dbname db})]
      (let [q #(next.jdbc/execute! c [%] {:builder-fn next.jdbc.result-set/as-unqualified-lower-maps})
            raw (pr-str (q "SELECT data FROM events UNION ALL SELECT state FROM workstreams
                            UNION ALL SELECT outcome FROM commands UNION ALL SELECT data FROM summaries"))]
        (is (= 0 (:user_version (first (q "PRAGMA user_version")))))
        (is (not (clojure.string/includes? raw ":home-relative")) "no column names a path relatively")
        (is (= {:events 2 :at p} (clojure.edn/read-string (:outcome (first (q "SELECT outcome FROM commands WHERE key = 'k2'"))))))
        (is (= [p "plain prose"] (map :content (q "SELECT content FROM entries ORDER BY seq")))
            "each entry body its raw text")))
    (testing "it reads as it was, and this release refuses to write it"
      (let [s (store/open-reader db)]
        (try
          (is (= {1 p 2 "plain prose"} (store/entry-contents s "p/ws-1" [1 2])))
          (is (= {:events 2 :at p} (store/command-outcome s "k2")))
          (is (empty? (store/verify s)))
          (finally (store/close s))))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"format 0" (store/open db))))))
