(ns demo.board
  "The board: labels the runs it is given.")

(defn- label [run] (str (:id run)))

(defn ^{:malli/schema [:=> [:cat [:sequential :map]] [:sequential :string]]}
  render
  "The labels of `runs`, in their order."
  [runs]
  (mapv label runs))
