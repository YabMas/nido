(ns nido.session.services.eval-start-admission-test
  "An app start is admitted where it is decided: a caller that probed the app up and skipped
   admission still never evaluates a start form unleased."
  (:require
   [clojure.test :refer [deftest is]]
   [nido.platform.admission :as admission]
   [nido.platform.process :as proc]
   [nido.session.services.eval :as eval-svc]))

(deftest an-app-that-stopped-after-the-probe-is-not-started-unleased
  (let [evals (atom 0)]
    (with-redefs-fn {#'proc/tcp-open?         (fn [port] (= port 7001)) ; nREPL up, the app down
                     #'eval-svc/eval-on-repl! (fn [& _] (swap! evals inc))}
      (fn []
      ;; A lifecycle verb's scope, holding no lease yet: the branch that skipped admission.
      (let [e (try (with-bindings {#'admission/*scope* :nido.platform.admission/unleased}
                     (eval-svc/start-app! {:start-form "(start)"}
                                          {:app-port 7002 :nrepl-port 7001 :host "h"}
                                          {:session {:instance-id "i" :project-name "p"}}))
                   nil
                   (catch Exception e e))]
        (is (admission/needs-lease? e) "it asks its scope for the lease")
        (is (zero? @evals) "and evaluates no start form"))))))
