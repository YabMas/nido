(ns nido.ui.live-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.coordinator.work :as work]
            [nido.ui.live :as live]
            [org.httpkit.server :as http]))

(deftest a-stream-names-only-fragment-paths-with-their-periods
  (is (= {"/_fragment/needs?scope=nido" 3000 "/_fragment/rail" 5000}
         (#'live/parse-frags (str "f=" (java.net.URLEncoder/encode "3:/_fragment/needs?scope=nido" "UTF-8")
                                  "&f=5%3A%2F_fragment%2Frail"
                                  "&f=" (java.net.URLEncoder/encode "1:/operations" "UTF-8")
                                  "&g=x")))))

(deftest a-site-is-pushed-and-polled-only-while-the-stream-is-silent
  (let [a (live/site 3 "/_fragment/needs")]
    (is (= "3:/_fragment/needs" (:data-live a)))
    (is (str/includes? (get a :data-on-interval__duration.3s) "$_liveSeen > 15000"))))

(deftest a-fragment-is-sent-when-it-changes-and-rendered-when-what-it-read-moves
  (let [sent    (atom [])
        renders (atom 0)
        text    (atom "one")
        handler (fn [_] (swap! renders inc) {:status 200 :body @text})
        streams @#'live/streams
        touched @#'live/touched]
    (with-redefs [http/send!         (fn [_ x _] (swap! sent conj x) true)
                  work/traced-render (fn [f] [(f) {"p/a" 1}])]
      (reset! streams {:ch {:req {} :beat 0
                             :frags {"/_fragment/needs" {:period-ms 60000 :due 0 :reads {} :sent nil}}}})
      (reset! touched #{})
      (try
        (#'live/pass! handler)
        (is (= "one" (last @sent)) "rendered and sent when it opens, after its heartbeat")
        (is (str/includes? (first @sent) "_liveBeat"))
        (reset! sent [])
        (#'live/pass! handler)
        (is (= 1 @renders) "nothing moved, nothing due: not rendered")
        (#'live/note-commit! "p/b")
        (#'live/pass! handler)
        (is (= 1 @renders) "a commit to what it never read: not rendered")
        (#'live/note-commit! "p/a")
        (#'live/pass! handler)
        (is (= [2 []] [@renders @sent]) "rendered again, and equal: not sent")
        (reset! text "two")
        (#'live/note-commit! "p/a")
        (#'live/pass! handler)
        (is (= ["two"] @sent) "changed: sent")
        (#'live/note-commit! nil)
        (#'live/pass! handler)
        (is (= 4 @renders) "after a catch-up everything is rendered again")
        (swap! streams assoc-in [:ch :frags "/_fragment/needs" :due] 0)
        (#'live/pass! handler)
        (is (= 5 @renders) "its backstop renders it with nothing committed")
        (finally (reset! streams {}) (reset! touched #{}))))))

(deftest a-stream-that-takes-no-send-is-dropped
  (let [streams @#'live/streams]
    (with-redefs [http/send!         (fn [_ _ _] false)
                  work/traced-render (fn [f] [(f) {}])]
      (reset! streams {:ch {:req {} :beat 0 :frags {"/_fragment/rail" {:period-ms 1000 :due 0 :reads {} :sent nil}}}})
      (try
        (#'live/pass! (fn [_] {:status 200 :body "x"}))
        (is (empty? @streams))
        (finally (reset! streams {}))))))

(deftest two-tabs-on-one-page-share-a-render
  (let [renders (atom 0)
        streams @#'live/streams
        frag    {"/_fragment/needs" {:period-ms 60000 :due 0 :reads {} :sent nil}}]
    (with-redefs [http/send!         (fn [_ _ _] true)
                  work/traced-render (fn [f] [(f) {}])]
      (reset! streams {:a {:req {:headers {"cookie" "focus=nido"}} :beat 0 :frags frag}
                       :b {:req {:headers {"cookie" "focus=nido"}} :beat 0 :frags frag}
                       :c {:req {:headers {"cookie" "focus=brian"}} :beat 0 :frags frag}})
      (try
        (#'live/pass! (fn [_] (swap! renders inc) {:status 200 :body "x"}))
        (is (= 2 @renders) "one per focus")
        (finally (reset! streams {}))))))

(deftest the-thread-renders-again-after-a-catch-up-and-then-waits
  (let [renders (atom 0)
        streams @#'live/streams
        touched @#'live/touched]
    (with-redefs [http/send!         (fn [_ _ _] true)
                  work/traced-render (fn [f] [(f) {}])]
      (reset! @#'live/handler-ref (fn [_] (swap! renders inc) {:status 200 :body "x"}))
      (#'live/start-runner! @#'live/handler-ref)
      (reset! streams {:ch {:req {} :beat (System/currentTimeMillis)
                            :frags {"/_fragment/rail" {:period-ms 600000 :due Long/MAX_VALUE :reads {} :sent "x"}}}})
      (try
        (#'live/note-commit! nil)
        (let [deadline (+ (System/currentTimeMillis) 5000)]
          (while (and (zero? @renders) (< (System/currentTimeMillis) deadline)) (Thread/sleep 20)))
        (is (= 1 @renders) "the catch-up renders it")
        (is (= #{} @touched) "and the pass took it")
        (Thread/sleep 300)
        (is (= 1 @renders) "then nothing moves and nothing is due: it waits")
        (finally
          ;; stop the thread this test started, so no later test races it
          (work/on-commit! :nido.ui.live/live nil)
          (let [runner @#'live/runner]
            (when (instance? Thread @runner) (.interrupt ^Thread @runner) (.join ^Thread @runner 1000))
            (reset! runner nil))
          (reset! streams {}) (reset! touched #{}))))))
