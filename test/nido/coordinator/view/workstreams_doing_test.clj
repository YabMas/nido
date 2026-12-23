(ns nido.coordinator.view.workstreams-doing-test
  "The one phrase every surface renders. It is shared so that the board, the
   pane, the TUI and the CLI cannot describe one workstream four ways."
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.record.activity :as activity]
   [nido.coordinator.view.workstreams :as wsv]))

(deftest nothing-underway-renders-nothing
  (testing "nil rather than a placeholder, so a caller decides whether to draw
            anything at all — most rows have no activity and should show none"
    (is (nil? (wsv/doing-label nil)))
    (is (nil? (wsv/doing-label {})))))

(deftest every-claim-kind-reads-as-something-a-person-is-doing
  (testing "the reader of a board asks what is happening, not which subsystem
            is running, so no label is the activity's own name"
    (doseq [kind activity/kinds]
      (let [s (wsv/doing-label {:source :claim :kind kind})]
        (is (string? s) (str kind " has no label"))
        (is (not (str/includes? s (name kind)))
            (str kind " renders as its own keyword name rather than as a phrase"))))))

(deftest an-unknown-kind-degrades-to-its-name
  (testing "a claim written by a newer nido must not vanish from the board — a
            reader can act on an odd word, not on a blank"
    (is (= "some-future-round"
           (wsv/doing-label {:source :claim :kind :some-future-round})))))

(deftest the-core-s-rebase-is-no-agent-working
  (is (= "agent working" (wsv/doing-label {:source :core :activity :working})))
  (is (= "rebasing onto main" (wsv/doing-label {:source :core :activity :working :rebase? true}))))

(deftest an-unknown-source-renders-nothing-rather-than-guessing
  (is (nil? (wsv/doing-label {:source :something-else :phase :x}))))

(deftest a-running-round-reads-as-where-it-has-got
  (is (= "review round 2 · fixing · 2 items"
         (wsv/doing-label {:source :claim :kind :diff-review
                           :progress {:round 2 :phase :fix :findings 2}}))
      "the round, the phase running in it, and how many items its reading routed")
  (is (= "review round 1 · reading the fabric"
         (wsv/doing-label {:source :claim :kind :diff-review :progress {:round 1 :phase :reading}}))
      "before the round has routed anything, no count is guessed"))

(deftest between-phases-and-before-a-round-the-label-still-reads
  (is (= "review round 1 · 0 items"
         (wsv/doing-label {:source :claim :kind :diff-review
                           :progress {:round 1 :phase nil :findings 0}}))
      "no phase running is said by leaving it out, not by guessing one")
  (is (= "reviewing the diff" (wsv/doing-label {:source :claim :kind :diff-review}))
      "and a claim whose progress could not be read keeps the kind's own phrase"))
