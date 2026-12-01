(ns nido.ui.chat-change-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.coordinator.control :as control]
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

(defmacro ^:private quietly
  "No turn running anywhere, worktrees already on main, notes collected in `notes`."
  [[notes] & body]
  `(let [~notes (atom [])]
     (with-redefs [chat/transcript   (constantly {:items [] :busy? false})
                   chat/note!        (fn [c# text#] (swap! ~notes conj [(:session c#) text#]))
                   chat/note-error!  (fn [c# text#] (swap! ~notes conj [(:session c#) text#]))
                   change/pending    (constantly nil)
                   change/landing    (constantly nil)
                   change/onto-main! (constantly [])
                   control/latest-landing (constantly nil)
                   preview/refresh!  (constantly nil)]
       ~@body)))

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
          landed  (atom [])]
      (with-redefs [change/seal!    (fn [_ s rev] (str s "-" rev))
                    change/publish! (fn [_ s _ on-line]
                                      (on-line "land · fetching origin")
                                      (when (= "ui-a" s) @release)
                                      (swap! landed conj s)
                                      (on-line (str "land pushed · " (if (= s "ui-a") "aaaa" "bbbb")))
                                      0)]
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
        (is (= "aaaa" (:landed (state "ui-a"))))
        (is (= "bbbb" (:landed (state "ui-b"))))
        (is (some #(= ["ui-b" "Published to main as bbbb."] %) @notes)))))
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
      (is (= [[:change "ui-t"]] @moved) "a refused refresh tells no one the preview moved")
      (is (str/includes? (second (last @notes)) "still shows the code before this turn")))))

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
