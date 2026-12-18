(ns nido.proto.readings.l2b
  "L2b on a copy: R3's declaration (`nido.proto.readings.across`) on the library's own forms —
   the pass-through union, admission over the stream key — with no bench host around the engine.

   `l2b :home <copy> [:mode memory|check] [:budget-mb 64] [:out f]`

   - memory (the default): the engine alone, stepped to the head; the heap after collection at the
     head with and without the parse service, the groups each relation holds, what admission holds
     unread.
   - check: the library engine beside the plain R3 engine (every key read), stepped in lockstep. At
     six positions and the head every relation is read whole from both and compared; a row only the
     plain engine holds that names a key the library engine holds unread is classed :unread-stream,
     any other difference is unexplained (exit 1)."
  (:require [clojure.pprint :as pprint]
            [nido.core.fold :as fold]
            [nido.libraries.murmur.engine :as engine]
            [nido.libraries.murmur.vocab :as mv]
            [nido.proto.readings.across :as across]
            [nido.proto.readings.bench :as bench]
            [nido.proto.readings.blobcache :as blobcache]
            [nido.proto.readings.bounded :as b]
            [nido.proto.readings.fact-select :as fact-select]
            [nido.proto.readings.group :as group]
            [nido.proto.readings.l2a :as l2a]
            [nido.proto.readings.measure]
            [nido.proto.readings.vocab :as rv])
  (:import (java.lang.management ManagementFactory)))

(defn read-stream?
  "The admission predicate: the stream kinds the declared readings read (`bounded/read-kinds`)."
  [ws]
  (contains? b/read-kinds (b/stream-kind ws)))

(def declaration
  "R3's declaration with the library's admission over the stream key."
  (assoc across/declaration :admission {:attr :ws :admits `read-stream?}))

(defn- checked [decl]
  (let [r (mv/vocabulary decl)] (or (:ok r) (throw (ex-info (str "refused: " (pr-str r)) r)))))

(defn- load-avg [] (.getSystemLoadAverage (ManagementFactory/getOperatingSystemMXBean)))

(defn- engine-on [home vocab posts]
  (let [{:keys [log cap fetch]} (@#'l2a/open home vocab posts)]
    {:e (engine/engine {:log log :vocab vocab :policies {}}) :cap cap :fetch fetch}))

(defn- compare-at [le pe rels]
  (let [unread (or (:unread (:state (engine/value le))) #{})]
    (into {}
          (for [rel rels]
            (let [got (engine/read-value le (engine/value le) rel {})
                  ref (engine/read-rel pe rel {})]
              (if (or (:failed got) (:failed ref))
                [rel {:failed [(:failed got) (:failed ref)]}]
                (let [g (:ok got) r (:ok ref)
                      only-ref (remove (fn [[k v]] (= v (get g k))) r)
                      only-lib (remove (fn [[k _]] (contains? r k)) g)
                      {un true other false} (group-by (fn [[_ row]] (boolean (some #(contains? unread %) (vals row)))) only-ref)]
                  [rel (cond-> {:rows (count r)}
                         (seq un) (assoc :unread-stream (count un))
                         (or (seq other) (seq only-lib))
                         (assoc :unexplained (+ (count other) (count only-lib))
                                :examples (vec (take 3 (concat other only-lib)))))])))))))

(defn run
  [{:keys [home out mode budget-mb]}]
  (let [home (bench/use-home! home)
        head (@#'bench/last-pos home)
        mode (or mode "memory")
        check? (= "check" mode)
        posts (@#'nido.proto.readings.measure/posts-for home head)
        svc (blobcache/service (* 1048576 (if budget-mb (parse-long (str budget-mb)) 64)))
        _ (reset! rv/parse-service svc)
        _ (bench/empty-entry-caches!)
        lib (engine-on home (checked declaration) posts)
        plain (when check? (engine-on home (checked across/declaration) posts))
        rels (vec (remove #{:fact} (:order (checked across/declaration))))
        samples (set (when check? (conj (map #(* % (quot head 6)) (range 1 6)) head)))
        out (or out (str home "-l2b-" mode ".edn"))
        res (atom {:home home :head head :mode mode :load-start (load-avg)})
        t0 (System/nanoTime)]
    (println "l2b" mode "over" home "head" head "load" (load-avg))
    (binding [fold/*fetch* (:fetch lib) rv/*fetch* (:fetch lib) group/*undeclared* nil]
      (loop [p 1]
        (when (<= p head)
          (reset! (:cap lib) p)
          (let [r (engine/step! (:e lib))] (when (:failed r) (throw (ex-info "the library engine failed" {:failed (:failed r)}))))
          (when plain
            (reset! (:cap plain) p)
            (let [r (engine/step! (:e plain))] (when (:failed r) (throw (ex-info "the plain engine failed" {:failed (:failed r)})))))
          (when (samples p)
            (let [c (compare-at (:e lib) (:e plain) rels)]
              (swap! res update :compared (fnil conj []) {:pos p :rels c})
              (println "compared at" p (pr-str (into {} (keep (fn [[r v]] (when (or (:unexplained v) (:failed v)) [r v]))) c)))))
          (recur (inc p)))))
    (when plain (reset! (:db (:e plain)) nil))
    (let [st (:state (engine/value (:e lib)))
          full (bench/heap-mb)
          _ (blobcache/clear! svc)
          engine-only (bench/heap-mb)]
      (swap! res assoc :heap-mb full :heap-mb-without-parse-service engine-only
             :unread (count (:unread st)) :admitted (count (:admitted st))
             :groups (fact-select/group-counts (:e lib))
             :wall-ms (/ (- (System/nanoTime) t0) 1e6) :load-end (load-avg)))
    (let [unexplained (reduce + 0 (for [{:keys [rels]} (:compared @res) [_ v] rels] (+ (:unexplained v 0) (if (:failed v) 1 0))))]
      (swap! res assoc :unexplained unexplained))
    (println "heap" (:heap-mb @res) "without parse service" (:heap-mb-without-parse-service @res)
             "unexplained" (:unexplained @res) "unread" (:unread @res) "admitted" (:admitted @res))
    (@#'bench/spit-private! out (with-out-str (binding [*print-length* nil *print-level* nil] (pprint/pprint @res))))
    @res))
