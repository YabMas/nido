(ns tasks.nido-ui-test
  (:require
   [clojure.test :refer [deftest is]]
   [nido.platform.process :as proc]
   [tasks.nido-ui :as ui]))

(def ^:private bind-port #'ui/bind-port)

(deftest a-dashboard-binds-its-bands-first-port-and-no-other
  (with-redefs [ui/dashboard-port (constantly 8800)]
    (is (= 8800 (bind-port {})))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"takes no :port" (bind-port {:port 12800}))
        "an operator's :port could be another clutch's dashboard's")))

(deftest a-preview-binds-only-the-port-its-ledger-holds-for-it
  (with-redefs [proc/port-holder (fn [p] (when (= 9123 p) "preview:p/s"))]
    (is (= 9123 (bind-port {:port 9123 :owner "preview:p/s"})))
    (is (thrown? clojure.lang.ExceptionInfo (bind-port {:port 9124 :owner "preview:p/s"})))
    (is (thrown? clojure.lang.ExceptionInfo (bind-port {:port 9123 :owner "preview:q/s"})))))

(deftest in-the-runtime-a-dashboard-binds-the-port-its-container-publishes
  ;; a runtime clutch is registered with a band of its own; its container publishes the dashboard's
  ;; in-container port at the clutch's port, so binding the band's first port would serve nothing
  (with-redefs [nido.platform.enclosure.container/runtime? (constantly true)
                nido.platform.clutch/current (constantly [:clutch {:name "b" :band [18960 18969]}])]
    (is (= nido.platform.runtime/ui-port (#'ui/dashboard-port))))
  (with-redefs [nido.platform.enclosure.container/runtime? (constantly false)
                nido.platform.clutch/current (constantly [:clutch {:name "b" :band [18960 18969]}])]
    (is (= 18960 (#'ui/dashboard-port)))))
