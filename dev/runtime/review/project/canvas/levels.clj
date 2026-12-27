(ns canvas.levels
  "The ladder the fabric places the demo's claim on."
  (:require [canvas.demo.board :as board]
            [fukan.fabric.level :refer [Level]]))

(Level intent "What a change is for: its goal, which a review puts here." {:produced-on "intent"})
(Level design "The declared elements." {:above intent :member [board/demo-board]})
(Level implementation "The code." {:above design :produced-on "code"})
