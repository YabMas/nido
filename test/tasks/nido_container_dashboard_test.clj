(ns tasks.nido-container-dashboard-test
  "A dashboard-only upgrade keeps the new dashboard only once it answers an HTTP read: a port that
   merely accepts a connection is not a dashboard that serves (main e408cf53's repairs 580f01b3 and
   192b417b, carried into the runtime's move)."
  (:require [clojure.test :refer [deftest is]]
            [org.httpkit.server :as httpkit]
            [tasks.nido-container :as nido-container])
  (:import (java.net InetAddress ServerSocket)))

(deftest a-port-that-only-accepts-is-no-dashboard-that-serves
  (let [ss (ServerSocket. 0 50 (InetAddress/getLoopbackAddress))
        accepted (future (try (.accept ss) (catch Exception _ nil)))]
    (try
      (is (false? (#'nido-container/http-answers? "127.0.0.1" (.getLocalPort ss)))
          "it accepts, and never answers")
      (finally (.close ss) (future-cancel accepted)))))

(deftest a-dashboard-that-answers-serves
  (let [stop (httpkit/run-server (fn [_] {:status 200 :body "ok"}) {:ip "127.0.0.1" :port 0})
        port (:local-port (meta stop))]
    (try
      (is (true? (#'nido-container/http-answers? "127.0.0.1" port)))
      (finally (stop)))))

(deftest a-server-that-fails-every-read-does-not-serve
  (let [stop (httpkit/run-server (fn [_] {:status 503 :body "no"}) {:ip "127.0.0.1" :port 0})
        port (:local-port (meta stop))]
    (try
      (is (false? (#'nido-container/http-answers? "127.0.0.1" port)))
      (finally (stop)))))
