(ns nido.core.api-test
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is testing]]
            [nido.core.api :as api])
  (:import [java.net StandardProtocolFamily UnixDomainSocketAddress]
           [java.nio.channels ServerSocketChannel]))

(deftest a-daemon-that-takes-the-connection-and-says-nothing-does-not-answer
  ;; its process stuck, the kernel still takes connections for it: a read of its reply never ends
  (let [dir    (str (fs/create-temp-dir {:prefix "api"}))
        socket (str dir "/s")]
    (try
      (testing "none listens"
        (is (nil? (api/answer-of socket))))
      (with-open [server (ServerSocketChannel/open StandardProtocolFamily/UNIX)]
        (.bind server (UnixDomainSocketAddress/of socket))
        (with-redefs [api/answer-ms 200]
          (is (nil? (deref (future (api/answer-of socket)) 10000 ::still-waiting)))))
      (finally (fs/delete-tree dir)))))
