(ns nido.metrology.store-test
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.metrology.series :as series]
   [nido.metrology.store :as sut]))

(def ^:private minute 60000)
(def ^:private hour (* 60 minute))
(def ^:private day (* 24 hour))

(defmacro ^:private with-root [[sym] & body]
  `(let [~sym (str (fs/create-temp-dir))]
     (try ~@body (finally (fs/delete-tree ~sym)))))

(defn- forget!
  "Drop what this process remembers of the store, as a restarted collector would have."
  []
  (reset! @#'sut/last-fast {})
  (reset! @#'sut/watermarks {})
  (reset! @#'sut/parsed {}))

(defn- files [root] (into (sorted-map) (for [f (fs/glob root "**") :when (fs/regular-file? f)]
                                         [(str (fs/relativize root f)) (slurp (str f))])))

(defn- pt [unit metric t v] {:unit unit :metric metric :t t :v v})

(defn- aged!
  "What retention does to the store by today: the fine segments past it that are folded are gone."
  [root]
  (doseq [k [:raw :1m] :let [{:keys [segment keep]} (sut/tiers k)]]
    (#'sut/expire! root k segment keep (System/currentTimeMillis))))

(defn- minutes
  "The 1-minute buckets of \"u\"'s `metric` in [from, to)."
  [root metric from to]
  (get-in (sut/read-span root from to {:tier :1m}) [:series ["u" metric nil]]))

(deftest a-pass-is-appended-and-read-back-raw
  (with-root [root]
    (let [now (System/currentTimeMillis)
          t0 (- now (* 10 minute))]
      (sut/append! root {:kind :fast :at t0 :covered #{"a.scope"}
                         :points [(pt "a.scope" :unit/mem-bytes t0 100)
                                  (assoc (pt "a.scope" :unit/io-read-bytes t0 7) :partial true)
                                  (pt "host" :host/load1 t0 1.25)]})
      (sut/append! root {:kind :jvm :at (+ t0 1000) :covered #{"a.scope"}
                         :points [(pt "a.scope" :jvm/threads (+ t0 1000) 12)]})
      (sut/append! root {:kind :fast :at (+ t0 15000) :covered #{"a.scope"}
                         :points [(pt "a.scope" :unit/mem-bytes (+ t0 15000) 300)]})
      (let [w (sut/read-window root "a.scope" :unit/mem-bytes (- now hour) now)]
        (is (= :raw (:tier w)) "a recent window is read raw, and says so")
        (is (= [{:t t0 :v 100} {:t (+ t0 15000) :v 300}] (:points w))))
      (is (= [{:t t0 :v 7 :partial true}] (:points (sut/read-window root "a.scope" :unit/io-read-bytes (- now hour) now))))
      (is (= [{:t t0 :v 1.25}] (:points (sut/read-window root "host" :host/load1 (- now hour) now))))
      (is (= ["a.scope" "host"] (sut/units root (- now hour) now))))))

(deftest the-store-only-appends
  (with-root [root]
    (let [t0 (- (System/currentTimeMillis) (* 5 hour))
          before (do (sut/append! root {:kind :fast :at t0 :covered #{"a"} :points [(pt "a" :unit/pids t0 1)]})
                     (sut/downsample! root (+ t0 (* 2 hour)))
                     (files root))
          _ (sut/append! root {:kind :fast :at (+ t0 1000) :covered #{"a"} :points [(pt "a" :unit/pids (+ t0 1000) 2)]})
          _ (sut/downsample! root (+ t0 (* 3 hour)))
          after (files root)]
      (doseq [[f text] before]
        (is (str/starts-with? (get after f "") text) (str f " was only appended to"))))
    (testing "a pass without its kind, time or coverage appends nothing"
      (with-root [r2]
        (is (thrown? Exception (sut/append! r2 {:kind :fast :at 1 :points [(pt "a" :unit/pids 1 1)]})))
        (is (thrown? Exception (sut/append! r2 {:at 1 :covered #{} :points []})))
        (is (thrown? Exception (sut/append! r2 {:kind :fast :covered #{} :points []})))
        (is (empty? (files r2)))))))

(deftest units-appear-and-vanish-between-fast-passes-alone
  (with-root [root]
    (forget!)
    (let [t (- (System/currentTimeMillis) hour)
          pass (fn [kind at covered] (sut/append! root {:kind kind :at at :covered covered :points []}))]
      (pass :fast t #{"a" "b"})
      (pass :jvm (+ t 1) #{"z"})
      (pass :fast (+ t 15000) #{"b" "c"})
      (pass :dirs (+ t 16000) #{"/d"})
      (forget!)                                   ; the collector restarts
      (pass :fast (+ t 30000) #{"c"})
      (pass :fast (+ t 45000) #{})
      (pass :fast (+ t 60000) #{"a"})
      (is (= [{:at t :unit "a" :event :appeared}
              {:at t :unit "b" :event :appeared}
              {:at (+ t 15000) :unit "c" :event :appeared}
              {:at (+ t 15000) :unit "a" :event :vanished}
              {:at (+ t 30000) :unit "b" :event :vanished}
              {:at (+ t 45000) :unit "c" :event :vanished}
              {:at (+ t 60000) :unit "a" :event :appeared}]
             (sut/events root t (+ t hour)))
          "the first :fast pass's units appear; later ones against the :fast pass before, across a restart;
           :jvm and :dirs passes record nothing")
      (is (= [{:at (+ t 15000) :unit "c" :event :appeared} {:at (+ t 15000) :unit "a" :event :vanished}]
             (sut/events root (+ t 15000) (+ t 15001)))))))

(deftest a-pass-after-every-fast-pass-expired-records-all-it-covers
  (with-root [root]
    (forget!)
    (let [t    (* day (quot (- (System/currentTimeMillis) (* 40 day)) day))
          now  (+ t (* 20 day))
          pass (fn [at covered] (sut/append! root {:kind :fast :at at :covered covered :points []}))]
      (pass t #{"a" "b"})
      (sut/downsample! root now)
      (pass now #{"a"})
      (is (= [{:at now :unit "a" :event :appeared}] (sut/events root now (+ now hour)))
          "by a collector that never restarted, as by one that did"))))

(deftest closed-buckets-are-aggregated-per-tier
  (with-root [root]
    (forget!)
    ;; Three days back: retention takes the raw points once they are folded, not the minutes.
    (let [base (* hour (quot (- (System/currentTimeMillis) (* 3 day)) hour))
          m :unit/mem-bytes]
      (sut/append! root {:kind :fast :at base :covered #{"u"}
                         :points [(pt "u" m base 10) (pt "u" m (+ base 30000) 20) (pt "u" m (+ base minute) 30)
                                  (pt "u" m (+ base hour 5000) 99)]})
      (sut/downsample! root (+ base (* 3 minute)))
      (is (= [{:t base :min 10 :max 20 :sum 30 :count 2 :last 20 :first 10 :first-t base}]
             (minutes root m base (+ base hour)))
          "only the minute that closed two minutes before now: min, max, sum, count, last, and its first reading and when")
      (sut/downsample! root (+ base (* 2 hour)))
      (aged! root)
      (let [w (sut/read-window root "u" m base (+ base (* 2 hour)))]
        (is (= :1m (:tier w)) "a window three days back is read from the 1-minute tier, and says so")
        (is (= [{:t base :min 10 :max 20 :sum 30 :count 2 :last 20 :first 10 :first-t base}
                {:t (+ base minute) :min 30 :max 30 :sum 30 :count 1 :last 30 :first 30 :first-t (+ base minute)}
                {:t (+ base hour) :min 99 :max 99 :sum 99 :count 1 :last 99 :first 99 :first-t (+ base hour 5000)}]
               (:points w)))
        (is (= {:n 3 :over :buckets :p50 30.0 :p95 92.1 :max 99.0 :mean 39.75 :last 99.0}
               (series/window-stats (:points w)))
            "window stats over bucket means (15, 30, 99), the max of maxima, the mean of every point
             ((30 + 30 + 99) / 4), labelled buckets"))
      (is (= [(str base "\tu\tunit/mem-bytes\t10\t30\t60\t3\t30\t0\t\t10\t" base)]
             (str/split-lines (slurp (str (fs/path root "1h" (str (* day (quot base day)) ".tsv"))))))
          "the hour bucket, folded from its minutes once its hour was written there, its first reading the first minute's"))))

(deftest a-slow-pass-holds-its-minute-open-until-it-lands
  (with-root [root]
    (forget!)
    (let [base (* hour (quot (- (System/currentTimeMillis) (* 3 day)) hour))
          m :jvm/threads
          read-1m #(minutes root m base (+ base hour))]
      (sut/append! root {:kind :fast :at base :covered #{"u"} :points [(pt "u" :unit/pids base 1)]})
      (sut/holding-open root (+ base 5000)
                        (fn []
                          ;; The :fast passes go on downsampling while this pass is still read.
                          (sut/downsample! root (+ base (* 10 minute)))
                          (is (empty? (read-1m)) "no bucket closes while a pass begun in it is read")
                          {:kind :jvm :at (+ base 5000) :covered #{"u"}
                           :points [(pt "u" m (+ base 5000) 40)]}))
      (sut/downsample! root (+ base (* 10 minute)))
      (is (= [{:t base :min 40 :max 40 :sum 40 :count 1 :last 40 :first 40 :first-t (+ base 5000)}] (read-1m))
          "the slow pass's points are in its minute's one aggregate, once it landed"))))

(deftest a-pass-past-its-deadline-appends-nothing-though-no-downsample-ran-since
  ;; [the-daemon-collects-outside-the-halt]: a :fast pass that hangs is followed by none
  (with-root [root]
    (forget!)
    (let [base (- (System/currentTimeMillis) minute)
          r    (with-redefs [sut/hold-deadline 5]
                 (sut/holding-open root base
                                   (fn [] (Thread/sleep 30)
                                     {:kind :fast :at base :covered #{"u"} :points [(pt "u" :unit/pids base 1)]})))]
      (is (= :fast (:failed r)))
      (is (empty? (sut/events root 0 (System/currentTimeMillis))) "and records no unit's appearance"))))

(deftest a-pass-past-its-deadline-loses-its-hold-and-appends-nothing
  (with-root [root]
    (forget!)
    (let [base (* hour (quot (- (System/currentTimeMillis) (* 3 day)) hour))
          late (+ base sut/hold-deadline minute)
          read-1m #(minutes root % base (+ base hour))
          r (sut/holding-open root (+ base 5000)
                              (fn []
                                ;; A :fast pass well past the deadline: the tiers go on closing.
                                (sut/append! root {:kind :fast :at late :covered #{"u"}
                                                   :points [(pt "u" :unit/pids (+ base 6000) 1)]})
                                (sut/downsample! root late)
                                (is (= [1] (map :last (read-1m :unit/pids)))
                                    "the hung pass's minute closed once its hold passed the deadline")
                                {:kind :jvm :at (+ base 5000) :covered #{"u"}
                                 :points [(pt "u" :jvm/threads (+ base 5000) 40)]}))]
      (is (= :jvm (:failed r)) "the pass is answered failed")
      (is (empty? (:points (sut/read-window root "u" :jvm/threads base (+ base hour)))))
      (sut/downsample! root (+ late hour))
      (is (empty? (read-1m :jvm/threads)) "nothing of it, raw or aggregated, lands behind its closed minute"))))

(deftest partial-readings-stay-marked-in-every-tier
  (with-root [root]
    (forget!)
    (let [base (* day (quot (- (System/currentTimeMillis) (* 20 day)) day))
          m :unit/io-read-bytes]
      (sut/append! root {:kind :fast :at base :covered #{"u"}
                         :points [(assoc (pt "u" m base 10) :partial true) (pt "u" m (+ base 30000) 20)
                                  (pt "u" :unit/pids base 3)]})
      (sut/downsample! root (+ base (* 2 hour)))
      (aged! root)
      (forget!)
      (is (= [true] (map :partial (:points (sut/read-window root "u" m (- base hour) (+ base minute))))))
      (is (= :1h (:tier (sut/read-window root "u" m (- base hour) (+ base minute)))))
      (is (nil? (:partial (first (:points (sut/read-window root "u" :unit/pids (- base hour) (+ base minute)))))))
      (is (true? (:partial (series/window-stats (:points (sut/read-window root "u" m (- base hour) (+ base minute))))))
          "the stats over a partial reading say so")
      (is (= {"u" {m {nil {:t base :v 20 :tier :1h :partial true}} :unit/pids {nil {:t base :v 3 :tier :1h}}}}
             (sut/latest root (System/currentTimeMillis)))
          "a unit only the hour tier retains is listed, its partial reading marked"))))

(deftest a-segment-past-retention-waits-for-the-next-tier-to-aggregate-it
  (with-root [root]
    (forget!)
    ;; 72 hours of points with no downsample — the :fast passes failed — then catch-up resumes.
    (let [now (System/currentTimeMillis)
          base (* hour (quot (- now (* 72 hour)) hour))
          m :jvm/threads
          ts (map #(+ base (* % hour)) [0 10 30 60])]
      (sut/append! root {:kind :jvm :at base :covered #{"u"} :points (mapv #(pt "u" m % 7) ts)})
      (sut/downsample! root now)
      (is (seq (filter #(<= (+ base (* 10 hour)) (parse-long (str/replace (str (fs/file-name %)) ".tsv" "")))
                       (fs/list-dir (str root "/raw"))))
          "raw past its 48 hours is kept while the 1-minute tier has not reached it")
      (dotimes [_ 100] (sut/downsample! root now))
      (is (= (set (take 3 ts))
             (set (map :t (:points (sut/read-window root "u" m base (+ base (* 40 hour)))))))
          "every point aggregated into the 1-minute tier before its raw segment went")
      (is (empty? (filter #(< (parse-long (str/replace (str (fs/file-name %)) ".tsv" "")) (- now (* 49 hour)))
                          (fs/list-dir (str root "/raw"))))
          "and once aggregated, retention removes it"))))

(defn- holding!
  "A store that holds one reading of \"u\" every `width` from `from` back to where each tier begins."
  [root now begins]
  (doseq [[tier from] begins
          :let [w (or (get-in sut/tiers [tier :bucket]) (* 5 minute)) seg (get-in sut/tiers [tier :segment])]
          [s ts] (group-by #(* seg (quot % seg)) (range (* w (quot (- now from) w)) now w))]
    (fs/create-dirs (fs/path root (name tier)))
    (spit (str (fs/path root (name tier) (str s ".tsv")))
          (str/join (for [t ts] (if (= :raw tier) (str t "\tu\tunit/pids\t1\t0\t\n")
                                    (str t "\tu\tunit/pids\t1\t1\t1\t1\t1\t0\t\t1\t" t "\n")))))))

(deftest a-window-reads-the-finest-tier-that-covers-it
  (with-root [root]
    (let [now (System/currentTimeMillis)]
      (holding! root now {:raw (* 48 hour) :1m (* 14 day) :1h (* 20 day)})
      (is (= :raw (:tier (sut/read-window root "u" :unit/pids (- now (* 47 hour)) now))))
      (is (= :1m (:tier (sut/read-window root "u" :unit/pids (- now (* 49 hour)) now))))
      (is (= :1m (:tier (sut/read-window root "u" :unit/pids (- now (* 13 day)) now))))
      (is (= :1h (:tier (sut/read-window root "u" :unit/pids (- now (* 15 day)) now)))))))

(deftest a-tier-holds-what-is-on-disk-whatever-its-retention-says
  (testing "a point no coarser tier has yet, past its retention, is read and is a baseline"
    (with-root [root]
      (forget!)
      (let [now (System/currentTimeMillis) t (- now (* 49 hour)) k ["u" :unit/pids nil]]
        (doseq [[at v] [[t 7] [(- now hour) 9]]]
          (sut/append! root {:kind :jvm :at at :covered #{"u"} :points [(pt "u" :unit/pids at v)]}))
        (is (= {:tier :raw :points [{:t t :v 7} {:t (- now hour) :v 9}]}
               (select-keys (sut/read-window root "u" :unit/pids t now) [:tier :points])))
        (is (= {k {:t t :v 7 :tier :raw}} (:before (sut/read-span root (+ t minute) now))))
        (sut/downsample! root now)
        (is (= 7 ((some-fn :v :last) (get (:before (sut/read-span root (- now (* 2 hour)) now)) k)))))))
  (testing "a collector down for 60 hours and back for five minutes: every window answers"
    (with-root [root]
      (forget!)
      (let [now (System/currentTimeMillis) back (- now (* 5 minute)) down (- now (* 60 hour))
            pass (fn [t] (sut/append! root {:kind :fast :at t :covered #{"u"} :points [(pt "u" :unit/pids t 1)]}))]
        (doseq [t (range (- down (* 3 hour)) down (* 5 minute))] (pass t) (sut/downsample! root t))
        (doseq [runs [0 1 100]]
          (when (zero? runs) (doseq [t (range back now minute)] (pass t)))
          (dotimes [_ runs] (sut/downsample! root now))
          (doseq [span [(* 6 minute) (* 20 minute) hour (* 12 hour) (* 47 hour) (* 49 hour) (* 59 hour)]
                  :let [w (sut/read-window root "u" :unit/pids (- now span) now)]]
            (is (= [:raw 5] [(:tier w) (count (:points w))]) (str span " ms back, after " runs " runs")))
          (is (seq (:points (sut/read-window root "u" :unit/pids (- now (* 62 hour)) now))))
          (is (= (quot (- down (* 5 minute)) minute)
                 (quot (:t (get (:before (sut/read-span root (- now hour) now)) ["u" :unit/pids nil])) minute))
              "the last reading before it went down"))))))

(deftest a-segment-lost-from-a-tier-is-not-filled-from-another
  (with-root [root]
    (let [now (* hour (quot (System/currentTimeMillis) hour))
          ago #(- now (* % hour))]
      (holding! root now {:raw (* 10 hour) :1m (* 10 hour)})
      (doseq [[s p] (@#'sut/segments root :raw) :when (<= (ago 6) s (dec (ago 4)))] (fs/delete p))
      (let [w (sut/read-window root "u" :unit/pids (ago 8) now)]
        (is (= [:raw (* 6 12)] [(:tier w) (count (:points w))]) "the finest that holds its beginning, its hole in it"))
      (is (= :raw (:tier (sut/read-window root "u" :unit/pids (ago 5) now))) "also where the window begins in the hole")
      (doseq [[s p] (@#'sut/segments root :raw) :when (< s (ago 4))] (fs/delete p))
      (is (= :1m (:tier (sut/read-window root "u" :unit/pids (ago 5) now))) "once nothing older is held, the coarser covers more"))))

(deftest retention-removes-whole-expired-segments
  (with-root [root]
    (forget!)
    (let [now (System/currentTimeMillis)
          put! (fn [tier t] (let [f (str (fs/path root tier (str t ".tsv")))]
                              (fs/create-dirs (fs/parent f)) (spit f "") f))
          floor (fn [t w] (* w (quot t w)))
          raw-old (put! "raw" (floor (- now (* 49 hour)) (* 5 minute)))
          raw-new (put! "raw" (floor (- now (* 47 hour)) (* 5 minute)))
          m-old (put! "1m" (floor (- now (* 15 day)) hour))
          m-new (put! "1m" (floor (- now (* 13 day)) hour))
          h-old (put! "1h" (floor (- now (* 401 day)) day))
          h-new (put! "1h" (floor (- now (* 398 day)) day))]
      (sut/downsample! root now)
      (is (not (fs/exists? raw-old)) "raw: 48 hours")
      (is (fs/exists? raw-new))
      (is (not (fs/exists? m-old)) "1 minute: 14 days")
      (is (fs/exists? m-new))
      (is (not (fs/exists? h-old)) "1 hour: 400 days")
      (is (fs/exists? h-new)))))

(deftest each-label-is-a-series-of-its-own-in-every-tier
  (with-root [root]
    (forget!)
    (let [base (* day (quot (- (System/currentTimeMillis) (* 3 day)) day))
          m :jvm/gc-seconds
          lab (fn [p l] (assoc p :label l))]
      ;; Two JVMs in one unit: 101's counter keeps rising while 102's is lower — summed or
      ;; interleaved, 102 would read as a reset of 101.
      (sut/append! root {:kind :jvm :at base :covered #{"u"}
                         :points [(lab (pt "u" m base 50) "101") (lab (pt "u" m base 2) "102")
                                  (lab (pt "u" m (+ base 30000) 60) "101") (lab (pt "u" m (+ base 30000) 3) "102")]})
      (sut/downsample! root (+ base (* 2 hour)))
      (aged! root)
      (forget!)
      (let [w (sut/read-window root "u" m base (+ base hour) "101")]
        (is (= :1m (:tier w)))
        (is (= "101" (:label w)))
        (is (= [{:t base :min 50 :max 60 :sum 110 :count 2 :last 60 :first 50 :first-t base}] (:points w)) "101's minute, alone"))
      (is (= [{:t base :min 2 :max 3 :sum 5 :count 2 :last 3 :first 2 :first-t base}]
             (:points (sut/read-window root "u" m base (+ base hour) "102"))))
      (is (empty? (:points (sut/read-window root "u" m base (+ base hour))))
          "no unlabelled series is made of labelled points")
      (is (= {"101" {:t base :v 60 :tier :1m} "102" {:t base :v 3 :tier :1m}}
             (get-in (sut/latest root (System/currentTimeMillis)) ["u" m]))
          "latest keeps each label's newest value"))))

(deftest a-line-written-before-labels-reads-as-unlabelled
  (with-root [root]
    (forget!)
    (let [t (- (System/currentTimeMillis) minute)
          seg (* 5 minute (quot t (* 5 minute)))]
      (fs/create-dirs (fs/path root "raw"))
      (spit (str (fs/path root "raw" (str seg ".tsv"))) (str t "\tu\tunit/pids\t4\t0\n"))
      (is (= [{:t t :v 4}] (:points (sut/read-window root "u" :unit/pids (- t 1000) (+ t 1000))))))))

(deftest a-bucket-written-before-first-readings-reads-without-them
  (with-root [root]
    (forget!)
    (let [base (* hour (quot (- (System/currentTimeMillis) (* 3 day)) hour))]
      (fs/create-dirs (fs/path root "1m"))
      (spit (str (fs/path root "1m" (str base ".tsv")))
            (str base "\tu\tunit/pids\t1\t2\t3\t2\t2\t0\t\n"))
      (is (= [{:t base :min 1 :max 2 :sum 3 :count 2 :last 2}]
             (:points (sut/read-window root "u" :unit/pids base (+ base hour)))))
      (is (= [{:t base :unit "u" :metric :unit/pids :min 1 :max 2 :sum 3 :count 2 :last 2}]
             (#'sut/aggregate (#'sut/tier-buckets root :1m base (+ base hour)) hour))
          "an hour folded from such minutes claims no first reading it does not have"))))

(deftest every-text-field-reads-back-exactly-what-was-written
  (with-root [root]
    (forget!)
    (let [base (* day (quot (- (System/currentTimeMillis) (* 3 day)) day))
          m :jvm/heap-used-bytes
          u "/home/u/.nido/odd\tdir\nname\\x2d"
          labels ["a\tb" "a" " " "" "x\\ty" "n\nl"]]
      ;; Each JVM a series of its own: a tab in a label must not read back as another
      ;; JVM's, whitespace must not read as no label, and the empty name is not "none".
      (sut/append! root {:kind :fast :at base :covered #{u}
                         :points (into [(pt u m base 1)]
                                       (map-indexed (fn [i l] (assoc (pt u m base (+ 10 i)) :label l)) labels))})
      (sut/append! root {:kind :fast :at (+ base 15000) :covered #{}
                         :points []})
      (is (= [{:at base :unit u :event :appeared} {:at (+ base 15000) :unit u :event :vanished}]
             (sut/events root base (+ base minute)))
          "a lifecycle event's unit reads back whole")
      (is (= (set (cons {:t base :unit u :metric m :v 1}
                        (map-indexed (fn [i l] {:t base :unit u :metric m :v (+ 10 i) :label l}) labels)))
             (set (#'sut/raw-points root (- base 1000) (+ base 1000))))
          "every raw point reads back with its unit, metric and label — none where it had none")
      (sut/downsample! root (+ base (* 2 hour)))
      (aged! root)
      (forget!)
      (doseq [[i l] (map-indexed vector labels)]
        (let [w (sut/read-window root u m base (+ base hour) l)]
          (is (= :1m (:tier w)))
          (is (= [{:t base :min (+ 10 i) :max (+ 10 i) :sum (+ 10 i) :count 1 :last (+ 10 i) :first (+ 10 i) :first-t base}] (:points w))
              (str "1m series " (pr-str l)))))
      (is (= [{:t base :min 1 :max 1 :sum 1 :count 1 :last 1 :first 1 :first-t base}]
             (:points (sut/read-window root u m base (+ base hour)))))
      (is (= (set (cons nil labels)) (set (keys (get-in (sut/latest root (System/currentTimeMillis)) [u m]))))))))

(deftest every-series-of-a-metric-is-read-in-one-pass
  (with-root [root]
    (let [now (System/currentTimeMillis)
          t0 (- now (* 10 minute))]
      (sut/append! root {:kind :fast :at t0 :covered #{"a.scope" "b.scope"}
                         :points [(pt "a.scope" :unit/oom-kills t0 0)
                                  (pt "b.scope" :unit/oom-kills t0 1)
                                  (pt "a.scope" :unit/mem-bytes t0 100)
                                  (assoc (pt "c.scope" :jvm/threads t0 3) :label "7")]})
      (sut/append! root {:kind :fast :at (+ t0 15000) :covered #{"a.scope"}
                         :points [(pt "a.scope" :unit/oom-kills (+ t0 15000) 2)]})
      (let [r (sut/read-series root #{:unit/oom-kills :jvm/threads} (- now hour) now)]
        (is (= :raw (:tier r)))
        (is (= {["a.scope" :unit/oom-kills nil] [{:t t0 :v 0} {:t (+ t0 15000) :v 2}]
                ["b.scope" :unit/oom-kills nil] [{:t t0 :v 1}]
                ["c.scope" :jvm/threads "7"]    [{:t t0 :v 3}]}
               (:series r))
            "every unit's series of each metric asked for, by unit, metric and label; nothing else")))))

(deftest read-span-answers-every-series-of-one-tier
  (with-root [root]
    (forget!)
    (let [now (System/currentTimeMillis)
          t0 (- now (* 10 minute))
          lab (fn [p l] (assoc p :label l))]
      (sut/append! root {:kind :fast :at t0 :covered #{"a.scope"}
                         :points [(pt "a.scope" :unit/mem-bytes t0 100)
                                  (assoc (pt "a.scope" :unit/io-read-bytes t0 7) :partial true)
                                  (pt "host" :host/load1 t0 1.25)]})
      (sut/append! root {:kind :jvm :at (+ t0 1000) :covered #{"a.scope"}
                         :points [(lab (pt "a.scope" :jvm/threads (+ t0 1000) 12) "4242")]})
      (sut/append! root {:kind :fast :at (+ t0 15000) :covered #{"a.scope"}
                         :points [(pt "a.scope" :unit/mem-bytes (+ t0 15000) 300)]})
      (let [{:keys [tier series]} (sut/read-span root (- now hour) now)]
        (is (= :raw tier))
        (is (= {["a.scope" :unit/mem-bytes nil] [{:t t0 :v 100} {:t (+ t0 15000) :v 300}]
                ["a.scope" :unit/io-read-bytes nil] [{:t t0 :v 7 :partial true}]
                ["host" :host/load1 nil] [{:t t0 :v 1.25}]
                ["a.scope" :jvm/threads "4242"] [{:t (+ t0 1000) :v 12}]}
               series)
            "every series of the window keyed by unit, metric and label, and no owner"))
      (testing "each overlapping segment is parsed once for every series"
        (let [parses (atom 0)
              real @#'sut/read-lines]
          (forget!)
          (with-redefs [sut/read-lines (fn [path parse] (swap! parses inc) (real path parse))]
            (sut/read-span root (- now hour) now))
          (is (= (count (fs/list-dir (fs/path root "raw"))) @parses)))))))

(deftest read-span-reads-the-tier-it-is-asked-for
  (with-root [root]
    (forget!)
    (let [base (* day (quot (- (System/currentTimeMillis) (* 3 day)) day))]
      (sut/append! root {:kind :fast :at base :covered #{"u"}
                         :points [(pt "u" :unit/pids base 2) (pt "u" :unit/pids (+ base 30000) 4)]})
      (sut/downsample! root (+ base (* 3 hour)))
      (sut/downsample! root (+ base (* 3 hour)))
      (let [r (sut/read-span root base (+ base hour) {:tier :1h})]
        (is (= :1h (:tier r)))
        (is (= {["u" :unit/pids nil] [{:t base :min 2 :max 4 :sum 6 :count 2 :last 4 :first 2 :first-t base}]} (:series r))))
      (is (= :raw (:tier (sut/read-span root base (+ base hour)))) "unasked, the finest tier that holds the window")
      (aged! root)
      (is (= :1m (:tier (sut/read-span root base (+ base hour))))
          "and the next once retention took that"))))

(deftest an-agents-pass-is-appended-and-records-no-lifecycle
  (with-root [root]
    (forget!)
    (let [t (- (System/currentTimeMillis) (* 10 minute))
          u "agent/claude/c1"]
      (sut/append! root {:kind :agents :at t :covered #{u "agent-pass"}
                         :points [(assoc (pt u :agent/input-tokens t 12) :label "claude-opus-5-5")
                                  (pt "agent-pass" :agent/pass t 1)]})
      (is (= [{:t t :v 12}] (:points (sut/read-window root u :agent/input-tokens (- t minute) (+ t minute) "claude-opus-5-5"))))
      (is (= [] (sut/events root (- t hour) (+ t hour))) "lifecycle stays the :fast passes' alone")
      (is (= t (get-in (sut/latest root (+ t minute)) ["agent-pass" :agent/pass nil :t]))))))

(deftest a-span-reads-every-series-from-one-tier-and-what-came-before-it
  (with-root [root]
    (forget!)
    (let [now (System/currentTimeMillis)
          old (* minute (quot (- now (* 3 day)) minute))      ; only the 1-minute tier keeps it
          recent (- now hour)
          inside (- now (* 10 minute))
          m :agent/input-tokens
          s1 ["agent/claude/a" m "opus"] s2 ["agent/claude/b" m "opus"] s3 ["agent/claude/a" :agent/busy-ms nil]
          p (fn [[u metric label] t v] (cond-> (pt u metric t v) label (assoc :label label)))]
      (sut/append! root {:kind :agents :at old :covered #{} :points [(p s1 old 1) (p s2 old 5)]})
      (sut/append! root {:kind :agents :at recent :covered #{} :points [(p s1 recent 2) (p s3 recent 100)]})
      (sut/append! root {:kind :agents :at inside :covered #{} :points [(p s1 inside 3) (assoc (p s3 inside 200) :partial true)]})
      (dotimes [_ 100] (sut/downsample! root now))
      (let [span (sut/read-span root (- now (* 30 minute)) now)]
        (is (= :raw (:tier span)))
        (is (= {s1 [{:t inside :v 3}] s3 [{:t inside :v 200 :partial true}]} (:series span))
            "every series in the window, raw, keyed by unit, metric and label")
        (is (= {s1 {:t recent :v 2 :tier :raw}
                s3 {:t recent :v 100 :tier :raw}
                s2 {:t old :min 5 :max 5 :sum 5 :count 1 :last 5 :first 5 :first-t old :tier :1m}}
               (:before span))
            "each series' newest point before the window, from the finest tier that holds it"))
      (let [span (sut/read-span root (- now (* 4 day)) now)]
        (is (= :1m (:tier span)) "a span older than raw keeps is read from the 1-minute tier")
        (is (= [{:t old :min 1 :max 1 :sum 1 :count 1 :last 1 :first 1 :first-t old}] (subvec (get (:series span) s1) 0 1)))
        (is (= {} (:before span)) "nothing before it"))
      (is (= :1h (:tier (sut/read-span root (- now hour) now {:tier :1h}))) "a coarser tier, asked for"))))

(deftest one-clutch-per-machine-reads-the-agent-conversations
  (let [cs [{:name "mothership" :home "/m/homes/mothership"} {:name "brian" :home "/m/homes/brian"}]]
    (is (true? (sut/agents-clutch? cs [:clutch {:name "mothership"}])) "the first clutch the registry lists")
    (is (false? (sut/agents-clutch? cs [:clutch {:name "brian"}])) "any other clutch")
    (is (false? (sut/agents-clutch? cs [:refused {:why "x" :clutches cs}])))
    (is (true? (sut/agents-clutch? [] [:legacy "/home/u/.nido"])) "a machine with no registry: the legacy home")
    (is (= "/m/homes/mothership/metrology" (sut/agent-store-root cs "/m/homes/brian"))
        "the store holding them is the first clutch's, whichever clutch asks")
    (is (= "/home/u/.nido/metrology" (sut/agent-store-root [] "/home/u/.nido")))))

(deftest a-moved-store-goes-on-where-it-left-off
  (with-root [parent]
    (let [now  (System/currentTimeMillis)
          t0   (* hour (quot (- now (* 40 hour)) hour))
          left-at (+ t0 (* 30 hour) (* 20 minute))
          idle-at (+ t0 (* 9 hour) (* 25 minute))      ; a conversation nobody spoke in since
          unit "agent/claude/c1"
          here (str (fs/path parent "here")) there (str (fs/path parent "there")) whole (str (fs/path parent "whole"))
          pass (fn [root t covered]
                 (sut/append! root {:kind :fast :at t :covered covered :points (mapv #(pt % :unit/pids t 3) covered)})
                 (sut/append! root {:kind :agents :at t :covered #{unit}
                                    :points (cond-> [(pt unit :agent/output-tokens t (quot (- t t0) 1000)) (pt "agent-pass" :agent/pass t 1)]
                                              (< t idle-at) (conj (assoc (pt "agent/claude/idle" :agent/output-tokens t (quot (- t t0) 100)) :label "opus")))}))
          newest (fn [root] (into {} (for [[u ms] (sut/latest root now) [m ls] ms [l x] ls] [[u m l] (:v x)])))
          value  (fn [x] (if (contains? x :count) (:last x) (:v x)))]
      (forget!)
      (doseq [t (range t0 left-at (* 5 minute))] (pass here t #{"old" "host-slice"}) (sut/downsample! here t))
      (sut/keep-agents-unread! here {:paths #{"/f"} :failed nil})
      (forget!)
      (let [left (set (sut/left-by-a-move here))
            all  (set (keys (files here)))
            kinds (fn [fs] (frequencies (map #(first (str/split % #"/")) fs)))]
        (testing "what goes is the hour tier, the events, the unread record and what no coarser tier holds"
          (is (every? all left))
          (is (= #{"raw" "1m" "fast"} (set (keys (kinds left)))))
          (is (<= (get (kinds (remove left all)) "1m") 2) "the last hours' minutes alone")
          (is (<= (get (kinds (remove left all)) "raw") 3))
          (is (= 1 (get (kinds (remove left all)) "fast"))))
        (fs/copy-tree here whole)
        (fs/copy-tree here there)
        (doseq [f left] (fs/delete (fs/path there f)))
        (testing "the newest value of every series is there, an idle one's from the hour it was last read in"
          (is (= (newest whole) (newest there)))
          (is (contains? (newest there) ["agent/claude/idle" :agent/output-tokens "opus"])))
        (testing "a span or window over the seam reads what the whole store has of it, none lost or counted twice"
          (let [from (+ t0 (* 5 hour))]
            (is (= :1h (:tier (sut/read-span there from now))) "the finest that holds its beginning")
            (is (= :raw (:tier (sut/read-span whole from now))))
            (is (= (:series (sut/read-span whole from now {:tier :1h})) (:series (sut/read-span there from now))))
            (is (= (update-vals (:before (sut/read-span whole from now)) value) (update-vals (:before (sut/read-span there from now)) value)))
            (let [w (sut/read-window there unit :agent/output-tokens from now)]
              (is (= [:1h 25] [(:tier w) (count (:points w))]))
              (is (= (get-in (sut/read-span whole from now {:tier :1h}) [:series [unit :agent/output-tokens nil]]) (:points w))))
            (is (= :1h (:tier (sut/read-series there #{:agent/output-tokens} from now)))))
          (let [tail (+ t0 (* 30 hour))]
            (is (= :1m (:tier (sut/read-span there tail now))) "and the finer one from where it holds")
            (is (= (:series (sut/read-span whole tail now {:tier :1m})) (:series (sut/read-span there tail now))))))
        (testing "the collector goes on: the same hours and events as had the whole store moved"
          (doseq [root [whole there]]
            (forget!)
            (doseq [t (range (+ left-at (* 3 hour)) (+ left-at (* 6 hour)) (* 5 minute))]
              (pass root t #{"new"}) (sut/downsample! root t)))
          (let [of (fn [root d] (into {} (filter #(str/starts-with? (key %) d) (files root))))]
            (is (= (of whole "1h/") (of there "1h/")))
            (is (= (of whole "events/") (of there "events/"))))
          (testing "a conversation resumed after it knows what it had spent"
            (let [from (+ left-at (* 3 hour)) ks [["agent/claude/idle" :agent/output-tokens "opus"] [unit :agent/output-tokens nil]]
                  before (fn [root] (update-vals (select-keys (:before (sut/read-span root from now)) ks) value))]
              (is (= 2 (count (before there))))
              (is (= (before whole) (before there)))))
          (is (= #{"old" "host-slice"} (set (map :unit (filter #(= :vanished (:event %)) (sut/events there t0 now)))))
              "a unit that ended with the move is not read as live for ever"))))
    (testing "a store with no hour yet, or none at all, leaves nothing"
      (forget!)
      (is (= [] (sut/left-by-a-move (str (fs/path parent "none")))))
      (let [r (str (fs/path parent "young"))]
        (sut/append! r {:kind :fast :at (System/currentTimeMillis) :covered #{"a"} :points [(pt "a" :unit/pids (System/currentTimeMillis) 1)]})
        (is (= [] (sut/left-by-a-move r)))
        (dotimes [_ 3] (sut/downsample! r (+ (System/currentTimeMillis) (* 5 minute))))
        (is (fs/exists? (fs/path r "1m")))
        (is (= :raw (:tier (sut/read-window r "a" :unit/pids (- (System/currentTimeMillis) (* 5 hour)) (System/currentTimeMillis))))
            "a window from before a new store's first point is read from the finest: no other holds more")))))
