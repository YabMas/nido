(ns nido.runtime-verbs-test
  "dev/runtime/verbs.edn says of every verb nido has how it is known to work in nido's runtime. A verb
   added to bb.edn says so too, and a row that names a script holds only while the script runs it."
  (:require [babashka.fs :as fs]
            [babashka.process :as process]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(def ^:private table (edn/read-string (slurp "dev/runtime/verbs.edn")))

(def ^:private verbs
  (into (sorted-set)
        (keep #(second (re-matches #"nido:(.+)" (str %))))
        (keys (:tasks (edn/read-string {:default (fn [_ v] v)} (slurp "bb.edn"))))))

(defn- code
  "A script's text without what names a verb and does not run it: its comment lines, and what grep
   and sed are handed to look for."
  [script]
  (->> (str/split-lines (slurp (str (fs/path "dev/runtime" script))))
       (remove #(str/starts-with? (str/triml %) "#"))
       (map #(str/replace % #"\b(grep|sed) [^|;&]*" "$1 "))
       (str/join "\n")))

(def ^:private dry? #(str/includes? % ":dry-run true"))

(defn- lines-of [text pred] (->> (str/split-lines text) (filter pred) (str/join "\n")))

(defn- runs? [text verb]
  (boolean (re-find (re-pattern (str "nido[ :]" (java.util.regex.Pattern/quote verb) "(?![\\w:!-])")) text)))

(deftest every-verb-has-one-row
  (let [rows (concat (mapcat val (:run table)) (mapcat val (:dry-run table)) (:recipe table) (mapcat second (:not-run table)))]
    (is (= [] (vec (remove (set rows) verbs)))
        "a verb with no row: run it in a script under dev/runtime, or say in dev/runtime/verbs.edn why not")
    (is (= [] (vec (remove verbs (distinct rows)))) "a row for a verb bb.edn does not have")
    (is (= [] (for [[v n] (frequencies rows) :when (< 1 n)] v)) "a verb in two rows")
    (is (every? (comp not str/blank? first) (:not-run table)))))

(deftest a-script-runs-the-verbs-its-row-says
  (doseq [[script vs] (:run table) :let [text (lines-of (code script) (complement dry?))]]
    (is (= [] (vec (remove #(runs? text %) vs))) (str script " no longer runs these, or only dry")))
  (doseq [[script vs] (:dry-run table) :let [text (lines-of (code script) dry?)]]
    (is (= [] (vec (remove #(runs? text %) vs))) (str script " no longer runs these dry")))
  (let [blocks (->> (re-seq #"(?m)^ *```sh\n *# cutover [\s\S]*?```" (slurp "docs/reference/cutover.md")) (str/join "\n"))]
    (is (= [] (vec (remove #(runs? blocks %) (:recipe table)))) "the cutover recipe's blocks no longer run these")))

(deftest only-an-accounts-own-refusal-excuses-a-review
  (let [d (str (fs/create-temp-dir {:prefix "refused-"}))
        log! (fn [name & lines] (spit (str (fs/path d name)) (str (str/join "\n" lines) "\n")))
        init "{\"type\":\"system\",\"subtype\":\"init\",\"session_id\":\"s1\"}"
        limit "{\"type\":\"rate_limit_event\",\"rate_limit_info\":{\"status\":\"rejected\",\"resetsAt\":1,\"rateLimitType\":\"seven_day\"}}"
        said  (fn [error? text] (str "{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":" error? ",\"result\":\"" text "\"}"))
        run (fn [& [since]]
              (select-keys @(process/process ["bb" "dev/runtime/refused.clj" d (str (or since 0))] {:out :string :err :string})
                           [:exit :out]))]
    (try
      (is (= 1 (:exit (run))) "no launch at all is no refusal")
      (log! "judge-1.log" init limit (said true "You've hit your weekly limit"))
      (is (= {:exit 0 :out "Claude: usage limit seven_day\n"} (run)))
      (log! "judge-2.log" init (said false "the judge wrote of a usage limit"))
      (is (= 0 (:exit (run))) "one that answered takes nothing from it")
      (log! "judge-3.log" init (said true "a tool answered 401 Unauthorized: usage limit"))
      (let [r (run)]
        (is (= 1 (:exit r)) "one that failed for another reason does, whatever its text says")
        (is (str/includes? (:out r) "judge-3.log")))
      (is (= 1 (:exit (run (+ 60 (quot (System/currentTimeMillis) 1000))))) "nor does a launch from before this run count")
      (fs/delete (fs/path d "judge-3.log"))
      (log! "judge-4.log" "ERROR: You've hit your usage limit.")
      (log! "judge-4-claude.log" init (said true "crashed"))
      (is (= 1 (:exit (run))) "a refused agent another stood in for is judged by the stand-in")
      (finally (fs/delete-tree d)))))
