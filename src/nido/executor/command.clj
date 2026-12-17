(ns nido.executor.command
  "The command executor, for `nido.core.turn`: an Attempt is one run of the argv its Job's spec
   declares (`:argv`), in the directory the spec names (`:cwd`), with the environment every core
   Attempt is given — which names the Attempt's Job, so a Job the command opens through the job
   client is owned by this one and admitted as any Job is. No agent runs, nothing is asked, and an
   Attempt is never resumed: a second Attempt runs the argv again. When its Job is
   Aborted or cancelled, its process and that process's descendants in the Attempt's own Enclosure
   are ended, as any Attempt's are; a Job the command opened runs in an Enclosure of its own and ends
   with its owner.

   Its outcome is the process's: exit 0 is :completed and any other end is :failed. The output it
   carries is the command's report (`read-report`): the last line of its stdout that starts
   `NIDO-REPORT ` and reads as an EDN map, kept as it reads, and nothing when it printed none. It
   reads nothing else of the command's output and interprets no report key."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]))

(def ^:private marker "NIDO-REPORT ")

(defn- report-of [line]
  (when (str/starts-with? line marker)
    (let [m (try (edn/read-string (subs line (count marker))) (catch Exception _ nil))]
      (when (map? m) m))))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :map]]}
  read-report
  "The report a finished command left on its stdout: the EDN map on the last line that starts
   `NIDO-REPORT ` and reads as one, or nil when no line does."
  [stdout]
  (some report-of (reverse (str/split-lines (str stdout)))))

(defn- launch
  "What to start for an Attempt: exactly the argv the Job's spec names, with no environment of its
   own beyond the one the core gives every Attempt."
  [{:keys [spec]}]
  {:argv (vec (:argv spec)) :env {} :files {}})

(defn- outcome
  "The outcome of a finished Attempt: :completed when its process exited 0, else :failed; its
   output the report its stdout carries."
  [{:keys [stdout exit]}]
  (let [report (read-report stdout)]
    (cond-> (if (= 0 exit)
              {:outcome :completed}
              {:outcome :failed :detail {:reason :exit :exit exit}})
      report (assoc :output report))))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  executor
  "The command executor, built from the core's options, which it needs none of."
  [_opts]
  {:launch  launch
   :outcome outcome})
