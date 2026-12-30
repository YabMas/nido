(ns nido.runtime-verify-steps-test
  "The steps `PART=B sh dev/runtime/verify-clutch.sh <names>` runs alone: every one can be named, one that is
   left out is named as not run, and such a run's last line is not that of a whole one."
  (:require [babashka.process :as process]
            [clojure.set :as set]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(def ^:private text (slurp "dev/runtime/verify-clutch.sh"))

(def ^:private named
  "The names the script takes."
  (str/split (second (re-find #"case \" (broken [^\"]+) \" in" text)) #" "))

(defn- between [from to]
  (let [i (str/index-of text from)] (subs text i (str/index-of text to i))))

(def ^:private part-b
  "Part B with every step's own lines left out: what decides which steps are begun, and what they are called."
  (->> (str/split-lines (between "if part B; then\n" "\nfi\n\nif part A; then\nstep \"the dashboard alone"))
       (filter #(re-find #"^ *(if asked |if needs |for k in |set -- \$k|PINXM=none)" %))
       (map #(cond-> % (re-find #"^ *if asked " %) (str " :; fi")))
       ;; a loop holds one step, the line after its set --
       (reduce (fn [out l] (cond-> (conj out l) (str/includes? (str (peek out)) "set -- $k") (conj "done"))) [])
       (str/join "\n")))

(defn- walked
  "The names and the stand-ins a run asked for `args` begins, and what it says at its end."
  [& args]
  (apply process/sh {:extra-env {"PART" "B"}} "sh" "-euc"
         (str "T=$(mktemp -d); C=c; PINX=x; pass=0; fail=0; pend=0; step() { echo \"BEGUN $*\"; }; pin() { echo id; }; stand_in() { echo \"BUILT $1\"; }\n"
              "RXM=1; RXR=1; RXE=1; RXS=1; RXQ=1; RXU=1; ZONE=z; P=p\n"
              (between "ONLY=\"$*\"" "C=${C:-build-b}") part-b "\n"
              (between "[ -z \"$NOTRUN\" ]" "[ \"$fail\" = 0 ]\n"))
         "sh" args))

(defn- lines [r start] (filter #(str/starts-with? (str/trim %) start) (str/split-lines (:out r))))

(deftest every-step-of-part-b-can-be-named
  (let [asked (map second (re-seq #"(?m)^ *if asked ([\w$-]+)" text))
        loops (for [[_ ks] (re-seq #"(?m)^for k in (\"\w.*PINX.*); do$" text)]
                (map second (re-seq #"\"([\w-]+) \$PINX" ks)))]
    (is (= (set named) (set (concat (remove #(str/includes? % "$") asked) (first loops) (map #(str "cut-" %) (second loops))))))
    (is (set/subset? (set (mapcat #(str/split (second %) #" ") (re-seq #"(?m)^if needs ([^;]+);" text))) (set named))))
  (is (= 2 (:exit (walked "no-such-step")))))

(deftest a-run-of-named-steps-never-reads-as-a-whole-one
  (let [whole (walked)
        one   (walked "together" "limit")]
    (is (= 0 (:exit whole)) (:err whole))
    (is (= (count named) (count (lines whole "BEGUN"))))
    (is (= 6 (count (lines whole "BUILT"))))
    (is (not (str/includes? (:out whole) "NOT")))
    (is (= 0 (:exit one)) (:err one))
    (is (= 2 (count (lines one "BEGUN"))))
    (is (= ["BUILT ends" "BUILT short"] (lines one "BUILT")))
    (is (= (remove #{"together" "limit"} named) (map #(second (re-find #"NOT RUN  ([\w-]+):" %)) (lines one "NOT RUN"))))
    (is (str/includes? (last (str/split-lines (:out one))) "0 pending; NOT A WHOLE RUN: only together limit, and not broken"))))
