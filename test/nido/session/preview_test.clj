(ns nido.session.preview-test
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is]]
   [nido.platform.process :as proc]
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
