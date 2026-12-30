(ns nido.runtime-verify-edits-test
  "The releases dev/runtime's scripts make of this one by editing its source: every text such an edit
   looks for stands in the source once, as the edit asserts where the script builds. A script that builds
   an image finds a text that moved only when it comes to it, minutes or an hour into its run."
  (:require [babashka.fs :as fs]
            [babashka.process :as process]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- edit-programs
  "The programs `text`, a script, writes to edit a release's source, in order: {:name :body :kinds}, `:kinds`
   the arguments a program that makes several releases knows, [nil] for one that makes one."
  [text]
  (for [[_ name body] (re-seq #"(?s)cat > \$T/([\w-]+)\.clj <<'E'\n(.*?)\nE\n" text)
        :when (str/includes? body "(defn edit! ")]
    {:name name :body body
     :kinds (if (str/includes? body "(case (first *command-line-args*)")
              (map second (re-seq #"(?m)^  \"([\w-]+)\" +\(" body))
              [nil])}))

(defn- with-sources
  "Calls `f` with a directory that holds a copy of the files `bodies` name."
  [bodies f]
  (let [d (fs/create-temp-dir)]
    (try
      (doseq [p (distinct (mapcat #(map second (re-seq #"\"((?:src|resources)/[^\"\s]+)\"" %)) bodies))]
        (fs/create-dirs (fs/parent (fs/path d p)))
        (fs/copy p (fs/path d p)))
      (f (str d))
      (finally (fs/delete-tree d)))))

(defn- edited [d {:keys [name body]} kind]
  (spit (str (fs/path d "edit.clj")) body)
  (let [r (apply process/sh {:dir d} "bb" "edit.clj" (when kind [kind]))]
    (is (= 0 (:exit r)) (str name " " kind ": " (:err r)))))

(deftest a-release-made-by-editing-the-source-can-still-be-made
  (let [scripts (for [s (sort (map str (fs/glob "dev/runtime" "*.sh")))
                      :let [text (slurp s) ps (edit-programs text)]
                      :when (seq ps)]
                  [s text ps])]
    (is (seq scripts) "no script edits the source any more: this test reads nothing")
    (doseq [[s text ps] scripts]
      (testing s
        ;; none is read past: every edit! defined is one of a program found here
        (is (= (count (re-seq #"\(defn edit! " text)) (count ps)))
        ;; one that makes several releases makes each of the first, and the script asks for all it knows
        (doseq [{:keys [body kinds] :as p} (filter #(first (:kinds %)) ps)]
          (is (= (set kinds) (set (map second (re-seq #"(?m)(?:^|; )stand_in ([\w-]+) \$" text)))))
          (doseq [k kinds] (with-sources [body] #(edited % p k))))
        ;; the others each go on from the one before
        (let [chain (remove #(first (:kinds %)) ps)]
          (with-sources (map :body chain) (fn [d] (doseq [p chain] (edited d p nil)))))))))
