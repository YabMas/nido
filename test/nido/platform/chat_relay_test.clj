(ns nido.platform.chat-relay-test
  (:require [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.platform.chat-relay :as relay])
  (:import (java.io PipedInputStream PipedOutputStream)
           (java.net Socket)))

(def ^:private hour 3600000)

(defn- after
  "The relay after `steps`, each a function of it, from one nobody has reached at 0."
  [& steps]
  (reduce #(%2 %1) (relay/waiting 0) steps))

(defn- take! [n t] #(relay/taken % n t))
(defn- lose [n t] #(relay/gone % n t))
(defn- say [msg] #(:state (relay/said % msg)))
(defn- hear [msg t] #(:state (relay/heard % msg (json/generate-string msg) t)))
(def ^:private prompt {"id" 7 "method" "session/prompt"})

(deftest with-nobody-connected-and-no-turn-it-ends-after-a-minute
  (doseq [[what s] {"nobody ever came" (after)
                    "its dashboard went" (after (take! 1 0) (say {"id" 1 "method" "initialize"}) (lose 1 0))
                    "the turn had ended" (after (take! 1 0) (say prompt) (hear {"id" 7 "result" {}} 0) (lose 1 0))}]
    (is (not (relay/due s 59999)) what)
    (is (relay/due s 60000) what))
  (is (not (relay/due (after (take! 1 0)) (* 100 hour))) "while its dashboard is there it stays"))

(deftest a-turn-outlives-its-connection-until-its-agent-is-silent-for-half-an-hour
  (let [s (after (take! 1 0) (say prompt) (lose 1 1000))]
    (is (not (relay/due s (dec (+ 1000 relay/silent-ms)))))
    (is (relay/due s (+ 1000 relay/silent-ms)))
    (is (= (* 30 60 1000) relay/silent-ms))
    (testing "what the agent writes is what keeps it"
      (is (not (relay/due ((hear {"method" "session/update"} (* 5 hour)) s) (+ (* 5 hour) 60000))))))
  (testing "someone connected keeps it, however silent"
    (is (not (relay/due (after (take! 1 0) (say prompt) (lose 1 0) (take! 2 10)) (* 10 hour))))))

(deftest the-connection-that-takes-a-turn-over-hears-its-questions-and-its-end
  (let [ask {"id" 3 "method" "session/request_permission"}
        s   (after (take! 1 0) (say prompt) (lose 1 1) (hear ask 2))]
    (is (= {3 (json/generate-string ask)} (:asks s)) "a question asked of nobody is held")
    (let [s ((take! 2 5) s)
          hears #(:pass (relay/heard s % (json/generate-string %) 6))
          sends #(:pass? (relay/said s %))]
      (is (nil? (hears {"method" "session/update"})) "the turn's own lines began before it")
      (is (= {"id" 4 "method" "session/request_permission"} (json/parse-string (hears {"id" 4 "method" "session/request_permission"}))))
      (is (sends {"id" 3 "result" {}}) "it answers what was asked")
      (is (not (sends {"id" 9 "result" {}})) "and nothing that was not")
      (is (sends {"method" "session/cancel"}))
      (is (not (sends {"id" 1 "method" "session/prompt"})) "it holds no conversation here")
      (let [{:keys [state pass]} (relay/heard s {"id" 7 "result" {}} "x" 9)]
        (is (= "_nido/turn-ended" (get (json/parse-string pass) "method")))
        (is (relay/due state 9) "the turn's end is the relay's")))))

(deftest a-connection-that-was-replaced-says-nothing-of-who-holds-it
  (is (= 2 (:holder (after (take! 1 0) (take! 2 1) (lose 1 2)))))
  (is (relay/due (after (take! 1 0) (say {"nido-relay" "end"})) 0) "one that is done ends it at once"))

;; ── over sockets ─────────────────────────────────────────────────────────────

(defn- served
  "A relay on a free loopback port keyed `key`, whose agent answers each line with `respond`, on a
   clock the test moves: {:port :over :stop! :clock :starts :sent :ended :out!}."
  [key respond]
  (let [clock (atom 0) starts (atom 0) sent (atom []) ended (promise)
        out (PipedOutputStream.) agent-out (PipedInputStream. out 65536)
        in (PipedOutputStream.) agent-in (PipedInputStream. in 65536)
        out! (fn [line] (locking out (.write out (.getBytes (str line "\n"))) (.flush out)))
        r (relay/serve! {:port 0 :bind "127.0.0.1" :key key :now #(deref clock) :tick-ms 10
                         :agent! (fn []
                                   (swap! starts inc)
                                   (future (doseq [l (line-seq (io/reader agent-in))]
                                             (swap! sent conj l)
                                             (some-> (respond l) out!)))
                                   {:in in :out agent-out :end! #(do (deliver ended true) (.close out))})})]
    (assoc r :clock clock :starts starts :sent sent :ended ended :out! out!)))

(defn- dial [{:keys [port]}]
  (let [s (doto (Socket. "127.0.0.1" (int port)) (.setSoTimeout 10000))]
    {:socket s :reader (io/reader (.getInputStream s))}))

(defn- line! [{:keys [socket]} l]
  (doto (.getOutputStream ^Socket socket) (.write (.getBytes (str l "\n"))) (.flush)))

(defn- heard! [{:keys [reader]}] (try (.readLine ^java.io.BufferedReader reader) (catch java.net.SocketException _ nil)))

(defn- hello [k] (json/generate-string {"nido-relay" 1 "key" k}))

(defn- keyed [r k]
  (let [c (dial r)] (line! c (hello k)) (assoc c :hello (some-> (heard! c) json/parse-string))))

(defn- within [pred]
  (loop [n 0] (cond (pred) true (> n 1000) false :else (do (Thread/sleep 10) (recur (inc n))))))

(deftest lines-pass-unchanged-and-only-to-the-key
  (let [r (served "one" #(str/upper-case %))]
    (testing "a key made for another container, a line that is no key, and one that never ends"
      (doseq [l [(hello "two") (hello "") "{\"nido-relay\":1}" "{\"key\":\"one\"}" "hello" (json/generate-string prompt)
                 (apply str (repeat 5000 "x"))]]
        (let [c (dial r)] (line! c l) (is (nil? (heard! c)) l))))
    (is (zero? @(:starts r)) "none of them starts the agent")
    (let [c (keyed r "one")]
      (is (= {"nido-relay" 1 "fresh" true "turn" false} (:hello c)))
      (line! c "{\"a\":  \"b\"}")
      (is (= "{\"A\":  \"B\"}" (heard! c)) "as it was written, both ways")
      (is (= 1 @(:starts r))))
    ((:stop! r))))

(deftest unkeyed-connections-neither-keep-the-key-out-nor-displace-it
  (let [r (served "one" identity)
        idle (vec (repeatedly 40 #(dial r)))
        c (keyed r "one")]
    (is (= true (get (:hello c) "fresh")) "forty that say nothing do not keep it out")
    (let [more (vec (repeatedly 40 #(dial r)))]
      (doseq [d (take 5 more)] (line! d (hello "two")))
      (line! c "{\"x\":1}")
      (is (= "{\"x\":1}" (heard! c)) "nor do forty more take it from who holds it")
      (doseq [{:keys [^Socket socket]} (concat idle more)] (.close socket)))
    ((:stop! r))))

(deftest an-unkeyed-connection-is-closed-in-time
  (with-redefs [relay/hello-ms 200]
    (let [r (served "one" identity) c (dial r)]
      ;; one byte at a time does not stretch it
      (future (try (dotimes [_ 100] (doto (.getOutputStream ^Socket (:socket c)) (.write 120) (.flush)) (Thread/sleep 20))
                   (catch Exception _ nil)))
      (let [t0 (System/currentTimeMillis)]
        (is (nil? (heard! c)))
        (is (< (- (System/currentTimeMillis) t0) 5000)))
      ((:stop! r)))))

(deftest a-dashboard-replaced-in-a-turn-finds-it-and-hears-its-end
  (let [r (served "one" (constantly nil))
        a (keyed r "one")]
    (line! a (json/generate-string prompt))
    (is (within #(seq @(:sent r))))
    (.close ^Socket (:socket a))
    ((:out! r) (json/generate-string {"id" 3 "method" "session/request_permission"}))
    (reset! (:clock r) (* 10 60 1000))
    (Thread/sleep 100)
    (is (not (realized? (:over r))) "ten minutes with nobody there do not end the turn")
    (let [b (keyed r "one")]
      (is (= {"nido-relay" 1 "fresh" false "turn" true} (:hello b)))
      (is (= 3 (get (json/parse-string (heard! b)) "id")) "the question it waits on is asked again")
      ((:out! r) (json/generate-string {"id" 7 "result" {}}))
      (is (= "_nido/turn-ended" (get (json/parse-string (heard! b)) "method")))
      (is (true? (deref (:over r) 5000 false)))
      (is (true? (deref (:ended r) 5000 false)) "its agent is ended")
      (is (= 1 @(:starts r))))))

(deftest it-exits-a-minute-after-its-dashboard-went-and-with-its-agent
  (let [r (served "one" identity) c (keyed r "one")]
    (.close ^Socket (:socket c))
    (Thread/sleep 200)
    (is (not (realized? (:over r))))
    (reset! (:clock r) 60001)
    (is (true? (deref (:over r) 5000 false)))
    (is (true? (deref (:ended r) 5000 false))))
  (let [r (served "one" identity) c (keyed r "one")]
    (line! c "{\"nido-relay\":\"end\"}")
    (is (true? (deref (:over r) 5000 false)))
    (is (nil? (heard! c))))
  (is (thrown? Exception (relay/serve! {:port 0 :bind "127.0.0.1" :key "" :agent! (fn [])})) "none is served without a key"))
