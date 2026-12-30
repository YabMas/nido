(ns nido.platform.plain-http-test
  "A request nido's gates read is one that reads one way only: every looser spelling HTTP servers
   tolerate is refused, and none is mended."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.platform.plain-http :as http]))

(defn- in [^String s] (java.io.ByteArrayInputStream. (.getBytes s "ISO-8859-1")))

(defn- request [s]
  (let [{:keys [head refused]} (http/read-head (in s))]
    (if refused {:refused refused} (http/parse-head head))))

(deftest a-plain-request-is-read
  (is (= {:method "POST" :path "/v1.47/images/nido-pin:ab/tag" :params {"repo" "a/b c" "tag" "é"}
          :headers [["Host" "d"] ["Content-Length" "0"] ["User-Agent" "x y"]] :framing {:length 0}}
         (request "POST /v1.47/images/nido-pin:ab/tag?repo=a%2Fb+c&tag=%C3%A9 HTTP/1.1\r\nHost: d\r\nContent-Length: 0\r\nUser-Agent:  x y \r\n\r\n")))
  (is (= {:chunked true} (:framing (request "POST /build HTTP/1.1\r\nHost: d\r\nTransfer-Encoding: chunked\r\n\r\n"))))
  (is (nil? (http/read-head (in ""))) "a connection that says nothing"))

(deftest a-host-is-a-plain-name-or-address
  (let [ask #(request (str "GET /_ping HTTP/1.1\r\nHost: " % "\r\n\r\n"))]
    ;; the last is what a docker client sends of a socket's path
    (doseq [h ["d" "docker" "api.moby.localhost" "nido-c1-gate:2375" "127.0.0.1:2375" "[::1]:2375" "[fe80::1]" "%2Fvar%2Frun%2Fdocker.sock"]]
      (is (= "/_ping" (:path (ask h))) h))
    (doseq [h ["a b" "a,b" "d/x" "u@d" "d:" "d:x" "d:1:2" "[::1" "::1" "http://d"]]
      (is (= "a request's Host is not a plain name or address" (:refused (ask h))) (pr-str h)))))

;; the literal request buildx opens its connection to the builder with: it names no host in the one Host
;; line it must send (RFC 9112 §3.2), which no reader can take for a name
(deftest a-host-line-that-names-nothing-reads-one-way
  (is (= {:method "POST" :path "/grpc" :params {} :framing {:length 0}
          :headers [["Host" ""] ["User-Agent" "moby-client/v0.6.0 linux/arm64"] ["Content-Length" "0"]
                    ["Connection" "Upgrade"] ["Upgrade" "h2c"]]}
         (request (str "POST /grpc HTTP/1.1\r\nHost: \r\nUser-Agent: moby-client/v0.6.0 linux/arm64\r\n"
                       "Content-Length: 0\r\nConnection: Upgrade\r\nUpgrade: h2c\r\n\r\n")))))

(deftest a-request-that-reads-two-ways-is-refused
  (doseq [[what s]
          {"bare line feeds" "GET /_ping HTTP/1.1\nHost: d\n\n"
           "one bare line feed" "GET /_ping HTTP/1.1\r\nHost: d\nX: y\r\n\r\n"
           "a bare carriage return in a value" "GET /_ping HTTP/1.1\r\nHost: d\r\nX: a\rb\r\n\r\n"
           "a folded line" "GET /_ping HTTP/1.1\r\nHost: d\r\nX: a\r\n b\r\n\r\n"
           "a space before the colon" "GET /_ping HTTP/1.1\r\nHost : d\r\n\r\n"
           "a line with no colon" "GET /_ping HTTP/1.1\r\nHost: d\r\nX\r\n\r\n"
           "a tab" "GET /_ping HTTP/1.1\r\nHost:\td\r\n\r\n"
           "a no-break space" "GET /_ping HTTP/1.1\r\nHost: d\r\nContent-Type: \u00a0text/plain\r\n\r\n"
           "a NUL" "GET /_ping HTTP/1.1\r\nHost: d\u0000\r\n\r\n"
           "two lengths that differ" "POST /build HTTP/1.1\r\nHost: d\r\nContent-Length: 1\r\nContent-Length: 2\r\n\r\n"
           "two lengths alike" "POST /build HTTP/1.1\r\nHost: d\r\nContent-Length: 1\r\ncontent-length: 1\r\n\r\n"
           "a length and chunks" "POST /build HTTP/1.1\r\nHost: d\r\nContent-Length: 1\r\nTransfer-Encoding: chunked\r\n\r\n"
           "a length with a sign" "POST /build HTTP/1.1\r\nHost: d\r\nContent-Length: +5\r\n\r\n"
           "a negative length" "POST /build HTTP/1.1\r\nHost: d\r\nContent-Length: -5\r\n\r\n"
           "a length that is no number" "POST /build HTTP/1.1\r\nHost: d\r\nContent-Length: 5,5\r\n\r\n"
           "an empty length" "POST /build HTTP/1.1\r\nHost: d\r\nContent-Length:\r\n\r\n"
           "another encoding first" "POST /build HTTP/1.1\r\nHost: d\r\nTransfer-Encoding: x, chunked\r\n\r\n"
           "chunked in capitals" "POST /build HTTP/1.1\r\nHost: d\r\nTransfer-Encoding: Chunked\r\n\r\n"
           "chunked twice" "POST /build HTTP/1.1\r\nHost: d\r\nTransfer-Encoding: chunked\r\nTransfer-Encoding: chunked\r\n\r\n"
           "a trailer announced" "POST /build HTTP/1.1\r\nHost: d\r\nTransfer-Encoding: chunked\r\nTrailer: X\r\n\r\n"
           "HTTP/1.0" "POST /build HTTP/1.0\r\nHost: d\r\nTransfer-Encoding: chunked\r\n\r\n"
           "no version" "GET /_ping\r\nHost: d\r\n\r\n"
           "extra words" "GET /_ping x HTTP/1.1\r\nHost: d\r\n\r\n"
           "two spaces" "GET  /_ping HTTP/1.1\r\nHost: d\r\n\r\n"
           "a method in small letters" "get /_ping HTTP/1.1\r\nHost: d\r\n\r\n"
           "an absolute target" "GET http://d/_ping HTTP/1.1\r\nHost: d\r\n\r\n"
           "a target of two slashes" "GET //_ping HTTP/1.1\r\nHost: d\r\n\r\n"
           "a doubled slash" "GET /containers//json HTTP/1.1\r\nHost: d\r\n\r\n"
           "a dot segment" "GET /containers/./json HTTP/1.1\r\nHost: d\r\n\r\n"
           "a parent segment" "GET /containers/x/../json HTTP/1.1\r\nHost: d\r\n\r\n"
           "a parent segment last" "GET /containers/.. HTTP/1.1\r\nHost: d\r\n\r\n"
           "an escaped slash" "GET /containers/a%2Fb/json HTTP/1.1\r\nHost: d\r\n\r\n"
           "escaped dots" "GET /containers/%2e%2e/json HTTP/1.1\r\nHost: d\r\n\r\n"
           "a plus in the path" "DELETE /volumes/a+b HTTP/1.1\r\nHost: d\r\n\r\n"
           "a semicolon in the query" "POST /build?a=1;networkmode=host HTTP/1.1\r\nHost: d\r\n\r\n"
           "a fragment" "POST /build?a=1#b HTTP/1.1\r\nHost: d\r\n\r\n"
           "a bad escape" "POST /build?a=%zz HTTP/1.1\r\nHost: d\r\n\r\n"
           "an escape with a sign" "POST /build?a=%+f HTTP/1.1\r\nHost: d\r\n\r\n"
           "an escape cut off" "POST /build?a=%2 HTTP/1.1\r\nHost: d\r\n\r\n"
           "an escape that is not UTF-8" "POST /build?a=%ff HTTP/1.1\r\nHost: d\r\n\r\n"
           "an escaped line feed" "POST /build?a=%0a HTTP/1.1\r\nHost: d\r\n\r\n"
           "a parameter with no =" "GET /containers/json?all HTTP/1.1\r\nHost: d\r\n\r\n"
           "one beside another that has it" "POST /build?t=a&nocache HTTP/1.1\r\nHost: d\r\n\r\n"
           "an empty parameter" "POST /build?a=1&&b=2 HTTP/1.1\r\nHost: d\r\n\r\n"
           "a parameter twice" "POST /build?t=a&t=b HTTP/1.1\r\nHost: d\r\n\r\n"
           "a parameter twice, once escaped" "POST /build?t=a&%74=b HTTP/1.1\r\nHost: d\r\n\r\n"
           "a header twice" "POST /build HTTP/1.1\r\nHost: d\r\nContent-Type: a\r\ncontent-type: b\r\n\r\n"
           "no Host" "GET /_ping HTTP/1.1\r\n\r\n"
           "two Hosts" "GET /_ping HTTP/1.1\r\nHost: d\r\nHost: e\r\n\r\n"
           "an unknown expectation" "POST /build HTTP/1.1\r\nHost: d\r\nExpect: 200-ok\r\n\r\n"
           "a head cut off" "GET /_ping HTTP/1.1\r\nHost: d\r\n"
           "a head without end" (str "GET /_ping HTTP/1.1\r\nHost: " (apply str (repeat 70000 "a")))}]
    (is (string? (:refused (request s))) what))
  (is (= ["a" "b"] (map second (rest (:headers (request (str "POST /session HTTP/1.1\r\nHost: d\r\nX-Docker-Expose-Session-Grpc-Method: a\r\n"
                                                              "X-Docker-Expose-Session-Grpc-Method: b\r\n\r\n"))))))
      "but BuildKit's session names each of its methods"))

(deftest a-body-is-read-to-its-end-and-no-further
  (let [s (in "2\r\nab\r\n1\r\nc\r\n0\r\n\r\nGET /")]
    (is (= "abc" (String. ^bytes (http/read-body s {:chunked true} 10))))
    (is (= "GET /" (slurp s)) "what stands behind it is left"))
  (is (= "ab" (String. ^bytes (http/read-body (in "abc") {:length 2} 10))))
  (doseq [[framing s limit] [[{:length 11} "" 10] [{:chunked true} "b\r\nabcdefghijk\r\n0\r\n\r\n" 10]
                             [{:chunked true} "2 \r\nab\r\n0\r\n\r\n" 10] [{:chunked true} "-1\r\n" 10] [{:chunked true} "\r\n" 10]
                             [{:chunked true} "100000000\r\n" 10] [{:chunked true} "2\r\nabX\r\n" 10] [{:chunked true} "0\r\nX: y\r\n\r\n" 10]]]
    (is (= :refused (try (http/read-body (in s) framing limit) (catch clojure.lang.ExceptionInfo e (some #{:refused} (keys (ex-data e))))))
        (pr-str framing s)))
  (is (:cut (try (http/read-body (in "a") {:length 2} 10) (catch clojure.lang.ExceptionInfo e (ex-data e))))))

(deftest an-answer-is-read-as-the-server-framed-it
  (let [a (fn [s & [m]] (http/read-answer (in s) (or m "GET")))]
    (is (= {:length 2} (:framing (a "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nOK"))))
    (is (= {:chunked true} (:framing (a "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n"))))
    (is (= {:to-end true} (:framing (a "HTTP/1.1 200 OK\r\n\r\n"))))
    (is (nil? (:framing (a "HTTP/1.1 204 No Content\r\n\r\n"))))
    (is (nil? (:framing (a "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n" "HEAD"))))
    (is (= "200" (:status (a "HTTP/1.1 100 Continue\r\n\r\nHTTP/1.1 200 OK\r\n\r\n"))) "a passing answer is skipped")
    (is (= "101" (:status (a "HTTP/1.1 101 UPGRADED\r\n\r\n"))))
    (is (nil? (a "")) "closed without one")
    (is (str/includes? (:reason (a "HTTP/1.1 404 Not Found\r\n\r\n")) "Found"))))
