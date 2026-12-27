(ns nido.test.containers
  "The runtime's containers as a test stands them in."
  (:require [clojure.string :as str]))

(defn whose?
  "Whether runtime call `argv` asks whose a container is, by its labels."
  [argv]
  (and (= "inspect" (second argv)) (boolean (some #(str/includes? (str %) "nido.clutch") argv))))

(defn owned
  "Runtime stand-in `call`, each container it answers an inspect of being `role` `of` of clutch `b`,
   its id its name."
  [call role of]
  (fn [argv opts]
    (let [r (call argv opts)]
      (if (and (whose? argv) (zero? (:exit r 1)))
        (assoc r :out (str/join "\t" [(last argv) "b" role (if (= "session" role) of "") (if (= "service" role) of "")]))
        r))))

(defn runtime
  "A runtime holding `held`, an atom of {name {:id :clutch :role :of}}, each running: answers an
   inspect of one by name or id, and stops or removes it. Every call goes to the atom `calls`."
  [held calls]
  (fn [argv _]
    (swap! calls conj argv)
    (let [n (last argv)
          [nm {:keys [id clutch role of]}] (first (filter (fn [[k v]] (#{k (:id v)} n)) @held))
          none {:exit 1 :out "" :err (str "Error response from daemon: No such container: " n)}]
      (case (second argv)
        "inspect" (cond (nil? nm) none
                        (whose? argv) {:exit 0 :out (str/join "\t" [id clutch role (if (= "session" role) of "") (if (= "service" role) of "")])}
                        :else {:exit 0 :out "true nido:1"})
        "stop"    (if nm (do (swap! held assoc-in [nm :stopped?] true) {:exit 0 :out n}) none)
        "rm"      (if nm (do (swap! held dissoc nm) {:exit 0 :out n}) none)
        {:exit 0 :out ""}))))
