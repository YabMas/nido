(ns nido.core.client-test
  "core-client answers as data: with no daemon to speak to, every request is answered
   `Unavailable`, naming the socket, and only a caller's `value!` jobs it into an error."
  (:require [clojure.test :refer [deftest is]]
            [nido.core.client :as client]
            [nido.core.release :as release]
            [nido.platform.core :as core]))

(defn- without-a-daemon [f]
  (let [was (client/local?)]
    (reset! @#'client/local-core false)
    (try
      (with-redefs [client/socket (constantly "/nonexistent/nido-core.sock")
                    client/read-socket (constantly "/nonexistent/nido-core.sock")
                    client/daemon-answers? (constantly true)]
        (f))
      (finally (reset! @#'client/local-core was)))))

(deftest no-daemon-is-answered-not-thrown
  (without-a-daemon
   (fn []
     (let [r (client/state "p/ws-1")]
       (is (client/unavailable? r))
       (is (= "/nonexistent/nido-core.sock" (get-in r [:unavailable :socket]))))
     (is (client/unavailable? (client/states "p/")))
     (is (client/unavailable? (client/entry-contents "p/ws-1" [1])))
     (is (client/unavailable? (client/command! "p/ws-1" "k" {:command :create-workstream})))
     (let [e (try (client/value! (client/state "p/ws-1") :state) nil
                  (catch clojure.lang.ExceptionInfo e e))]
       (is (= :unreachable (:core (ex-data e))) "a caller that needs the value gets an error")
       (is (re-find #"not running at /nonexistent/nido-core.sock" (ex-message e)))))))

(deftest an-upgrade-asked-of-a-core-that-says-nothing-is-answered
  ;; the core an upgrade is asked for to replace may be the one that takes every question and answers none
  (let [path (str "/tmp/nido-mute-" (subs (str (random-uuid)) 0 8) ".sock")
        srv  (doto (java.nio.channels.ServerSocketChannel/open java.net.StandardProtocolFamily/UNIX)
               (.bind (java.net.UnixDomainSocketAddress/of ^String path)))]
    (try
      (with-redefs [client/ctl-socket (constantly path) client/upgrade-ask-ms 100]
        (doseq [verb [:upgrade :land-upgrade]
                :let [r (deref (future (client/runtime! verb {:id "u1"})) 5000 :held)]]
          (is (:silent r) (str verb " " (pr-str r)))
          (is (client/unavailable? r))
          (is (re-find #"did not say within" (str (get-in r [:unavailable :message]))))))
      (finally (.close srv) (.delete (java.io.File. path))))))

(defn- as-a-persons-process
  "Call `f` as a process given no in-process core would, its daemon's socket nowhere: a request
   that reached for the daemon answers `Unavailable`."
  [f]
  (let [was @@#'client/local-core]
    (reset! @#'client/local-core false)
    (try
      ;; nor by its environment, which the suite sets on every child
      (with-redefs [client/socket        (constantly "/nonexistent/nido-core.sock")
                    client/local-by-env? (constantly false)]
        (f))
      (finally (reset! @#'client/local-core was)))))

(deftest a-test-never-reaches-the-daemon
  ;; A test run straight from `bb -e` gets no in-process core from bb nido:test; its fixtures
  ;; once landed in the person's core as workstreams nobody started.
  (as-a-persons-process
   (fn []
     (is (not (client/unavailable? (client/state "p/ws-1")))
         "answered by the in-process core, not the daemon")
     (is (contains? (client/command! "p/ws-1" "k" {:command :create-workstream
                                                   :identity {:project :p :external-refs []
                                                              :created-at "2026-01-01T00:00:00Z"}})
                    :events)))))

(deftest a-process-pointed-elsewhere-never-reaches-the-daemon
  (let [answers? #'client/daemon-answers?
        in-test? #'client/in-a-test?]
    (as-a-persons-process
     (fn []
       (with-redefs [client/in-a-test? (constantly false)]
         (is (true? (answers?)) "the person's own home, outside a test: the daemon answers")
         (with-redefs [core/nido-root (constantly "/tmp/some-other-home")]
           (is (false? (answers?)) "a home the daemon does not serve: never the daemon")))))
    (is (true? (in-test?)) "a running deftest is seen")))

(deftest a-unit-of-work-key-is-no-workstream-key
  (let [k (client/unit-of-work-key :brian "review-queue-ab12")]
    (is (= "work:brian/review-queue-ab12" k))
    (is (client/unit-of-work-key? k))
    (is (nil? (client/split-key k)) "no reader of workstreams takes it for one")
    (is (not (client/unit-of-work-key? (client/ws-key :brian "ws-1"))))
    (is (= ["brian" "ws-1"] (client/split-key (client/ws-key :brian "ws-1"))))))

(deftest a-journal-key-is-no-workstream-key
  (let [k (client/journal-key :nido "improvement")]
    (is (= "journal:nido/improvement" k))
    (is (not (client/workstream-key? k)))
    (is (nil? (client/split-key k)))
    (is (not (client/workstream-key? (client/unit-of-work-key :nido "r"))))
    (is (client/workstream-key? (client/ws-key :nido "ws-1")))))

(deftest a-journal-is-opened-by-its-first-record
  (let [tmp (str (java.nio.file.Files/createTempDirectory "journal" (make-array java.nio.file.attribute.FileAttribute 0)))]
    (with-redefs [core/nido-root (constantly tmp)]
      (let [k (client/journal-key :nido "improvement")]
        (is (= [] (:records (client/records k))))
        (is (:events (client/append-record! k "a1" {:kind :decision :address "x"} 0)))
        (is (= :stale (get-in (client/append-record! k "a2" {:kind :decision :address "y"} 0) [:refused :reason]))
            "an author that read nothing behind the first is refused")
        (is (:events (client/append-record! k "a3" {:kind :landing :commit "c"} 1)))
        (is (= [[1 :decision] [2 :landing]] (map (juxt :seq :kind) (:records (client/records k)))))))))

(deftest records-are-read-by-seq-range-kind-and-prefix
  (let [tmp (str (java.nio.file.Files/createTempDirectory "records" (make-array java.nio.file.attribute.FileAttribute 0)))]
    (with-redefs [core/nido-root (constantly tmp)]
      (let [k (client/journal-key :nido "a")]
        (client/append-record! k "a1" {:kind :decision :address "x"} 0)
        (client/append-record! k "a2" {:kind :landing :commit "c"} 1)
        (client/append-record! k "a3" {:kind :decision :address "y"} 2)
        (is (= {:count 3} (client/record-count k)))
        (is (= [2 3] (map :seq (:records (client/records k {:from 2})))))
        (is (= [1 3] (map :seq (:records (client/records k {:kinds [:decision]})))))
        (is (= [k] (keys (:streams (client/prefix-records "journal:nido/")))))
        (is (= {} (:streams (client/prefix-records "journal:brian/"))))))))

(deftest a-request-awaiting-a-restart-asks-again-until-the-core-serves
  ;; A landing elsewhere restarts the core under a running review loop; the loop's reads pause
  ;; through the gap rather than throwing out of it.
  (let [asked (atom 0)
        served {:state {:closed? false}}]
    (with-redefs [client/ask! (fn [_] (if (< (swap! asked inc) 3)
                                        (client/unavailable "/gone.sock")
                                        served))]
      (is (client/unavailable? (client/state "p/ws-1")) "outside the window: one ask, Unavailable")
      (reset! asked 0)
      (is (= served (binding [client/*restart-wait-ms* 10000] (client/state "p/ws-1")))
          "inside the window: asked again until the core answered")
      (is (= 3 @asked)))))

(deftest a-request-awaiting-a-restart-gives-up-once-the-window-passes
  (with-redefs [client/ask! (fn [_] (client/unavailable "/gone.sock"))]
    (let [r (binding [client/*restart-wait-ms* 600] (client/state "p/ws-1"))]
      (is (client/unavailable? r) "a core still gone past the window is Unavailable, as before"))))

(deftest awaiting-restart-waits-as-long-as-an-upgrade-gives-a-release
  (is (= release/upgrade-timeout-ms
         (client/awaiting-restart (fn [] client/*restart-wait-ms*)))))

(deftest every-core-key-names-its-project
  (is (= "brian" (client/key-project (client/ws-key :brian "ws-1"))))
  (is (= "brian" (client/key-project (client/unit-of-work-key :brian "r-1"))))
  (is (= "brian" (client/key-project (client/journal-key :brian "recovery"))))
  (is (nil? (client/key-project "no-slash"))))

(deftest a-process-that-serves-no-person-sends-nothing-as-a-persons-input
  ;; The intake host shares its senders with the surfaces, which mark what they send a person's.
  (let [sent (atom [])
        background? @#'client/background?
        was @background?]
    (with-redefs-fn {#'client/ask! (fn [req] (swap! sent conj (:input? req)) {:events []})}
      (fn []
        (try
          (reset! background? false)
          (client/command! "p/ws-1" "k1" {:command :close-workstream} {:input? true})
          (client/send-in-background!)
          (client/command! "p/ws-1" "k2" {:command :close-workstream} {:input? true})
          (client/request! {:op :command :key "k3" :ws "p/ws-1" :command {:command :close-workstream} :input? true})
          (is (= [true nil nil] @sent))
          (finally (reset! background? was)))))))
