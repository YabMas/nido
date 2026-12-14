(ns nido.domain.project
  "A project: what a unit of work changes, named as it was registered. A workstream's state holds
   nothing of a project but its name, so the project is only what units name.")

(def Project
  [:map
   [:project/id {:doc "the name the project was registered under; the coordinator holds it as a keyword, the core's streams as a string"}
    [:or :keyword :string]]])
