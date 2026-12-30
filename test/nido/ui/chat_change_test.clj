(ns nido.ui.chat-change-test
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.coordinator.control :as control]
            [nido.coordinator.control.release :as control-release]
            [nido.session.change :as change]
            [nido.session.chat :as chat]
            [nido.session.preview :as preview]
            [nido.ui.chat-change :as chat-change]))

(defn- desk [session moved]
  {:project "nido" :session session :chat {:project "nido" :session session :name session}
   :on-change (fn [] (swap! moved conj [:change session]))
   :on-preview (fn [] (swap! moved conj [:preview session]))})

(defn- state [session] (get @@#'chat-change/publishing ["nido" session] {}))

(defn- forget! [& sessions]
  (doseq [s sessions] (swap! @#'chat-change/publishing dissoc ["nido" s])))

(defn- settle [session]
  (let [deadline (+ (System/currentTimeMillis) 5000)]
    (while (and (:running? (state session)) (< (System/currentTimeMillis) deadline))
      (Thread/sleep 10))))

(defn- kept!
  "A kept output holding `lines`, then the exit line when `exit` is given; its path."
  [lines exit]
  (let [f (str (fs/create-temp-file {:prefix "publish-" :suffix ".log"}))]
    (spit f (str (str/join "\n" (cond-> (vec lines) exit (conj (str "publish exited · " exit)))) "\n"))
    f))

(defmacro ^:private quietly
  "No turn running anywhere, worktrees already on main, no output kept, notes collected in `notes`
   — and read back as the conversation's transcript."
  [[notes] & body]
  `(let [~notes (atom [])]
     (with-redefs [chat/transcript   (fn [c#] {:items (vec (for [[s# t#] @~notes :when (= s# (:session c#))]
                                                             {:kind :note :text t#}))
                                               :busy? false})
                   change/latest-output (constantly nil)
                   chat/note!        (fn [c# text#] (swap! ~notes conj [(:session c#) text#]))
                   chat/note-error!  (fn [c# text#] (swap! ~notes conj [(:session c#) text#]))
                   change/pending    (constantly nil)
                   change/landing    (constantly nil)
                   change/onto-main! (constantly [])
                   control/latest-landing (constantly nil)
                   control-release/landing-upgrade (constantly nil)
                   preview/refresh!  (constantly nil)]
       ~@body)))

;; `quietly` stubs for the whole process, and other chats act through the stubs too: the watch tells
;; every chat an earlier test opened here, and an earlier publish rejoins after it has settled. A
;; test reads its own session's notes.
(defn- said-in
  "The notes said in `session`'s conversation, in order."
  [notes session]
  (vec (for [[s text] @notes :when (= s session)] text)))

(defn- only-of
  "`change/latest-output` where `session` alone has kept output `log`: the watch asks it of every chat."
  [session log]
  (fn [_ s] (when (= s session) log)))

(defn- said-elsewhere
  "The notes holding `what`, which only `session`'s own publish or turn can say, in other conversations."
  [notes session what]
  (vec (for [[s text] @notes :when (and (not= s session) (str/includes? (str text) what))] [s text])))

(deftest each-session-holds-its-own-protocol
  (forget! "ui-a" "ui-b")
  (quietly [_]
    (let [moved (atom [])
          a (desk "ui-a" moved)
          b (desk "ui-b" moved)]
      (testing "one session's lock does not hold another's"
        (is (= :b (chat-change/guard a #(chat-change/guard b (constantly :b))))))
      (testing "a revert is said in its own session's bar alone"
        (with-redefs [change/revert! (fn [_ s] (is (= "ui-a" s)))]
          (is (chat-change/revert! a)))
        (is (= {:reverted? true} (state "ui-a")))
        (is (= {} (state "ui-b"))))
      (testing "and the preview refreshed after it is that session's"
        (is (= [[:preview "ui-a"] [:change "ui-a"]] @moved)))))
  (forget! "ui-a" "ui-b"))

(deftest no-two-publishes-run-at-once-across-sessions
  (forget! "ui-a" "ui-b")
  (quietly [notes]
    (let [moved   (atom [])
          a       (desk "ui-a" moved)
          b       (desk "ui-b" moved)
          release (promise)
          landed  (atom [])
          outputs (atom {})]
      (with-redefs [change/seal!    (fn [_ s rev] (str s "-" rev))
                    change/latest-output (fn [_ s] (get @outputs s))
                    change/publish! (fn [_ s _ on-line]
                                      (on-line "land · fetching origin")
                                      (when (= "ui-a" s) @release)
                                      (swap! landed conj s)
                                      (let [pushed (str "land pushed · " (if (= s "ui-a") "aaaa" "bbbb"))
                                            log    (kept! ["land · fetching origin" pushed] 0)]
                                        (on-line pushed)
                                        (swap! outputs assoc s log)
                                        {:exit 0 :log log}))]
        (is (chat-change/publish! a "r1"))
        (testing "while one session's publish runs, another's is refused, its change untouched"
          (is (nil? (chat-change/publish! b "r2")))
          (is (str/includes? (:refused (state "ui-b")) "another chat's change is being published")))
        (deliver release true)
        (settle "ui-a")
        (testing "and once it has ended, the other publishes"
          (is (chat-change/publish! b "r2"))
          (settle "ui-b"))
        (is (= ["ui-a" "ui-b"] @landed))
        (is (= "aaaa" (get-in (chat-change/bar a) [:publishing :outcome :pushed])))
        (is (= "bbbb" (get-in (chat-change/bar b) [:publishing :outcome :pushed])))
        (is (some (fn [[s t]] (and (= "ui-b" s) (str/starts-with? t "Published to main as bbbb.")))
                  @notes))
        (is (some (fn [[s t]] (and (= "ui-b" s) (str/includes? t "another chat's change is being published")))
                  @notes)
            "a Publish refused because another runs is said in the conversation too"))))
  (forget! "ui-a" "ui-b"))

(deftest a-worktree-that-cannot-be-read-says-so-in-the-bar
  (quietly [_]
    (with-redefs [change/pending (fn [& _] (throw (ex-info "jj log failed: no such workspace" {})))]
      (let [v (chat-change/bar (desk "ui-gone" (atom [])))]
        (is (nil? (:change v)))
        (is (str/includes? (:unreadable v) "no such workspace"))))
    (is (not (contains? (chat-change/bar (desk "ui-clean" (atom []))) :unreadable)))))

(deftest a-turns-end-refreshes-the-preview-and-redraws-the-bar
  (quietly [notes]
    (let [moved (atom [])]
      (chat-change/after-turn! (desk "ui-t" moved))
      (is (= [[:preview "ui-t"] [:change "ui-t"]] @moved))
      (reset! moved [])
      (with-redefs [preview/refresh! (fn [& _] (throw (ex-info "the working copies conflict" {})))]
        (chat-change/after-turn! (desk "ui-t" moved)))
      (is (= [[:preview "ui-t"] [:change "ui-t"]] @moved) "what a refused refresh showed before is gone as well")
      (is (= "The preview was not refreshed: the working copies conflict" (peek (said-in notes "ui-t")))))))

(deftest a-refusal-never-erases-a-publish-claimed-meanwhile
  (forget! "ui-a" "ui-b")
  (quietly [_]
    (let [moved (atom [])
          b     (desk "ui-b" moved)]
      ;; Another session publishes, and ui-b's own Publish was claimed after this request read it
      ;; as idle: the read is stale by the time the refusal is written.
      (swap! @#'chat-change/publishing assoc ["nido" "ui-a"] {:running? true}
             ["nido" "ui-b"] {:running? true})
      (with-redefs-fn {#'chat-change/state-of (constantly {})}
        #(is (nil? (chat-change/publish! b "r2"))))
      (is (= {:running? true} (state "ui-b")) "ui-b's reservation stands")
      (is (empty? @moved) "and the bar is not redrawn for a refusal never said")))
  (forget! "ui-a" "ui-b"))

(deftest a-closed-desk-guards-seals-and-reverts-nothing
  (forget! "ui-c")
  (quietly [_]
    (let [moved (atom [])
          d     (assoc (desk "ui-c" moved) :open? (constantly false))]
      (is (nil? (chat-change/guard d (constantly :ran))))
      (with-redefs [change/revert! (fn [& _] (is false "nothing is thrown away"))]
        (is (nil? (chat-change/revert! d))))
      (with-redefs [change/seal! (fn [& _] (is false "nothing is sealed"))]
        (is (chat-change/publish! d "r1"))
        (let [deadline (+ (System/currentTimeMillis) 3000)]
          (while (and (:running? (state "ui-c")) (< (System/currentTimeMillis) deadline))
            (Thread/sleep 10))))
      (is (not (:running? (state "ui-c"))))))
  (forget! "ui-c"))

(deftest a-turns-end-inside-a-held-guard-does-not-wait-on-itself
  (forget! "ui-r")
  (quietly [_]
    (let [moved (atom [])
          d     (desk "ui-r" moved)
          run   (future (chat-change/guard d #(do (chat-change/after-turn! d) :done)))]
      (is (= :done (deref run 3000 :deadlocked)))
      (is (= [[:preview "ui-r"] [:change "ui-r"]] @moved))
      (testing "and the lock is free again after"
        (is (= :again (deref (future (chat-change/guard d (constantly :again))) 3000 :deadlocked)))))))

;; ── How a landing run went, read from its kept output ───────────────────────

(def ^:private refused-output
  ["land · fetching origin"
   "land · running bb nido:land:check at abc"
   "land:check ok · design at entry 4 stands, cleared at entry 6, resting on no survey claim"
   "land:check REFUSED · no-design"
   "  nido's recipe runs on this workstream, and it holds no design record."
   ""
   "How to clear it:"
   "  write what it owes, then land."
   ""
   "land:check ok · the code obeys nido's declared design"
   "land REFUSED · bb nido:land:check refused the tip"
   ""
   "How to clear it:"
   "  clear what it names above, then run it again"
   ""])

(deftest every-refusal-block-is-read-whole-in-the-order-printed
  (let [o (#'chat-change/read-outcome (conj refused-output "publish exited · 1" "land REFUSED · after the end"))]
    (is (= [["land:check REFUSED · no-design"
             "  nido's recipe runs on this workstream, and it holds no design record."
             ""
             "How to clear it:"
             "  write what it owes, then land."]
            ["land REFUSED · bb nido:land:check refused the tip"
             ""
             "How to clear it:"
             "  clear what it names above, then run it again"]]
           (:blocks o))
        "a verdict closes a block, blank lines at a block's end are dropped, nothing after the exit line is read")
    (is (= 1 (:exit o)))
    (is (nil? (:pushed o))))
  (testing "a step and a push close a block too, and a run with no exit line has recorded no end"
    (let [o (#'chat-change/read-outcome ["land pushed · abc123" "land:record REFUSED · the design no longer stands"
                                       "  detail" "land · core not upgraded · FAILED · release did not serve"
                                       "  way out"])]
      (is (= [["land:record REFUSED · the design no longer stands" "  detail"]] (:blocks o)))
      (is (= "abc123" (:pushed o)))
      (is (= "release did not serve" (:failed o)))
      (is (not (contains? o :exit))))))

(deftest an-interrupted-landing-keeps-its-reason
  (let [o (#'chat-change/read-outcome ["land · fetching origin"
                                       "land INTERRUPTED · core-unreachable · the core did not answer, so nothing was pushed"
                                       "publish exited · 1"])]
    (is (= [] (:blocks o)) "an interruption is no refusal block")
    (is (= "land INTERRUPTED · core-unreachable · the core did not answer, so nothing was pushed" (:interrupted o)))
    (is (nil? (:pushed o)))
    (let [text (#'chat-change/outcome-text (assoc o :log "/kept/out"))]
      (is (str/includes? text "bb nido:land exited 1.") "the exit code stands in place of the blocks")
      (is (str/includes? text "land INTERRUPTED · core-unreachable"))
      (is (str/includes? text "/kept/out"))))
  (testing "within a refusal it is one of its lines"
    (is (= [["land REFUSED · tests-red" "land INTERRUPTED · x" "more"]]
           (:blocks (#'chat-change/read-outcome ["land REFUSED · tests-red" "land INTERRUPTED · x" "more" "publish exited · 1"]))))))

(deftest a-refused-publish-says-every-block-and-where-its-output-is
  (forget! "ui-r")
  (quietly [notes]
    (let [moved (atom [])
          d   (desk "ui-r" moved)
          log (kept! refused-output 1)]
      (with-redefs [change/seal!         (constantly "s1")
                    change/latest-output (only-of "ui-r" log)
                    change/publish!      (fn [_ _ _ on-line] (on-line "land · fetching origin") {:exit 1 :log log})]
        (is (chat-change/publish! d "r1"))
        (settle "ui-r")
        ;; the publish rejoins once it has settled, and brings the preview along after that
        (let [deadline (+ (System/currentTimeMillis) 5000)]
          (while (and (not-any? #{[:preview "ui-r"]} @moved) (< (System/currentTimeMillis) deadline))
            (Thread/sleep 10)))
        (is (some #{[:preview "ui-r"]} @moved) "its rejoin has been made")
        (let [[note & more] (said-in notes "ui-r")]
          (is (empty? more) "said once — the rejoin after it finds the note")
          (is (str/starts-with? note "Not published:"))
          (doseq [l (remove str/blank? refused-output) :when (or (str/includes? l "REFUSED")
                                                                 (str/starts-with? l " ")
                                                                 (str/starts-with? l "How"))]
            (is (str/includes? note l) l))
          (is (str/includes? note log))
          (is (= [] (said-elsewhere notes "ui-r" log)) "and in no other chat"))
        (testing "the bar reads the same, from the output, once this process has forgotten the publish"
          (forget! "ui-r")
          (let [{:keys [outcome refused]} (:publishing (chat-change/bar d))]
            (is (nil? refused))
            (is (= log (:log outcome)))
            (is (= 1 (:exit outcome)))
            (is (= 2 (count (:blocks outcome)))))))))
  (forget! "ui-r"))

(deftest an-exit-with-no-block-is-said-by-its-code
  (forget! "ui-x")
  (quietly [notes]
    (let [log (kept! ["land · fetching origin" "Exception in thread main"] 137)]
      (with-redefs [change/seal!         (constantly "s1")
                    change/latest-output (only-of "ui-x" log)
                    change/publish!      (fn [& _] {:exit 137 :log log})]
        (chat-change/publish! (desk "ui-x" (atom [])) "r1")
        (settle "ui-x")
        (is (str/includes? (first (said-in notes "ui-x")) "bb nido:land exited 137"))
        (is (str/includes? (first (said-in notes "ui-x")) log))
        (is (= [] (said-elsewhere notes "ui-x" log)) "and in no other chat"))))
  (forget! "ui-x"))

(deftest a-landed-publish-says-its-commit-and-no-refusal
  (forget! "ui-l")
  (quietly [notes]
    (let [log (kept! ["land pushed · 0123456789ab" "land ok · 0123456789ab is on origin's main"] 0)]
      (with-redefs [change/seal!         (constantly "s1")
                    change/latest-output (only-of "ui-l" log)
                    change/publish!      (fn [& _] {:exit 0 :log log})]
        (chat-change/publish! (desk "ui-l" (atom [])) "r1")
        (settle "ui-l")
        (is (str/starts-with? (first (said-in notes "ui-l")) "Published to main as 0123456789ab."))
        (is (not (str/includes? (first (said-in notes "ui-l")) "REFUSED")))
        (is (= [] (said-elsewhere notes "ui-l" "Published to main as 0123456789ab.")) "and in no other chat"))))
  (forget! "ui-l"))

(deftest a-landing-recorded-in-part-says-so-in-the-recordings-words
  (forget! "ui-i")
  (quietly [notes]
    (let [log (kept! ["land pushed · 0123456789ab"
                      "land:record INCOMPLETE · the landing is recorded; the workstream stays open" ""
                      "How to complete it:" "  run this again" ""] 1)
          d   (desk "ui-i" (atom []))]
      (with-redefs [change/latest-output (constantly log)]
        (chat-change/rejoin! d)
        (is (= [["land:record INCOMPLETE · the landing is recorded; the workstream stays open" ""
                 "How to complete it:" "  run this again"]]
               (get-in (chat-change/bar d) [:publishing :outcome :blocks])))
        (is (str/includes? (str (first (said-in notes "ui-i"))) "the workstream stays open"))
        (is (str/includes? (:detail (first (chat-change/outcome-refs d))) "the workstream stays open")))))
  (forget! "ui-i"))

;; [published-says-an-upgrade-that-did-not-complete]
(deftest a-landing-whose-services-were-not-upgraded-says-so-at-the-next-read
  (quietly [_]
    (let [log (kept! ["land pushed · 0123456789ab" "land ok · 0123456789ab is on origin's main"] 0)
          d   (desk "ui-u" (atom []))
          up  {:words "core not upgraded · FAILED · r2 did not serve" :log "/kept/up.log"}
          of  (fn [] (get-in (chat-change/bar d) [:publishing :outcome :upgrade]))]
      (with-redefs [change/latest-output (constantly log)]
        (is (nil? (of)))
        (with-redefs [control-release/landing-upgrade {"0123456789ab" up}]
          (is (= up (of)) "read at each read, though the landing's output is unchanged")
          (let [{:keys [detail]} (first (chat-change/outcome-refs d))]
            (is (str/includes? detail "r2 did not serve"))
            (is (str/includes? detail "/kept/up.log"))))
        (testing "a landing that pushed nothing, or has not ended, is asked of no upgrade"
          (doseq [l [(kept! ["land REFUSED · x"] 1) (kept! ["land pushed · 0123456789ab"] nil)]]
            (with-redefs [change/latest-output            (constantly l)
                          control-release/landing-upgrade (fn [& _] (is false "not asked"))]
              (is (nil? (of))))))))))

(deftest a-publish-that-starts-no-landing-names-no-output
  (forget! "ui-n")
  (quietly [notes]
    (let [d (desk "ui-n" (atom []))]
      (testing "its output file cannot be made"
        (with-redefs [change/seal!    (constantly "s1")
                      change/publish! (fn [& _] (throw (ex-info "publishes/: permission denied" {})))]
          (chat-change/publish! d "r1")
          (settle "ui-n"))
        (is (str/includes? (:refused (state "ui-n")) "permission denied"))
        (is (str/includes? (peek (said-in notes "ui-n")) "permission denied"))
        (is (not (str/includes? (peek (said-in notes "ui-n")) ".log"))))
      (testing "the change cannot be sealed"
        (with-redefs [change/seal! (fn [& _] (throw (ex-info "jj: no such revision" {})))]
          (chat-change/publish! d "r1")
          (settle "ui-n"))
        (is (str/includes? (:refused (state "ui-n")) "could not be sealed")))
      (testing "the change no longer meets what sealing asks"
        (forget! "ui-n")
        (reset! notes [])
        (with-redefs [change/seal! (constantly nil)]
          (chat-change/publish! d "r1")
          (settle "ui-n"))
        (is (str/includes? (str (:refused (state "ui-n"))) "could not be sealed"))
        (is (str/includes? (str (peek (said-in notes "ui-n"))) "Not published"))
        (is (not (str/includes? (str (peek (said-in notes "ui-n"))) ".log"))))
      (testing "a turn of the chat runs"
        (forget! "ui-n")
        (reset! notes [])
        (with-redefs [chat/transcript (constantly {:items [] :busy? true})
                      change/seal!    (fn [& _] (is false "nothing is sealed"))]
          (is (nil? (chat-change/publish! d "r1"))))
        (is (str/includes? (str (:refused (state "ui-n"))) "a turn of this chat runs"))
        (is (str/includes? (str (peek (said-in notes "ui-n"))) "Not published")))))
  (forget! "ui-n"))

(deftest a-note-owed-by-a-publisher-that-ended-is-said-at-the-next-rejoin
  (forget! "ui-o")
  (quietly [all-notes]
    (let [notes (reify clojure.lang.IDeref (deref [_] (said-in all-notes "ui-o")))
          d   (desk "ui-o" (atom []))
          log (kept! refused-output nil)]
      (with-redefs [change/latest-output (only-of "ui-o" log)]
        (chat-change/rejoin! d)
        (is (empty? @notes) "not while the output records no end")
        (spit log "publish exited · 1\n" :append true)
        (chat-change/rejoin! d)
        (is (= 1 (count @notes)) (pr-str @all-notes))
        (is (str/includes? (first @notes) log))
        (chat-change/rejoin! d)
        (is (= 1 (count @notes)) "a note naming the output is never said again"))))
  (forget! "ui-o"))

(deftest a-landing-that-ends-while-the-chat-is-open-here-is-told-then
  ;; r7-core I1/N1: a live dashboard tells the conversation as the landing ends — by its own exit
  ;; line or by the core's — not only when the chat is next opened
  (forget! "ui-w")
  (reset! @#'chat-change/watched {})
  (with-redefs-fn {#'chat-change/*run-tell* (fn [f] (f))} (fn []
  (quietly [all-notes]
    (let [notes (reify clojure.lang.IDeref
                  (deref [_] (filterv #(= "ui-w" (first %)) @all-notes)))
          moved (atom [])
          open  (atom true)
          d     (assoc (desk "ui-w" moved) :open? (fn [] @open))
          log   (kept! ["land · fetching origin"] nil)]
      (with-redefs [change/latest-output (only-of "ui-w" log)]
        (chat-change/rejoin! d)
        (is (contains? @@#'chat-change/watched ["nido" "ui-w"]) "an open chat is watched")
        (#'chat-change/watch-pass!)
        (is (empty? @notes) "nothing while the landing runs")
        ;; the dashboard that published it was replaced and the core ended its Job: nothing wrote an end
        (spit (str log ".job") (pr-str {:stream "operator" :job "j1"}))
        (with-redefs [nido.boot.jobs/ended (constantly nil)]
          (#'chat-change/watch-pass!)
          (is (empty? @notes) "nothing while the core says the Job runs"))
        (with-redefs [nido.boot.jobs/ended (fn [job] (when (= {:stream "operator" :job "j1"} job)
                                                       {:state :cancelled :why "opener-gone" :ran? true}))]
          (#'chat-change/watch-pass!))
        (is (= 1 (count @notes)) "told on the next look, the chat never reopened")
        (is (str/includes? (second (first @notes)) log))
        (is (str/includes? (second (first @notes)) "Whether this landing published is not known: the landing's Job ended cancelled (opener-gone)")
            "the core's own account reaches the conversation (r8 core N1), not a made-up exit of bb nido:land")
        (is (not (str/includes? (second (first @notes)) "bb nido:land exited")))
        (is (some #{[:change "ui-w"]} @moved) "and the bar redrawn")
        (#'chat-change/watch-pass!)
        (is (= 1 (count @notes)) "said once")
        (reset! open false)
        (#'chat-change/watch-pass!)
        (is (not (contains? @@#'chat-change/watched ["nido" "ui-w"])) "a chat closed here is no longer watched"))))))
  (swap! @#'chat-change/told dissoc ["nido" "ui-w"])
  (reset! @#'chat-change/watched {})
  (forget! "ui-w"))

(deftest a-send-carries-how-the-last-landing-run-went
  (quietly [_]
    (let [d (desk "ui-s" (atom []))]
      (is (= [] (chat-change/outcome-refs d)) "none with no kept output")
      (testing "a refused run: its path, its exit and every block"
        (let [log (kept! refused-output 1)]
          (with-redefs [change/latest-output (only-of "ui-s" log)]
            (let [[{:keys [label detail]} & more] (chat-change/outcome-refs d)]
              (is (nil? more))
              (is (str/includes? label "refused, exit 1"))
              (is (str/includes? detail log))
              (is (str/includes? detail "Ended: exit 1"))
              (is (str/includes? detail "land:check REFUSED · no-design"))
              (is (str/includes? detail "  clear what it names above, then run it again"))))))
      (testing "a landed run that printed a refusal still carries it, with its commit"
        (let [log (kept! ["land pushed · abc123" "land:record REFUSED · the design no longer stands"] 1)]
          (with-redefs [change/latest-output (only-of "ui-s" log)]
            (let [[{:keys [detail]}] (chat-change/outcome-refs d)]
              (is (str/includes? detail "Pushed: abc123"))
              (is (str/includes? detail "land:record REFUSED · the design no longer stands"))))))
      (testing "a run still going has recorded no end"
        (let [log (kept! ["land · fetching origin"] nil)]
          (with-redefs [change/latest-output (only-of "ui-s" log)]
            (is (str/includes? (:detail (first (chat-change/outcome-refs d))) "Ended: not yet"))))))))

(deftest a-core-written-end-that-may-have-pushed-never-says-nothing-was-pushed
  ;; r8 core N1/N2: the core could not confirm the landing's process gone
  (let [o (#'chat-change/read-outcome
           ["land · pushing"
            "the landing's Job ended aborted (budget) and recorded no exit: the landing may have pushed — check main before publishing again"
            "publish exited · -1"])
        t (#'chat-change/outcome-text (assoc o :log "/k.log"))]
    (is (= -1 (:exit o)))
    (is (str/includes? (:core-end o) "may have pushed"))
    (is (str/starts-with? t "Whether this landing published is not known: the landing's Job ended aborted (budget)"))
    (is (not (str/includes? t "Nothing was pushed")))))

(deftest an-agent-is-told-that-nobody-knows-whether-its-landing-published
  ;; told "refused" and "Pushed: nothing", an agent lands the change a second time
  (quietly [_]
    (let [d       (desk "ui-u" (atom []))
          ended   "the landing's Job ended aborted (budget) and recorded no exit: the landing may have pushed — check main before publishing again"
          refs-of (fn [lines exit]
                    (with-redefs [change/latest-output (only-of "ui-u" (kept! lines exit))]
                      (first (chat-change/outcome-refs d))))]
      (testing "a landing that may have pushed"
        (let [{:keys [label detail]} (refs-of ["land · pushing" ended] -1)]
          (is (str/includes? label "whether it published is not known"))
          (is (str/includes? detail (str "Ended: " ended)))
          (is (str/includes? detail "Pushed: not known"))
          (doseq [wrong ["refused" "exit -1" "Pushed: nothing"]]
            (is (not (str/includes? (str label detail) wrong)) wrong))))
      (testing "one whose Job never ran pushed nothing, and nothing refused it"
        (let [{:keys [label detail]} (refs-of ["the landing's Job did not run (the core did not answer)"] -1)]
          (is (str/includes? label "did not land: the landing's Job did not run (the core did not answer)"))
          (is (str/includes? detail "Pushed: nothing"))
          (is (not (str/includes? (str label detail) "exit -1")) "no exit of a landing that had none")))
      (testing "one that recorded its push landed, however its Job ended"
        (let [{:keys [label detail]} (refs-of ["land pushed · abc123" ended] -1)]
          (is (str/includes? label "landed abc123"))
          (is (str/includes? detail "Pushed: abc123 is on origin's main"))
          (is (not (str/includes? (str label detail) "not known")))))
      (testing "one still going has recorded no push yet"
        (is (str/includes? (:detail (refs-of ["land · fetching origin"] nil)) "Pushed: none recorded yet"))))))

(deftest a-landing-with-no-exit-of-its-own-keeps-the-refusals-it-printed
  (doseq [ended ["the landing's Job ended aborted (budget) and recorded no exit: the landing may have pushed — check main before publishing again"
                 "the landing's Job ended cancelled (opener-gone) before its landing began"]]
    (let [t (#'chat-change/outcome-text
             (assoc (#'chat-change/read-outcome ["land:check REFUSED · no-design" "  a way out" ended "publish exited · -1"])
                    :log "/k.log"))]
      (is (str/includes? t ended))
      (is (str/includes? t "land:check REFUSED · no-design\n  a way out") ended)
      (is (str/includes? t "/k.log")))))

(deftest a-watch-pass-runs-no-tell-on-its-own-thread
  ;; r8 core N5: the rejoin that runs jj goes to a task of its own, one per desk at a time
  (let [ran (atom [])]
    (reset! @#'chat-change/watched {["nido" "ui-t"] {:project "nido" :session "ui-t" :open? (constantly true)}})
    (with-redefs-fn {#'chat-change/owed-now? (constantly true)}
      #(with-redefs-fn {#'chat-change/*run-tell* (fn [f] (swap! ran conj f))}
         (fn [] (#'chat-change/watch-pass!) (#'chat-change/watch-pass!))))
    (is (= 1 (count @ran)) "handed off once while it is being told, not run on the watch's thread")
    (reset! @#'chat-change/watched {})
    (reset! @#'chat-change/telling #{})))

(deftest a-preview-that-waits-for-memory-is-said-and-is-no-error
  (let [notes (atom []) shown (atom 0) stands (atom :stopped)
        waits (fn [& _] (reset! stands :waiting) (throw (ex-info "waits" {:nido.session.preview/waiting true})))
        desk  {:project "nido" :session (str "s-" (random-uuid)) :chat {:id "c"} :on-preview #(swap! shown inc)}]
    (with-redefs [preview/ensure! waits preview/refresh! waits preview/standing (fn [& _] {:status @stands})
                  chat/transcript (constantly {:items [] :busy? false})
                  chat/note! (fn [_ t] (swap! notes conj t)) chat/note-error! (fn [_ t] (swap! notes conj [:error t]))]
      (chat-change/ensure-preview! desk)
      (chat-change/ensure-preview! desk)
      (is (= 1 (count @notes)) "asked again while it waits, no second is started")
      (is (re-find #"waits for memory" (first @notes)))
      (is (zero? @shown))
      (#'chat-change/refresh-preview! desk "why: ")
      (is (= 1 @shown) "the frame asks again, and is told that it waits"))))

(deftest a-page-that-waited-for-anothers-start-starts-no-second
  (let [stands (atom :stopped) started (atom 0) go (promise) under-way (promise)
        desk {:project "nido" :session (str "s-" (random-uuid)) :chat {:id "c"}}]
    (with-redefs [preview/standing (fn [& _] {:status @stands}) chat/transcript (constantly {:items [] :busy? false}) chat/note-error! (constantly nil)
                  preview/ensure! (fn [& _] (swap! started inc) (deliver under-way true) (deref go 5000 nil) (reset! stands :failed) (throw (ex-info "load error" {})))]
      (let [one (future (chat-change/ensure-preview! desk)) _ (deref under-way 5000 nil)
            two (future (chat-change/ensure-preview! desk))]
        (Thread/sleep 100)
        (deliver go true)
        @one @two
        (is (= 1 @started))))))

(deftest a-page-that-asks-while-a-turns-end-brings-the-worktree-onto-main-starts-nothing
  ;; the turn has ended by then, and its own refresh is still to come: a start here would be ended by it
  (let [started (atom []) in-rejoin (promise) go (promise)
        desk {:project "nido" :session (str "s-" (random-uuid)) :chat {:id "c"}}]
    (with-redefs [preview/standing (constantly {:status :stopped}) chat/transcript (constantly {:items [] :busy? false})
                  chat-change/rejoin! (fn [d] (chat-change/guard d #(do (deliver in-rejoin true) (deref go 5000 nil))))
                  change/pending (constantly nil)
                  preview/ensure! (fn [& _] (swap! started conj :asked)) preview/refresh! (fn [& _] (swap! started conj :turn-end))]
      (let [end (future (chat-change/after-turn! desk)) _ (deref in-rejoin 5000 nil)
            asked (doall (repeatedly 3 #(future (chat-change/ensure-preview! desk) :answered)))]
        (is (= [:answered :answered :answered] (mapv #(deref % 1000 :waits) asked)) "none waits for the worktree")
        (deliver go true)
        (run! deref (cons end asked))
        (is (= [:turn-end] @started))))))
