(ns nido.ui.release-views-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.ui.views :as views]))

(def ^:private no-schedules
  "What the schedules view answers where no project declares a scheduled trigger."
  {:schedules [] :unavailable {}})

(def ^:private host {:cores 4 :load nil :memory nil :disk nil :coordinator nil :kinds nil :need nil})

(defn- card [standing]
  (let [grid (str (views/operations-home-fragment (views/operations-home-cards nil [] {} host standing no-schedules)))]
    (second (re-find #"nido release</div><div class=\"ops-card-num[^\"]*\">([^<]*)<" grid))))

(def ^:private read-standing
  {:reading :read :release "20261205-r" :base "aaaaaaaaaaaaaaaa" :source "/c" :main "bbbbbbbbbbbbbbbb"
   :origin-main "bbbbbbbbbbbbbbbb"
   :fetched-at (System/currentTimeMillis) :fresh true :behind 0})

(deftest the-release-card-says-current-only-for-a-fresh-reading-at-main
  (is (= "current" (card read-standing)))
  (is (= "3 behind main" (card (assoc read-standing :behind 3))))
  (is (str/starts-with? (card (assoc read-standing :fresh false)) "0 behind main, as of ")
      "a stale reading at main is never current")
  (is (= "0 behind main, as of never" (card (assoc read-standing :fresh false :fetched-at nil))))
  (is (= "could not be read" (card {:reading :unreadable :part :base :why "none recorded" :release "r"})))
  (is (= "could not be read" (card nil))))

(deftest the-update-action-shows-only-while-behind-and-no-update-runs
  (let [action? #(str/includes? (views/release-fragment %1 %2) "/operations/release/update")]
    (is (action? (assoc read-standing :behind 2) nil))
    (is (action? (assoc read-standing :behind 2) {:outcome :restored :log "/l" :release "r" :why "w" :checkout-back true}))
    (is (not (action? read-standing nil)) "never while current")
    (is (not (action? (assoc read-standing :behind 2) {:outcome :running :log "/l"})) "never while one runs")
    (is (not (action? {:reading :unreadable :part :main :why "x" :release "r"} nil)))))

(deftest the-page-says-how-the-last-update-went
  (let [f (views/release-fragment (assoc read-standing :behind 1)
                                  {:outcome :unrestored :log "/l" :release "r1" :why "dashboard did not serve" :checkout-back false})]
    (is (str/includes? f "could not be brought back to serving"))
    (is (str/includes? f "NOT put back")))
  (testing "whether the checkout was put back, with every outcome that knows it"
    (doseq [outcome [:restored :kept :unrestored]
            :let [f #(views/release-fragment read-standing {:outcome outcome :log "/l" :release "r1" :why "w" :checkout-back %})]]
      (is (str/includes? (f true) "the checkout was put back") outcome)
      (is (str/includes? (f false) "the checkout was NOT put back") outcome)))
  (is (str/includes? (views/release-fragment read-standing {:outcome :kept :log "/l" :release "r1" :why "w" :checkout-back true})
                     "The upgrade did not start: w. Release r1 goes on; the checkout was put back."))
  (is (str/includes? (views/release-fragment read-standing {:outcome :upgraded :log "/l" :release "r2"}) "release r2 is live"))
  (testing "a refusal says it changed nothing only while the checkout is where it stood"
    (is (str/includes? (views/release-fragment read-standing {:outcome :refused :log "/l" :why "w" :checkout-back true})
                       "changed nothing"))
    (let [f (views/release-fragment read-standing {:outcome :refused :log "/l" :why "w" :checkout-back false})]
      (is (not (str/includes? f "changed nothing")) f)
      (is (str/includes? f "left its checkout changed") f))))

(deftest a-clutch-following-releases-reads-behind-its-tag
  (let [s (assoc read-standing :target "release/2026-12-16-2" :behind 4)]
    (is (= "4 behind release/2026-12-16-2" (card s)))
    (is (= "4 behind main" (card (assoc s :target "main@origin"))))
    (is (str/includes? (views/release-fragment s nil) "Update to release/2026-12-16-2 (4 behind)"))))

(deftest the-page-shows-origins-main-whatever-the-clutch-follows
  (let [row (fn [standing]
              (second (re-find #"<th>origin&apos;s main</th><td[^>]*>([^<]*)</td>"
                               (str (views/release-fragment standing nil)))))]
    (is (= "bbbbbbbbbbbb" (row read-standing)))
    (is (= "could not be read" (row (assoc read-standing :target "release/2026-12-16-2" :origin-main nil))))
    (is (= "cccccccccccc" (row (assoc read-standing :target "release/2026-12-16-2" :origin-main "cccccccccccccccc"))))))

(deftest a-held-value-says-its-age-and-that-its-renewal-failed
  (let [grid (fn [release taken]
               (str (views/operations-home-fragment
                     (views/operations-home-cards nil [] {} host release no-schedules {:host {:at 1 :old? false} :release taken}))))
        now  (System/currentTimeMillis)]
    (is (str/includes? (grid nil {:at nil}) ">reading<") "before the first value")
    (is (not (str/includes? (grid read-standing {:at now :old? false}) "as of ")) "a value that is current says nothing")
    (let [old (grid read-standing {:at now :old? true})]
      (is (re-find #"as of (?:\d+ \w+ )?\d\d:\d\d:\d\d" old))
      (is (not (str/includes? old "last refresh failed")) "merely old is not failed"))
    (let [failed (grid read-standing {:at now :old? false :failed "jj exited 1"})]
      (is (str/includes? failed "as of "))
      (is (str/includes? failed "last refresh failed"))
      (is (str/includes? failed "jj exited 1")))
    (let [never (grid nil {:at nil :failed "jj exited 1"})]
      (is (str/includes? never "could not be read"))
      (is (str/includes? never "last refresh failed")))
    (is (str/includes? (views/release-fragment read-standing nil {:at now :old? true}) "as of "))))
