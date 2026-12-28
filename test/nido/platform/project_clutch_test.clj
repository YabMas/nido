(ns nido.platform.project-clutch-test
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.clutch :as clutch]
   [nido.platform.core :as core]
   [nido.platform.project :as project]))

(defn- refusal [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:refused (ex-data e)))))

(defn- with-home [current f]
  (let [h (fs/create-temp-dir {:prefix "home-"})]
    (try (with-redefs [core/nido-home (constantly (str h)) clutch/current (constantly current)]
           (f (str h)))
         (finally (fs/delete-tree h)))))

(deftest nido-registers-in-the-mothership-alone
  (with-home [:clutch {:name "brian" :mothership? false}]
    (fn [h]
      (is (= :nido-outside-mothership (refusal #(project/add! "nido" h))))
      (is (empty? (project/list-projects)) "nothing written")
      (is (= h (:directory (project/add! "brian" h))) "any other project registers")))
  (with-home [:clutch {:name "mothership" :mothership? true}]
    (fn [h]
      (is (= h (:directory (project/add! "nido" h))))
      (is (= :nido-in-mothership (refusal #(project/remove! "nido"))))
      (is (contains? (project/list-projects) "nido") "still registered")))
  (testing "the legacy home allows both, as today"
    (with-home [:legacy "/h"]
      (fn [h]
        (project/add! "nido" h)
        (is (true? (project/remove! "nido")))))))

(deftest add-keeps-the-entry-it-is-given
  (with-home [:legacy "/h"]
    (fn [h]
      (project/add! "brian" h {:landing :pr-squash :directory "/elsewhere"})
      (is (= {:landing :pr-squash :directory h} (project/get-project "brian"))
          "the directory given wins over the entry's"))))

(deftest a-name-that-keys-two-projects-files-is-refused
  (with-home [:legacy "/h"]
    (fn [h]
      (is (= :project-name (refusal #(project/add! "a--b" h)))
          "a runtime's id <project>--<key> would be two projects'")
      (is (= :project-name (refusal #(project/add! "images" h)))
          "chats/images is the chat image store")
      (doseq [bad ["_demo" "a b" "x')" "../x" "-a" "" "$x" "a\nb"]]
        (is (= :project-name (refusal #(project/add! bad h))) (pr-str bad)))
      (is (empty? (project/list-projects)) "nothing written")
      (is (= h (:directory (project/add! "a-b" h))) "a single - is a name like any other"))))
