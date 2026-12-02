(ns nido.session.casualties-split-test
  (:require
   [babashka.fs :as fs]
   [clojure.edn :as edn]
   [clojure.test :refer [deftest is]]
   [nido.session.casualties :as casualties]
   [nido.session.state :as state]))

(def ^:private boot {:id "1761000000" :began-at "2026-10-25T10:00:00Z"})

(defn- casualty [id p] {:instance-id id :entry {:instance-id id :project-name p}})

(defn- with-dir [f]
  (let [tmp (fs/create-temp-dir)]
    (try (with-redefs [state/casualties-dir (constantly (str (fs/path tmp "casualties")))]
           (fs/create-dirs (fs/path tmp "casualties"))
           (f (str (fs/path tmp "casualties"))))
         (finally (fs/delete-tree tmp)))))

(deftest a-group-s-casualties-move-with-their-settled-marks
  (let [taken (atom nil)]
    (with-dir
      (fn [d]
        (spit (str (fs/path d "1761000000.edn"))
              (pr-str {:boot boot :casualties [(casualty "a--1" "a") (casualty "a--2" "a") (casualty "b--1" "b")]
                       :settled #{"a--1" "b--1"}}))
        (spit (str (fs/path d "1760000000.edn"))
              (pr-str {:boot {:id "1760000000"} :casualties [(casualty "a--3" "a")] :settled #{}}))
        (reset! taken (casualties/take-projects! ["a"]))
        (is (= #{"a--1" "a--2" "a--3"} (set (mapcat #(map :instance-id (:casualties %)) @taken))))
        (is (= #{"a--1"} (into #{} (mapcat :settled) @taken)))
        (is (= {:casualties [(casualty "b--1" "b")] :settled #{"b--1"}}
               (select-keys (edn/read-string (slurp (str (fs/path d "1761000000.edn")))) [:casualties :settled])))
        (is (not (fs/exists? (fs/path d "1760000000.edn"))) "a record left empty is deleted")))
    (with-dir
      (fn [d]
        (casualties/put! @taken)
        (casualties/put! @taken)
        (let [r (edn/read-string (slurp (str (fs/path d "1761000000.edn"))))]
          (is (= boot (:boot r)))
          (is (= ["a--1" "a--2"] (map :instance-id (:casualties r))) "a second put adds nothing")
          (is (= #{"a--1"} (:settled r))))
        (is (fs/exists? (fs/path d "1760000000.edn")))))))
