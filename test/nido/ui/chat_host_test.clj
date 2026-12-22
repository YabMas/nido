(ns nido.ui.chat-host-test
  (:require [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [nido.session.chat :as chat]
            [nido.ui.chat-host :as host]
            [org.httpkit.server :as http]))

(def ^:private view {:id "t-chat" :router (host/router "/_t")})

(deftest refs-read-the-send-request-and-what-it-posted
  ;; A send's references are worked out from the request, not the body alone: what the request
  ;; itself states — the page it came from, as its Referer — is the caller's to read.
  (let [seen (atom nil) sent (atom nil)
        h    (host/host {:project "p" :session "s" :name "n"} view ["_t"]
                        (fn [req] (reset! seen req) [{:label "from" :detail (get-in req [:headers "referer"])}]))]
    (with-redefs [chat/send! (fn [_ words refs & _] (reset! sent [words refs]) true)]
      (host/handle! h {:request-method :post :uri "/_t/send"
                       :headers {"referer" "http://localhost:8800/workstreams?sel=nido:ws-1"}
                       :body (java.io.ByteArrayInputStream.
                              (.getBytes (json/generate-string {"chat" {"t_2dchat" {"text" "hello" "extra" 1}}})))}))
    (is (= {:text "hello"} (:fields @seen)) "the decoded fields ride along, and only the declared ones")
    (is (= ["hello" [{:label "from" :detail "http://localhost:8800/workstreams?sel=nido:ws-1"}]] @sent))))

(deftest what-opening-writes-is-in-the-log-a-stream-opens-with
  ;; A note the opening hook writes — the one a publish owes, said at the panel's first rejoin —
  ;; reaches the person in the log the stream opens with, and the stream hears what follows.
  (let [c        {:project "p" :session (str "s-" (random-uuid)) :name "n"}
        sent     (atom [])
        handlers (atom nil)
        h        (assoc (host/host c view ["_t"] (constantly []))
                        :opening (fn [] (chat/note! c "Not published: owed note.") []))]
    (with-redefs [http/as-channel (fn [_ hs] (reset! handlers hs) ((:on-open hs) :ch) {})
                  http/send!      (fn [_ e _] (swap! sent conj e))]
      (try
        (host/handle! h {:request-method :get :uri "/_t/stream"})
        (is (some #(str/includes? (str %) "owed note") @sent) "the note is in the log the stream opens with")
        (reset! sent [])
        (chat/note! c "a later note")
        (is (some #(str/includes? (str %) "a later note") @sent) "and the stream hears what follows")
        (finally ((:on-close @handlers) :ch nil))))))

(deftest a-stream-opening-while-a-reset-is-told-does-not-deadlock
  ;; A reset holds the stage and tells the change to every stream at once; a stream opening at that
  ;; moment takes the same locks in the same order, so each waits for the other only to finish.
  (let [sub      (atom nil)
        entered  (promise)
        release  (promise)
        first?   (atom true)
        handlers (atom nil)
        c        {:project "p" :session "s" :name "n"
                  :backend {:subscribe! (fn [_ f] (reset! sub f) (fn []))
                            :transcript (fn [_]
                                          (when (compare-and-set! first? true false)
                                            (deliver entered true)
                                            (deref release 2000 nil))
                                          {:items []})
                            :reset!     (fn [_] (@sub nil) true)}}
        h        (host/host c view ["_t"] (constantly []))]
    (with-redefs [http/as-channel (fn [_ hs] (reset! handlers hs) ((:on-open hs) :ch) {})
                  http/send!      (fn [& _] true)]
      (let [opening (future (host/handle! h {:request-method :get :uri "/_t/stream"}))
            _       (deref entered 2000 nil)
            reset   (future (host/handle! h {:request-method :post :uri "/_t/reset"}))]
        (Thread/sleep 100)
        (deliver release true)
        (is (not= ::stuck (deref opening 3000 ::stuck)) "the stream opens")
        (is (not= ::stuck (deref reset 3000 ::stuck)) "and the reset ends")
        (some-> @handlers :on-close (apply [:ch nil]))))))
