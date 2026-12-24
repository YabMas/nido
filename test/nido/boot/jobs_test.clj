(ns nido.boot.jobs-test
  (:require [clojure.test :refer [deftest is]]
            [nido.boot.jobs :as jobs]
            [nido.core.buffer :as buffer]
            [nido.core.client :as client]
            [nido.core.domain :as d]
            [nido.core.release]
            [nido.design.check :as check]
            [nido.metrology.sample :as sample]
            [nido.platform.admission :as admission]
            [babashka.fs :as fs]))

(deftest a-sessions-row-carries-only-its-chats-recorded-conversations
  ;; A headless Job run in the Session's worktree — finished or still running at the down — is
  ;; counted on its own AccountingRow; the Session's row carries the conversations its chat
  ;; recorded since its latest down, and no other [session-row] [tokens-only-from-the-store].
  (let [since (atom nil)]
    (with-redefs [client/state (constantly {:state {:session-stream {:id "session:nido/i"}
                                                    :down-at 1000 :chat-ends [{:at 1000}]
                                                    :chat-conversations {"chat-1" 5000 "chat-before" 500}}})
                  sample/dir-conversations (fn [_ _ s & _] (reset! since s)
                                             {"chat-1"      {"m" {:input 5}}
                                              "chat-before" {"m" {:input 9}}
                                              "job-conv"    {"m" {:input 70}}})
                  sample/dir-codex-conversations (constantly {})]
      (is (= {"chat-1" {"m" {:input 5}}}
             (#'jobs/chat-conversations "session:nido/i" ["/w"])))
      (is (= 1000 @since) "its tokens are read from its latest down on"))))

(deftest a-session-whose-chat-recorded-nothing-carries-no-tokens
  (with-redefs [client/state (constantly {:state {:session-stream {:id "session:nido/i"}}})
                sample/dir-conversations (fn [& _] {"job-conv" {"m" {:input 70}}})
                sample/dir-codex-conversations (constantly {})]
    (is (= {} (#'jobs/chat-conversations "session:nido/i" ["/w"])))))

(deftest a-sessions-row-carries-its-terminal-codex-chats
  ;; A terminal Codex chat records no id: its interactive rollouts in the Session's directories,
  ;; since its latest down, are its chat's [session-row].
  (let [asked (atom nil)]
    (with-redefs [client/state (constantly {:state {:session-stream {:id "session:nido/i"} :down-at 1000}})
                  sample/dir-conversations (fn [& _] {})
                  sample/dir-codex-conversations (fn [_ dirs since & _] (reset! asked [dirs since])
                                                   {"codex-1" {"gpt" {:input 3}}})]
      (is (= {"codex-1" {"gpt" {:input 3}}} (#'jobs/chat-conversations "session:nido/i" ["/w"])))
      (is (= [["/w"] 1000] @asked) "in its directories, from its latest down on"))))

(deftest a-sessions-first-down-reads-codex-from-its-chat-s-first-opening
  ;; Before its first down, a Session's chat window opens when its chat Enclosure first did; with
  ;; no chat Enclosure there was no chat, and no rollout is read — never every rollout the
  ;; machine wrote.
  (let [asked (atom [])]
    (with-redefs [sample/dir-conversations (fn [& _] {})
                  sample/dir-codex-conversations (fn [_ _ since & _] (swap! asked conj since) {})]
      (with-redefs [client/state (constantly {:state {:session-stream {:id "session:nido/i"}
                                                      :chat-enclosures [{:at 700} {:at 400}]}})]
        (#'jobs/chat-conversations "session:nido/i" ["/w"]))
      (with-redefs [client/state (constantly {:state {:session-stream {:id "session:nido/i"}}})]
        (#'jobs/chat-conversations "session:nido/i" ["/w"]))
      (is (= [400] @asked)))))

(deftest a-chat-that-came-from-another-session-is-read-from-when-that-one-accounted-for-it
  ;; Its directories are read from the later of that time and this Session's own latest down, and
  ;; no part of them again in the window of the Session's own chat [session-row].
  (let [reads (atom [])]
    (with-redefs [client/state (constantly {:state {:session-stream {:id "session:nido/i"} :down-at 1000
                                                    :chat-ends [{:at 1000}]
                                                    :chat-conversations {"own" 1500}
                                                    :chat-enclosures [{:enclosure {:id "e"} :at 2000
                                                                       :moved {:from {:session "r" :left-at 1995} :dirs ["/a"]
                                                                               :windows [{:since 1990 :conversations #{"came"}}]}}]}})
                  sample/dir-conversations (fn [_ dirs since & _]
                                             (swap! reads conj [:claude dirs since])
                                             (if (= ["/a"] dirs)
                                               {"came" {"m" {:input 2}} "job" {"m" {:input 9}}}
                                               {"own" {"m" {:input 1}} "job" {"m" {:input 9}}}))
                  sample/dir-codex-conversations (fn [_ dirs since & _]
                                                   (swap! reads conj [:codex dirs since]) {})]
      (is (= {"own" {"m" {:input 1}} "came" {"m" {:input 2}}}
             (#'jobs/chat-conversations "session:nido/i" ["/a" "/b"])))
      (is (= #{[:claude ["/b"] 1000] [:codex ["/b"] 1000] [:claude ["/a"] 1990] [:codex ["/a"] 1990]}
             (set @reads))))))

(deftest a-chat-another-session-holds-is-found-however-many-moves-away
  ;; from r to s to t, r and s kept up by others until each has its own plain down
  (let [e      {:id "e" :owner {:kind :session :id "r"}}
        left   (fn [to] {:enclosure e :at 20 :moved {:to to :dirs ["/a"] :windows [{:since 5}]}})
        came   {:enclosure e :at 10 :moved {:from {:session "r" :left-at 9} :dirs ["/a"] :windows [{:since 5}]}}
        r      {:session-stream {:id "r"} :chat-enclosures [{:enclosure e :at 1} (left "s")]}
        s      {:session-stream {:id "s"} :chat-enclosures [came (left "t")]}
        t      {:session-stream {:id "t"} :chat-enclosures [came]}
        down   (fn [st] (assoc st :down-at 99 :chat-ends [{:at 99}]))
        held   (fn [k st states] (with-redefs [client/state (fn [k] (get states k {:unavailable {}}))]
                                   (#'jobs/held-elsewhere k st ["e"])))
        states (fn [& sts] (into {} (map (fn [st] [(get-in st [:session-stream :id]) {:state st}])) sts))]
    (is (= ["e"] (held "r" r (states (down s) t))) "through s, which is down")
    (is (= ["e"] (held "t" t (states r (down s)))) "and back where it began")
    (is (= [] (held "t" t (states (down r) (down s)))) "held nowhere once each had its down")
    (is (= ["e"] (held "t" t (states (down r)))) "a Session not read may hold it")
    (is (= [] (held "r" (update r :chat-enclosures pop) {})) "a chat that never moved asks nobody")))

(deftest an-unmeasured-fukan-check-requests-the-8-gib-it-is-capped-at
  ;; [request-is-the-kinds-peak] end to end: the cap the check names is the one its opener opens its
  ;; Job with, the core keeps on its Request, the dispatcher asks for and the real gate decides on.
  (let [gib       (* 1024 1024 1024)
        opened    (atom nil)
        _         (with-redefs [client/command! (fn [_ _ c]
                                                  (when (= :open-job (:command c)) (reset! opened c))
                                                  {:refused {:reason :captured}})]
                    ((jobs/command-runner :fukan-check) ["true"] {:timeout-ms 60000 :caps check/fukan-caps}))
        [st _ no] (d/step (assoc d/empty-state :identity {:project :p :created-at "2026-12-10T00:00:00Z"})
                          (assoc @opened :owner {:kind :workstream :id "p/ws-1"} :now 100))
        _         (is (nil? no))
        start     (#'buffer/machine-start st (get-in st [:jobs (:job @opened)]))
        headroom  @#'admission/headroom-bytes
        tmp       (fs/create-temp-dir)
        port      (#'nido.core.release/machine-port (constantly nil))
        ;; asked again under one key, as the dispatcher asks: a refused try keeps its place in line
        admitted? #((:hold! port) "k" start)]
    (is (= (* 8 gib) (:memory-cap @opened)))
    (try
      (let [available (atom nil)
            before    (set (keys @@#'admission/held))]
        (with-redefs-fn {#'admission/*root*            (fn [] (fs/path tmp "admission"))
                         #'admission/*log-root*        (fn [] (fs/path tmp "log"))
                         #'admission/*read-host*       (fn [] {:available-bytes @available :pressure 0.0
                                                               :processes [] :load 0.0 :cores 14})
                         #'admission/*read-cost-table* (constantly {})
                         #'admission/*headroom-override* (constantly nil)
                         #'admission/*inherited-lease* (constantly nil)
                         #'admission/*own-cgroup*      (constantly nil)
                         #'admission/*own-tag*         (constantly nil)
                         #'admission/*cgroup-of*       (constantly nil)}
          (fn []
            (reset! available (dec (+ (* 8 gib) headroom)))
            (is (false? (admitted?)) "held a byte short of its cap plus the headroom")
            (reset! available (+ (* 8 gib) headroom))
            (is (true? (admitted?))
                "admitted once that fits, where the :job class's 12 GiB would not")
            (doseq [id (remove before (keys @@#'admission/held))] (admission/release! {:id id})))))
      (finally (fs/delete-tree tmp)))))
