(ns nido.core.buffer-read-back-test
  (:require [clojure.test :refer [deftest is]]
            [nido.core.buffer :as buffer]))

(def st {:jobs {"j" {:id "j" :status :completed :started 0 :spec {:instructions "p" :cwd "/w"}
                     :detail {:summary "done"}}}})

(deftest the-job-tool-reads-one-job-whole-without-its-prompt
  (is (= {:id "j" :status :completed :started 0 :spec {:cwd "/w"} :detail {:summary "done"}}
         (buffer/read-back "job" {:job "j"} {:state st})))
  (let [r (buffer/read-back "job" {:job "x"} {:state st})]
    (is (= {:error :job-not-held :job "x"} (dissoc r :why)))
    (is (re-find #"retired" (:why r)) "a Job not held is said to be retired, never to not exist"))
  (is (= {:error :behind} (buffer/read-back "job" {:job "j"} {:error :behind})) "no state: as it is"))

(deftest the-state-tool-reads-the-conductor-view
  (is (= {:jobs {"j" (-> (get-in st [:jobs "j"]) (update :spec dissoc :instructions))}}
         (buffer/read-back "state" {} {:state st}))))
