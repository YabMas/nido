(ns nido.design.scope-loop-test
  "The far end of the scope loop: a session briefed with the part of the design a baseline scoped
   is briefed with what fukan answers for that selection."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.design.check :as design]
   [nido.platform.core :as core]
   [nido.platform.project :as project]))

(def ^:private the-scope '[(Band ?n) (named ?n "Lane")])

(defn- with-nido-root [f]
  (let [tmp (fs/create-temp-dir)]
    (try (with-redefs [core/nido-root (constantly (str tmp))] (f tmp))
         (finally (fs/delete-tree tmp)))))

(deftest the-briefing-asks-fukan-for-that-part-of-the-design
  (testing "the far end: what the session is actually briefed with"
    (with-nido-root
      (fn [_]
        (let [wt (fs/create-temp-dir)]
          (try
            (fs/create-dirs (fs/path wt "canvas"))
            (spit (str (fs/path wt "canvas" "bands.clj")) "(ns canvas.bands)")
            (with-redefs [project/get-project
                          (constantly {:design {:cmd ["sh" "-c" "echo \"$0 $*\"; exit 0"]}})]
              (is (str/includes? (:document (design/describe "p" wt the-scope))
                                 "--select [(Band ?n) (named ?n \"Lane\")]")
                  "the scope the baseline settled on, asked of fukan verbatim"))
            (finally (fs/delete-tree wt))))))))
