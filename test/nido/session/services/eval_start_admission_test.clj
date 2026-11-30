(ns nido.session.services.eval-start-admission-test
  "An app start is admitted where it is decided: a caller that probed the app up and skipped
   admission still never evaluates a start form unleased."
  (:require
   [clojure.test :refer [deftest is]]
   [nido.platform.admission :as admission]
   [nido.platform.process :as proc]
   [nido.session.services.eval :as eval-svc]))

(deftest an-app-that-stopped-after-the-probe-is-not-started-unleased
  (let [events (atom [])]
    ;; nREPL up, the app down — until a start form has been evaluated.
    (with-redefs-fn {#'proc/tcp-open?         (fn [port] (or (= port 7001) (boolean (some #{:eval} @events))))
                     #'eval-svc/eval-on-repl! (fn [& _] (swap! events conj :eval))
                     #'admission/admit!       (fn [kind _] (swap! events conj :admit) {:id "l" :kind kind})
                     #'admission/release!     (constantly nil)}
      (fn []
        ;; A lifecycle verb's scope, holding no lease yet: the branch that skipped admission.
        (admission/with-admission-scope
         :session-start {}
         #(eval-svc/start-app! {:start-form "(start)"}
                               {:app-port 7002 :nrepl-port 7001 :host "h"}
                               {:session {:instance-id "i" :project-name "p"}}))))
    (is (= :admit (first @events)) "it asks its scope for the lease before any start form")
    (is (some #{:eval} @events) "and evaluates the start form only under it")))
