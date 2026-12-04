(ns nido.coordinator.record.session-events-test
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.core :as core]
   [nido.coordinator.record.clock :as clock]
   [nido.coordinator.record.session-events :as events]
   [nido.coordinator.record.state :as cstate]))

(defn- with-tmp [f]
  (let [tmp (fs/create-temp-dir)]
    (try (with-redefs [core/nido-root (constantly (str tmp))
                       clock/now-iso  (constantly "2026-10-16T09:00:00Z")]
           (f tmp))
         (finally (fs/delete-tree tmp)))))

(deftest a-session-without-a-log-has-no-events
  (with-tmp
    (fn [_]
      (is (= {:events [] :cursor 0} (events/events-since "never" nil))))))

(deftest events-come-back-in-order-and-the-cursor-reads-on-from-there
  (with-tmp
    (fn [_]
      (is (true? (events/append! "s" {:event :session-start})))
      (events/append! "s" {:event :prompt :prompt "a"})
      (let [{all :events c1 :cursor} (events/events-since "s" nil)]
        (is (= [:session-start :prompt] (map :event all)))
        (is (= "2026-10-16T09:00:00Z" (:at (first all))) "stamped when it carried no time")
        (events/append! "s" {:event :stop})
        (is (= {:events [{:at "2026-10-16T09:00:00Z" :event :stop}] :cursor 3}
               (events/events-since "s" c1))
            "only what came after the cursor")))))

(deftest a-line-that-does-not-parse-is-skipped-and-still-counted
  (with-tmp
    (fn [_]
      (events/append! "s" {:event :prompt})
      (spit (cstate/session-events-path "s") "{:not closed\n" :append true)
      (events/append! "s" {:event :stop})
      (let [{evs :events c :cursor} (events/events-since "s" nil)]
        (is (= [:prompt :stop] (map :event evs)))
        (is (= 3 c) "the cursor never points back into the bad line")))))

(deftest append-never-throws
  (testing "an unwritable log answers false, and the caller — a hook — goes on"
    (with-redefs [cstate/session-events-path (fn [_] "/dev/null/cannot/exist.edn")]
      (is (false? (events/append! "s" {:event :stop}))))))

(deftest a-line-still-being-appended-is-not-counted
  (with-tmp
    (fn [_]
      (events/append! "s" {:event :prompt})
      (spit (cstate/session-events-path "s") "{:event :stop" :append true)
      (let [{evs :events c :cursor} (events/events-since "s" nil)]
        (is (= [:prompt] (map :event evs)))
        (is (= 1 c) "the cursor stops before the unfinished line")
        (spit (cstate/session-events-path "s") "}\n" :append true)
        (is (= [:stop] (map :event (:events (events/events-since "s" c))))
            "read whole once its append completes")))))

(deftest an-append-after-a-torn-line-lands-on-its-own
  (with-tmp
    (fn [_]
      (events/append! "s" {:event :prompt})
      (spit (cstate/session-events-path "s") "{:event :st" :append true)
      (events/append! "s" {:event :stop})
      (is (= [:prompt :stop] (map :event (:events (events/events-since "s" nil))))))))

(deftest a-cwd-written-under-another-home-reads-under-this-one
  ;; A log adopt carried here names the session home it ran in under the legacy home.
  (with-tmp
    (fn [_]
      (events/append! "s" {:event :prompt :prompt "a" :cwd "/m/sessions/brian/feat"})
      (with-redefs [nido.platform.clutch/current (constantly [:clutch {:name "mothership" :home "/m-mothership"
                                                                       :machine "/m"}])]
        (is (= "/m-mothership/sessions/brian/feat" (:cwd (first (:events (events/events-since "s" nil))))))))))

(deftest an-event-names-its-homes-files-relative-to-its-home
  ;; A log adopt or split carries into another home names that home's session, not the old one's.
  (with-tmp
    (fn [a]
      (events/append! "s" {:event :prompt :prompt (str "look at " a "/x") :cwd (str a "/sessions/brian/feat")})
      (is (re-find #":home-relative \"sessions/brian/feat\"" (slurp (cstate/session-events-path "s"))))
      (let [b (str (fs/create-temp-dir))]
        (try
          (fs/create-dirs (fs/path b "session-events"))
          (fs/copy (cstate/session-events-path "s") (fs/path b "session-events" "s.edn"))
          (with-redefs [core/nido-root (constantly b)]
            (let [ev (first (:events (events/events-since "s" nil)))]
              (is (= (str b "/sessions/brian/feat") (:cwd ev)))
              (is (= (str "look at " a "/x") (:prompt ev)) "prose is kept as written")))
          (finally (fs/delete-tree b)))))))

(deftest conversation-logs-name-what-they-could-not-read
  (with-tmp
    (fn [_]
      (events/append! "s" {:event :prompt :cwd "/w"})
      (spit (cstate/session-events-path "s") "{:not closed\n" :append true)
      (events/append! "t" {:event :prompt :cwd "/v" :at "not a time"})
      (let [by (into {} (map (juxt :id identity)) (events/conversation-logs))]
        (is (= [1 "/w" false] ((juxt :unparsed :cwd :untimed-cwd?) (by "s"))))
        (is (= [0 "/v" true] ((juxt :unparsed :cwd :untimed-cwd?) (by "t")))
            "a log `conversations` names no conversation for is still answered, saying why")
        (is (= {:events (:events (by "s")) :cursor 2} (events/events-since "s" nil))
            "events-since answers as it did")))))

(deftest conversation-logs-throw-on-a-directory-that-does-not-list
  (with-tmp
    (fn [_]
      (events/append! "s" {:event :prompt :cwd "/w"})
      (let [d (fs/parent (cstate/session-events-path "s"))]
        (fs/set-posix-file-permissions d "-wx------")
        (try
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"does not list" (events/conversation-logs))
              "every log hidden is not read as no log")
          (finally (fs/set-posix-file-permissions d "rwx------")))))))

(deftest conversation-logs-throw-where-their-directory-cannot-be-looked-at
  (with-tmp
    (fn [_]
      (events/append! "s" {:event :prompt :cwd "/w"})
      (let [d (fs/parent (fs/parent (cstate/session-events-path "s")))]
        (fs/set-posix-file-permissions d "rw-------")
        (try
          (is (thrown? java.io.IOException (events/conversation-logs))
              "an ancestor that denies search hides every log: never read as no log")
          (finally (fs/set-posix-file-permissions d "rwx------")))))))

(deftest a-log-listed-that-does-not-read-is-named
  (with-tmp
    (fn [_]
      (events/append! "s" {:event :prompt :cwd "/w"})
      (events/append! "t" {:event :prompt :cwd "/v"})
      (let [f (cstate/session-events-path "t")]
        (fs/set-posix-file-permissions f "---------")
        (try
          (let [by (into {} (map (juxt :id identity)) (events/conversation-logs))]
            (is (= "/w" (:cwd (by "s"))))
            (is (string? (:unread (by "t"))) "named, not read as a log with no events"))
          (finally (fs/set-posix-file-permissions f "rw-------")))))))
