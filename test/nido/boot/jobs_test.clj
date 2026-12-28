(ns nido.boot.jobs-test
  (:require [clojure.test :refer [deftest is]]
            [nido.boot.jobs :as jobs]
            [nido.core.buffer :as buffer]
            [nido.core.client :as client]
            [nido.core.domain :as d]
            [nido.core.release]
            [nido.design.check :as check]
            [nido.metrology.sample :as sample]
            [nido.session.state]
            [nido.platform.admission :as admission]
            [babashka.fs :as fs]))

(deftest a-sessions-row-carries-only-its-chats-recorded-conversations
  ;; A headless Job run in the Session's worktree — finished or still running at the down — is
  ;; counted on its own AccountingRow; the Session's row carries the conversations its chat
  ;; recorded since its latest down, and no other [session-row] [tokens-only-from-the-store].
  (let [since (atom nil)]
    (with-redefs [client/state (constantly {:state {:session-stream {:id "session:nido/i"}
                                                    :down-at 1000
                                                    :chat-conversations {"chat-1" 5000 "chat-before" 500}}})
                  sample/dir-conversations (fn [_ _ s & _] (reset! since s)
                                             {"chat-1"      {"m" {:input 5}}
                                              "chat-before" {"m" {:input 9}}
                                              "job-conv"    {"m" {:input 70}}})
                  sample/dir-codex-conversations (constantly {})]
      (is (= {"chat-1" {"m" {:input 5}}}
             (:conversations (#'jobs/chat-measured "session:nido/i" "nido" ["/w"]))))
      (is (= 1000 @since) "its tokens are read from its latest down on"))))

(deftest a-down-meters-the-chats-of-every-session-its-session-carried
  ;; Two sessions of one workstream are on one Session: the one stopped first commits no down, so
  ;; the last one's reads where each worked since the down before [session-row].
  (let [asked (atom nil)
        state (reduce d/evolve {:session-stream {:id "session:nido/ws-1"} :chat-conversations {"a-chat" 50}}
                      [{:event :session-down :at 10}
                       {:event :session-member-joined :name "a" :member {:worktree "/wt/a"} :at 20}
                       {:event :session-member-joined :name "b" :member {:worktree "/wt/b"} :at 30}
                       {:event :session-member-left :name "a" :at 40}])]
    (with-redefs [client/state (constantly {:state state})
                  nido.session.state/session-home-dir (fn [p s] (str "/home/" p "/" s))
                  sample/dir-conversations (fn [_ dirs & _] (reset! asked dirs) {"a-chat" {"m" {:input 7}}})
                  sample/dir-codex-conversations (constantly {})]
      (is (= {"a-chat" {"m" {:input 7}}}
             (:conversations (#'jobs/chat-measured "session:nido/ws-1" "nido" ["/wt/b" "/home/nido/b"]))))
      (is (= {"/wt/a" 1 "/wt/b" 1 "/home/nido/a" 1 "/home/nido/b" 1} (frequencies @asked))))))

(deftest a-session-whose-chat-recorded-nothing-carries-no-tokens
  (with-redefs [client/state (constantly {:state {:session-stream {:id "session:nido/i"}}})
                sample/dir-conversations (fn [& _] {"job-conv" {"m" {:input 70}}})
                sample/dir-codex-conversations (constantly {})]
    (is (= {} (:conversations (#'jobs/chat-measured "session:nido/i" "nido" ["/w"]))))))

(deftest a-sessions-row-carries-its-terminal-codex-chats
  ;; A terminal Codex chat records no id: its interactive rollouts in the Session's directories,
  ;; since its latest down, are its chat's [session-row].
  (let [asked (atom nil)]
    (with-redefs [client/state (constantly {:state {:session-stream {:id "session:nido/i"} :down-at 1000}})
                  sample/dir-conversations (fn [& _] {})
                  sample/dir-codex-conversations (fn [_ dirs since & _] (reset! asked [dirs since])
                                                   {"codex-1" {"gpt" {:input 3}}})]
      (is (= {"codex-1" {"gpt" {:input 3}}} (:conversations (#'jobs/chat-measured "session:nido/i" "nido" ["/w"]))))
      (is (= [["/w"] 1000] @asked) "in its directories, from its latest down on"))))

(deftest a-session-whose-transcripts-do-not-read-says-so
  ;; [session-row]: no tokens because none were spent, and none because nobody could read them, are
  ;; not one answer.
  (let [st     {:state {:session-stream {:id "session:nido/i"} :down-at 1000 :chat-conversations {"chat-1" 5000}}}
        ask    #(#'jobs/chat-measured "session:nido/i" "nido" ["/w"])
        unread (fn [conv] (fn [_ _ _ _ unread!] (unread! conv "broken") {}))]
    (with-redefs [client/state (constantly st)
                  sample/dir-conversations (fn [& _] {})
                  sample/dir-codex-conversations (fn [& _] {})]
      (is (= {:conversations {}} (ask)) "all read, nothing spent")
      (with-redefs [sample/dir-conversations (unread "chat-1")]
        (is (re-find #"broken" (str (:unread (ask)))) "its own transcript"))
      (with-redefs [sample/dir-conversations (unread "a-jobs")]
        (is (= {:conversations {}} (ask)) "a headless Job's is not its chat's"))
      (with-redefs [sample/dir-conversations (fn [& _] {"chat-1" {"m" {:input 5}}})
                    sample/dir-codex-conversations (fn [& _] (throw (ex-info "no listing" {})))]
        (is (= {"chat-1" {"m" {:input 5}}} (:conversations (ask))) "what did read is kept")
        (is (re-find #"no listing" (str (:unread (ask)))))))
    (with-redefs [client/state (constantly (client/unavailable "/s"))]
      (is (string? (:unread (ask))) "which conversations it had is the core's to say"))))

(deftest a-sessions-first-down-reads-codex-from-its-chat-s-first-opening
  ;; Before its first down, a Session's chat window opens when its chat Enclosure first did; with
  ;; no chat Enclosure there was no chat, and no rollout is read — never every rollout the
  ;; machine wrote.
  (let [asked (atom [])]
    (with-redefs [sample/dir-conversations (fn [& _] {})
                  sample/dir-codex-conversations (fn [_ _ since & _] (swap! asked conj since) {})]
      (with-redefs [client/state (constantly {:state {:session-stream {:id "session:nido/i"}
                                                      :chat-enclosures [{:at 700} {:at 400}]}})]
        (:conversations (#'jobs/chat-measured "session:nido/i" "nido" ["/w"])))
      (with-redefs [client/state (constantly {:state {:session-stream {:id "session:nido/i"}}})]
        (:conversations (#'jobs/chat-measured "session:nido/i" "nido" ["/w"])))
      (is (= [400] @asked)))))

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
                         #'admission/*cgroup-of*       (constantly nil)
                         #'admission/*read-standing*   (constantly nil)}
          (fn []
            (reset! available (dec (+ (* 8 gib) headroom)))
            (is (not (true? (admitted?))) "held a byte short of its cap plus the headroom")
            (reset! available (+ (* 8 gib) headroom))
            (is (true? (admitted?))
                "admitted once that fits, where the :job class's 12 GiB would not")
            (doseq [id (remove before (keys @@#'admission/held))] (admission/release! {:id id})))))
      (finally (fs/delete-tree tmp)))))

(deftest a-background-job-is-of-the-type-and-cpu-its-caller-names
  (let [seen (atom [])]
    (with-redefs [nido.coordinator.agent/launch! (fn [opts] (swap! seen conj (select-keys opts [:job-type :cpu])) {:answer :succeeded})]
      @(:answer ((jobs/background-runner :fukan-check) ["x"] {:job-type :explorer :cpu 100}))
      @(:answer ((jobs/background-runner :landing) ["x"] {})))
    (is (= [{:job-type :explorer :cpu 100} {:job-type :landing :cpu nil}] @seen)
        "else its runner's, at that JobType's own figure")))
