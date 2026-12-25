(ns nido.session.preview-test
  (:require
   [babashka.classpath :as cp]
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is]]
   [nido.platform.core :as core]
   [nido.platform.process :as proc]
   [org.httpkit.client :as http]
   [nido.session.preview :as pv]))

(deftest releasing-a-preview-forgets-every-copy-of-its-port
  ;; A refresh that fails releases the preview's port; a later start must pick one again, never
  ;; bind the cached or recorded copy another owner may since have been handed.
  (let [k ["p" (str "s-" (random-uuid))] released (atom [])
        f (#'pv/pid-file k)]
    (with-redefs [proc/release-ports! (fn [o] (swap! released conj o))]
      (swap! @#'pv/previews assoc k {:port 4242 :pid nil :code "/x"})
      (fs/create-dirs (fs/parent f))
      (spit f (pr-str {:pid 999999999 :port 4242}))
      (#'pv/release! k)
      (is (nil? (get @@#'pv/previews k)) "the cached entry is gone")
      (is (not (fs/exists? f)) "the recorded port is gone")
      (is (= [(str "preview:" (first k) "/" (second k))] @released)))))

(deftest a-recorded-port-is-never-bound-again
  ;; A record carried from another band — adopt moves the legacy home's — names a port no ledger of
  ;; this clutch holds: a start takes the port platform-process picks.
  (let [k ["p" (str "s-" (random-uuid))] started (atom nil)
        f (#'pv/pid-file k)]
    (fs/create-dirs (fs/parent f))
    (spit f (pr-str {:pid 999999999 :port 24242}))
    (with-redefs [pv/free-port (constantly 9123)
                  pv/code-dir  (constantly "/code")
                  pv/start!    (fn [_ _ port] (reset! started port) (str "http://localhost:" port))]
      (#'pv/url "p" (second k))
      (is (= 9123 @started))
      (is (not (fs/exists? f)) "the record is forgotten"))))

(deftest a-preview-that-will-not-start-gives-its-port-back
  ;; The port is held for the preview from the pick; a start that throws leaves nothing on it.
  (let [k ["p" (str "s-" (random-uuid))] released (atom [])]
    (with-redefs [pv/free-port          (constantly 9124)
                  pv/code-dir           (constantly "/code")
                  pv/start!             (fn [& _] (throw (ex-info "load error" {})))
                  proc/release-ports!   (fn [o] (swap! released conj o))]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"load error" (#'pv/url "p" (second k))))
      (is (= [(str "preview:" (first k) "/" (second k))] @released)))))

(deftest a-start-that-throws-after-caching-its-process-stops-it-before-letting-the-port-go
  ;; The pid record is written after the process is cached; a start that throws in between has
  ;; recorded it nowhere else, so the cleanup must stop the cached one before releasing its port.
  (let [k ["p" (str "s-" (random-uuid))]
        live (.start (ProcessBuilder. ^java.util.List ["sleep" "30"]))]
    (try
      (with-redefs [pv/free-port        (constantly 9125)
                    pv/code-dir         (constantly "/code")
                    pv/start!           (fn [k _ port]
                                          (swap! @#'pv/previews assoc k {:port port :pid (.pid ^Process live) :code "/code"})
                                          (throw (ex-info "pid file not written" {})))
                    proc/release-ports! (fn [_] nil)]
        (is (thrown? clojure.lang.ExceptionInfo (#'pv/url "p" (second k))))
        (is (not (.isAlive ^Process live)) "the cached process is stopped")
        (is (nil? (get @@#'pv/previews k))))
      (finally (.destroyForcibly ^Process live)))))

(deftest a-preview-serves-the-whole-dashboard-from-the-sessions-code
  ;; A real preview of a tree holding what this one holds, so a library the dashboard comes to
  ;; require is on its classpath or this fails, whichever library it is.
  (let [wt (str (fs/create-temp-dir)) session (str "s-" (random-uuid))]
    (try
      (doseq [d ["src" "resources" "libraries"]]
        (fs/create-sym-link (fs/path wt d) (fs/path (core/loaded-root) d)))
      (with-redefs [pv/code-dir (constantly wt)]
        (let [cp (#'pv/classpath wt)
              r  @(http/get (str (pv/url "p" session) "/_catalog") {:timeout 15000})]
          (is (not (str/includes? cp (str (core/loaded-root) "/"))) "nothing of the code this process runs")
          (is (= 200 (:status r)) (str (:error r)))))
      (finally (pv/stop! "p" session)
               (fs/delete-tree wt)))))

(deftest a-preview-started-from-a-release-runs-none-of-the-release
  ;; A dashboard runs a release's copy of nido, whose marked source is the checkout it was copied
  ;; from: what is the session's to supply is told by the copy, never by the checkout.
  (with-redefs [core/loaded-root     (constantly "/home/core/releases/r1")
                core/nido-source-dir (constantly "/checkout")
                cp/get-classpath     (constantly (str/join ":" ["/home/core/releases/r1/src"
                                                                "/home/core/releases/r1/resources"
                                                                "/home/core/releases/r1/test"
                                                                "/m2/malli.jar"
                                                                "/gitlibs/lexicon/src"
                                                                "/home/core/releases/r1/libraries/dock/src"
                                                                "/home/core/releases/r1/libraries/dock/resources"]))]
    (is (= ["/wt/src" "/wt/resources" "/wt/test" "/m2/malli.jar" "/gitlibs/lexicon/src"
            "/wt/libraries/dock/src" "/wt/libraries/dock/resources"]
           (str/split (#'pv/classpath "/wt") #":")))))

(deftest a-preview-started-through-a-link-to-a-release-runs-none-of-the-release
  ;; The installed dashboard runs `core/dashboard`, a link to its release: its own paths name the
  ;; link, and its libraries' the release the link points at.
  (let [home (str (fs/canonicalize (fs/create-temp-dir)))
        rel  (str (fs/path home "releases" "r1"))
        link (str (fs/path home "dashboard"))]
    (try
      (fs/create-dirs (fs/path rel "libraries" "dock" "src"))
      (fs/create-sym-link link rel)
      (with-redefs [core/loaded-root (constantly link)
                    cp/get-classpath (constantly (str/join ":" [(str link "/src") (str link "/resources")
                                                                (str link "/test") "/m2/malli.jar"
                                                                (str rel "/libraries/dock/src")]))]
        (is (= ["/wt/src" "/wt/resources" "/wt/test" "/m2/malli.jar" "/wt/libraries/dock/src"]
               (str/split (#'pv/classpath "/wt") #":"))))
      (finally (fs/delete-tree home)))))
