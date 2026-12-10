(ns nido.core.turn-paths-test
  "A turn's spec, committed in one home and moved into another before it ran, is launched with
   the paths of the home that reads it."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [nido.platform.clutch :as clutch]
            [nido.core.turn :as turn]))

(deftest a-moved-turn-launches-with-the-paths-of-the-home-reading-it
  (let [a    "/tmp/nido-turn-paths-a"
        b    "/tmp/nido-turn-paths-b"
        spec {:executor :claude
              :instructions "/recover-session Failures: {{path/0}}\n\nIts status file is {{path/status}}"
              :paths {"0" (str a "/failures/f1.edn") "status" (str a "/runs/r/status.edn")}}
        ;; as the store writes it under `a` and reads it under `b`
        moved (clutch/resolve-home-refs b (clutch/home-refs a spec))
        text  (:instructions (#'turn/with-paths moved))]
    (is (str/includes? text (str b "/failures/f1.edn")))
    (is (str/includes? text (str b "/runs/r/status.edn")))
    (is (not (str/includes? text a)))))
