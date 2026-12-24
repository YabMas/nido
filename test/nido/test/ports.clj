(ns nido.test.ports
  "A port for a test that must know its number before anything listens on it.

   A test that opens the listener itself binds port 0 and reads the port back: nothing can take it
   first. Opening port 0, closing it and handing on its number does not do: the system may give that
   port to the next program that asks for one, or that connects out."
  (:require
   [nido.platform.process :as process]))

(defn ^{:malli/schema [:=> [:cat] :int]} quiet-port
  "A port nothing listens on now, from a range no system hands out by itself — macOS starts at
   49152, Linux at 32768 — and nido gives no session, database or clutch. Only a program that
   asks for this number can take it."
  []
  (or (first (filter process/port-free? (repeatedly 100 #(+ 20000 (rand-int 10000)))))
      (throw (ex-info "a hundred ports between 20000 and 30000 were all taken" {}))))
