(ns sim.kit
  "Canvas text for scenarios: levels, groupings, claims, justifications."
  (:require [clojure.string :as str]))

(defn levels [members]
  (str "(Level intent \"What it is for.\" {:produced-on \"intent\"})\n"
       "(Level design \"How it is built.\" {:above intent :member [" (str/join " " members) "]})\n"
       "(Level impl \"The code.\" {:above design :produced-on \"code\"})\n"))

(defn grouping [nm doc] (str "(Grouping " nm " " (pr-str doc) ")\n"))

(defn claim [nm doc owner reads & {:keys [kind source] :or {kind "guarantee" source "judged"}}]
  (str "(Claim " nm " " (pr-str doc) " {" (when owner (str ":owner " owner " ")) ":reads [" (str/join " " reads) "] :kind "
       (pr-str kind) " :source " (pr-str source) "})\n"))

(defn justify [nm owner target premises]
  (str "(Justification " nm " \"Because.\" {:owner " owner " :target " target " :premises [" (str/join " " premises)
       "] :form \"composition\"})\n"))
