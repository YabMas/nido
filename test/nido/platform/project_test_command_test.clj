(ns nido.platform.project-test-command-test
  (:require
   [clojure.test :refer [deftest is]]
   [nido.platform.project :as project]))

(deftest a-projects-test-command-is-what-it-declares
  (with-redefs [project/get-project
                (fn [n] ({"none"   {}
                          "argv"   {:test-command ["bb" "nido:test" ":suite" ":own"]}
                          "cmd"    {:test-command {:project-command :ci}}
                          "string" {:test-command "bb ci"}
                          "empty"  {:test-command []}
                          "extra"  {:test-command {:project-command :ci :lock "x"}}
                          "refstr" {:test-command {:project-command "ci"}}} n))]
    (is (nil? (project/test-command :none)) "a project that declares none answers nil")
    (is (nil? (project/test-command :unregistered)))
    (is (= ["bb" "nido:test" ":suite" ":own"] (project/test-command :argv)))
    (is (= {:project-command :ci} (project/test-command "cmd")))
    (doseq [[n v] [["string" "bb ci"] ["empty" []] ["extra" {:project-command :ci :lock "x"}]
                   ["refstr" {:project-command "ci"}]]]
      (is (= {:error :undeclared-test-command :value v} (project/test-command n))
          (str "an unknown shape is refused by name, never read as none or run: " (pr-str v))))))
