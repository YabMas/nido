(ns nido.libraries.murmur.vocab-test
  "Definition-time refusals (fold-retraction-declared, fold-output-by-touched-keys,
   broadcast-reads-need-a-tier, the :support
   seam, anonymous functions) and definition hashes (definitions-hashed-from-declarations)."
  (:require [clojure.test :refer [deftest is testing]]
            [nido.libraries.murmur.fns :as fns]
            [nido.libraries.murmur.vocab :as vocab]))

(defn- refusal [decl] (select-keys (vocab/vocabulary decl) [:refused :rel]))

(defn- hashes [decl] (:hashes (:ok (vocab/vocabulary decl))))

(def base (:base fns/decl))

(deftest the-test-vocabulary-checks
  (let [{:keys [ok]} (vocab/vocabulary fns/decl)]
    (is ok)
    (is (= (set (keys (:relations ok))) (set (keys (:hashes ok)))) "every relation has a hash")
    (is (< (get-in ok [:heights :closed]) (get-in ok [:heights :standing]) (get-in ok [:heights :summary])))))

(deftest a-fold-over-a-retractable-input-without-retract-is-refused
  (testing "a fold over a base relation that can retract"
    (is (= {:refused :fold-needs-retract :rel :asks}
           (refusal {:base base
                     :derived {:asks {:group [:s] :key [:s :id] :reads {:a {:rel :ask}}
                                      :fold {:init {} :add `fns/asks-add :extract `fns/asks-extract}}}}))))
  (testing "whether or not it declares :needs-rows"
    (is (= {:refused :fold-needs-retract :rel :top}
           (refusal {:base base
                     :derived {:top {:group [:s] :key [:s] :reads {:a {:rel :ask}}
                                     :fold {:add `fns/max-of :extract `fns/max-extract
                                            :needs-rows true :order `fns/ask-v}}}}))))
  (testing "a fold over a derived relation that can retract: a select over one that can"
    (is (= {:refused :fold-needs-retract :rel :n}
           (refusal {:base base
                     :derived {:c {:select {:from :ask :where `fns/live?}}
                               :n {:group [:s] :key [:s] :reads {:c {:rel :c}}
                                   :fold {:init {:count 0} :add `fns/count-add :extract `fns/count-extract}}}}))))
  (testing "a fold over an append-only base relation needs none"
    (is (:ok (vocab/vocabulary {:base base
                                :derived {:n (get-in fns/decl [:derived :entry-count])}})))))

(deftest a-fold-keyed-wider-than-its-group-without-touches-is-refused
  (let [asks (get-in fns/decl [:derived :open-asks])]
    (testing "a fold whose key is wider than its group names the output keys a row touches"
      (is (= {:refused :fold-needs-touches :rel :asks}
             (refusal {:base base :derived {:asks (update asks :fold dissoc :touches)}}))))
    (testing "with :touches it is accepted"
      (is (:ok (vocab/vocabulary {:base base :derived {:asks asks}}))))
    (testing "a fold keyed by its group alone needs none"
      (is (nil? (get-in fns/decl [:derived :max-ask :fold :touches])))
      (is (:ok (vocab/vocabulary {:base base :derived {:max-ask (get-in fns/decl [:derived :max-ask])}}))))))

(deftest a-declaration-its-canonical-form-does-not-keep-is-refused
  (testing "a declaration hashed by a form that reads back as another would share its hash"
    (is (= {:refused :unrepresentable :rel :m}
           (refusal {:base {:m {:key [:k] :attrs {:k :string (keyword "a b") :int}}}})))))

(deftest a-group-function-over-an-unbounded-slice-is-refused
  (is (= {:refused :unbounded-slice :rel :f}
         (refusal {:base base
                   :derived {:f {:group [:s] :key [:s] :fn `fns/standing :reads {:unit {:rel :ask}}}}})))
  (testing "a slice derived by a fold needs no bound"
    (is (:ok (vocab/vocabulary {:base base
                                :derived {:open-asks (get-in fns/decl [:derived :open-asks])
                                          :f {:group [:s] :key [:s] :fn `fns/standing
                                              :reads {:asks {:rel :open-asks}}}}})))))

(deftest a-broadcast-read-needs-a-tier
  (let [standing (get-in fns/decl [:derived :standing])
        with (fn [s & more] {:base base
                             :derived (merge (select-keys (:derived fns/decl) [:open-asks :closed])
                                             {:standing s} (apply hash-map more))})]
    (is (= {:refused :broadcast-needs-tier :rel :standing} (refusal (with (dissoc standing :tier))))
        "no tier")
    (is (= {:refused :broadcast-needs-tier :rel :standing}
           (refusal (with (assoc standing :tier :by-project)
                          :by-project (get-in fns/decl [:derived :by-project]))))
        "a tier over another group key")
    (is (= {:refused :broadcast-needs-tier :rel :standing}
           (refusal (with (assoc standing :tier :loud)
                          :loud (assoc standing :key [:s] :tier :closed)))))
    (is (= {:refused :broadcast-needs-tier :rel :standing}
           (refusal (with (assoc standing :tier :unit))))
        "a base relation is no tier")
    (is (:ok (vocab/vocabulary (with standing))))))

(deftest an-attribute-vector-naming-an-attribute-twice-is-refused
  (testing "a base :key, which would keep a row under a key its own attributes do not rebuild"
    (is (= {:refused :shape :rel :m}
           (refusal {:base {:m {:key [:id :id] :attrs {:id :int}}}}))))
  (testing "a user's read, which would route a row by one :by partner while its slice demands both"
    (is (= {:refused :shape :rel :g}
           (refusal {:base base
                     :derived {:g {:group [:s] :key [:s] :reads {:a {:rel :ask :by [:s :id] :on [:s :s]}}
                                   :fold {:init {} :add `fns/asks-add :retract `fns/asks-retract
                                          :extract `fns/count-extract}}}}))))
  (testing "an operator's: a join :on two pairs sharing a left attribute, and a group-by's :by"
    (is (= {:refused :shape :rel :j}
           (refusal {:base base
                     :derived {:j {:join {:left :ask :right :unit :on [[:s :s] [:s :project]]
                                          :bounded {:left 1 :right 1}}
                                   :key [:s :id]}}})))
    (is (= {:refused :shape :rel :c}
           (refusal {:base base :derived {:c {:group-by {:from :unit :by [:project :project] :agg {:n :count}}}}})))))

(deftest other-definition-time-refusals
  (is (= {:refused :shape :rel :f}
         (refusal {:base base :derived {:f {:group [:s] :key [:s] :fn `fns/summary
                                            :reads {:murmur/tier {:rel :unit :bounded 1}}}}}))
      "a read may not take the name explain gives a tier")
  (is (= {:refused :anonymous-fn :rel :f}
         (refusal {:base base :derived {:f {:group [:s] :key [:s] :fn (fn [_ _] []) :reads {:u {:rel :unit :bounded 1}}}}})))
  (is (= {:refused :unresolved-fn :rel :f}
         (refusal {:base base :derived {:f {:group [:s] :key [:s] :fn 'nope/nothing :reads {:u {:rel :unit :bounded 1}}}}})))
  (is (= {:refused :support-unbuilt :rel :f}
         (refusal {:base base :derived {:f {:group [:s] :key [:s] :fn `fns/summary :support true
                                            :reads {:u {:rel :unit :bounded 1}}}}}))
      "per-tuple support is the seam v0.1 refuses")
  (is (= {:refused :support-unbuilt :rel :unit}
         (refusal {:base (assoc-in base [:unit :support] true)}))
      "a base declaration carrying :support is refused as a derived one is")
  (is (= {:refused :unknown-relation :rel :f}
         (refusal {:base base :derived {:f {:group [:s] :key [:s] :fn `fns/summary :reads {:u {:rel :nope :bounded 1}}}}})))
  (is (= :cycle
         (:refused (vocab/vocabulary {:base base
                                      :derived {:x {:group [:s] :key [:s] :fn `fns/summary :reads {:y {:rel :y :bounded 1}}}
                                                :y {:group [:s] :key [:s] :fn `fns/summary :reads {:x {:rel :x :bounded 1}}}}}))))
  (is (= {:refused :key-covers-group :rel :f}
         (refusal {:base base :derived {:f {:group [:s] :key [:id] :fn `fns/summary :reads {:u {:rel :unit :bounded 1}}}}}))))

(deftest operators-are-refused-and-composed-like-any-derivation
  (testing ":support is refused on an operator as on a group function"
    (is (= {:refused :support-unbuilt :rel :c}
           (refusal {:base base :derived {:c {:select {:from :unit :where `fns/closed?} :support true}}}))))
  (testing "an operator reads another operator by the key that one infers"
    (is (:ok (vocab/vocabulary
              {:base base
               :derived {:closed {:select {:from :unit :where `fns/closed?}}
                         :closed-live {:select {:from :closed :where `fns/live?}}
                         :closed-main {:join {:left :closed :right :main :on [[:project :project]] :bounded {:left 64}}
                                       :key [:project :s]}
                         :by-project {:group-by {:from :unit :by [:project] :agg {:units :count}}}
                         :projects {:select {:from :by-project :where `fns/live?}}}}))))
  (testing "a union whose input is not keyed by its key is an unbounded slice"
    (is (= {:refused :unbounded-slice :rel :u}
           (refusal {:base base :derived {:u {:union [:unit :ask] :key [:s]}}}))))
  (testing "a group-by aggregate may not take the name of a :by attribute"
    (is (= {:refused :shape :rel :g}
           (refusal {:base base :derived {:g {:group-by {:from :unit :by [:project] :agg {:project :count}}}}}))))
  (testing "an anti-join slices each side as a join does: by its key, or by a declared bound"
    (is (= {:refused :unbounded-slice :rel :a}
           (refusal {:base base :derived {:a {:anti-join {:left :unit :right :main :on [[:project :project]]}}}})))
    (is (= {:refused :unknown-relation :rel :a}
           (refusal {:base base :derived {:a {:anti-join {:left :unit :right :nowhere :on [[:project :project]]}}}}))))
  (testing "an anti-join keyed by its left's key must group by attributes that key holds"
    (is (= {:refused :key-covers-group :rel :a}
           (refusal {:base base :derived {:a {:anti-join {:left :unit :right :main :on [[:project :project]]
                                                          :bounded {:left 8}}}}}))))
  (testing "a join's or an anti-join's side is named, declared, and declares the attributes :on reads"
    (let [aj (fn [spec] (refusal {:base base :derived {:a {:anti-join (merge {:left :unit :right :main
                                                                                 :on [[:project :project]]
                                                                                 :bounded {:left 64}}
                                                                                spec)
                                                             :key [:project :s]}}}))]
      (is (= {:refused :unknown-relation :rel :a} (aj {:right :mian})) "a misspelt :right")
      (is (= {:refused :shape :rel :a} (aj {:left nil})) "a missing :left")
      (is (= {:refused :shape :rel :a}
             (refusal {:base base :derived {:a {:anti-join {:right :main :on [[:project :project]]
                                                            :bounded {:left 64}}
                                                :key [:project :s]}}}))
          "a :left absent from the declaration")
      (is (= {:refused :shape :rel :a} (aj {:left "unit"})) "a side not named by a keyword")
      (is (= {:refused :on-attr-undeclared :rel :a} (aj {:on [[:projekt :project]]}))
          "an :on attribute the left side does not declare")
      (is (= {:refused :on-attr-undeclared :rel :a} (aj {:on [[:project :projekt]]}))
          "an :on attribute the right side does not declare"))
    (testing "an :on attribute a derived side's rows cannot hold, its attributes followed to a base"
      (let [d (fn [spec] (refusal {:base base
                                   :derived {:closed {:select {:from :unit :where `fns/closed?}}
                                             :by-project {:group-by {:from :unit :by [:project] :agg {:units :count}}}
                                             :a {:anti-join (merge {:left :closed :right :by-project
                                                                    :on [[:project :project]] :bounded {:left 64}}
                                                                   spec)
                                                 :key [:project :s]}}}))]
        (is (= {:refused :on-attr-undeclared :rel :a} (d {:on [[:projekt :project]]}))
            "off a :select side, whose rows are its input's")
        (is (= {:refused :on-attr-undeclared :rel :a} (d {:on [[:project :units-n]]}))
            "off a :group-by side, whose rows hold its :by and its aggregates")
        (is (= {} (d {:on [[:project :units]] :bounded {:left 64 :right 4}})) "a :group-by's aggregate is one its rows hold"))
      (is (:ok (vocab/vocabulary
                {:base base
                 :derived {:a {:anti-join {:left :unit :right :open-asks :on [[:s :nothing-declared]]
                                           :bounded {:left 64 :right 64}}}
                           :open-asks (get-in fns/decl [:derived :open-asks])}}))
          "a fold side's rows are whatever it extracts, so what :on reads off it goes unchecked")))
  (testing "a declared :key is one the sides' rows hold, and an anti-join's holds the left's key"
    (let [aj (fn [k] (refusal {:base base :derived {:a {:anti-join {:left :unit :right :main
                                                                    :on [[:project :project]]
                                                                    :bounded {:left 64}}
                                                        :key k}}}))]
      (is (= {:refused :key-covers-left-key :rel :a} (aj [:project :nope]))
          "a key missing the left's key would place two left rows at one output key")
      (is (= {:refused :key-attr-undeclared :rel :a} (aj [:project :s :nope]))
          "a key attribute the left's rows do not hold would key rows by nil")
      (is (= {:refused :key-attr-undeclared :rel :a}
             (refusal {:base base
                       :derived {:closed {:select {:from :unit :where `fns/closed?}}
                                 :a {:anti-join {:left :closed :right :main :on [[:project :project]]
                                                 :bounded {:left 64}}
                                     :key [:project :s :nope]}}}))
          "followed through a derived left side too"))
    (is (= {:refused :key-attr-undeclared :rel :j}
           (refusal {:base base :derived {:j {:join {:left :unit :right :main :on [[:project :project]]
                                                     :bounded {:left 64}}
                                              :key [:project :nope]}}}))
        "a join's key attribute neither side declares")
    (is (= {:refused :unknown-relation :rel :j}
           (refusal {:base base :derived {:j {:join {:left :unit :right :mian :on [[:project :project]]
                                                     :bounded {:left 64}}
                                              :key [:project :s]}}}))
        "a join's misspelt :right")
    (is (= {:refused :shape :rel :j}
           (refusal {:base base :derived {:j {:join {:right :main :on [[:project :project]] :bounded {:left 64}}
                                              :key [:project :s]}}}))
        "a join's missing :left")))

(deftest every-declared-difference-moves-the-hash
  (let [h0 (hashes fns/decl)
        moved? (fn [path f rel] (not= (get h0 rel) (get (hashes (update-in fns/decl path f)) rel)))]
    (is (= h0 (hashes fns/decl)) "the same declaration hashes the same")
    (testing "a base relation's key, attribute types and append-only marker"
      (is (moved? [:base :ask :attrs :v] (constantly :number) :ask))
      (is (moved? [:base :entry :append-only] (constantly false) :entry))
      (is (moved? [:base :unit :attrs :project] (constantly :keyword) :standing) "and every hash reading it"))
    (testing "a function symbol, :version, a read's :broadcast, the tier, the group key, a bound"
      (is (moved? [:derived :summary :fn] (constantly `fns/standing) :summary))
      (is (moved? [:derived :standing :version] inc :standing))
      (is (moved? [:derived :standing :version] inc :summary) "downstream too")
      (is (moved? [:derived :standing :reads :unit] #(assoc % :broadcast true) :standing))
      (is (moved? [:derived :standing :tier] (constantly :live) :standing))
      (is (moved? [:derived :standing :reads :unit :bounded] inc :standing))
      (is (moved? [:derived :by-project :group-by :agg] #(assoc % :n :count) :by-project)))
    (testing "and nothing else"
      (is (not (moved? [:derived :standing :version] inc :open-asks)))
      (is (not (moved? [:derived :summary :fn] (constantly `fns/standing) :standing))))))

(deftest a-path-is-kept-as-written-and-resolved-by-the-reader
  (let [decl {:path-resolver `fns/under-home
              :base {:spec {:key [:id] :attrs {:id :int :cwd :path :logs [:vector :path]
                                               :pid [:maybe :path] :name :string}}}
              :derived {:cwds {:select {:from :spec :where `fns/live?} :paths [:cwd]}}}
        v (:ok (vocab/vocabulary decl))
        row {:id 1 :cwd "work/a" :logs ["logs/x" "/var/log/y"] :pid nil :name "work/b"}]
    (testing "a base relation's :path attributes, wrapped or not, and a derived relation's :paths"
      (is (= #{:cwd :logs :pid} (vocab/path-attrs v :spec)))
      (is (= #{:cwd} (vocab/path-attrs v :cwds))))
    (testing "every path resolved under the reader's context; any other string left alone"
      (is (= {:id 1 :cwd "/h/work/a" :logs ["/h/logs/x" "/var/log/y"] :pid nil :name "work/b"}
             (vocab/resolve-paths v :spec row {:home "/h"}))))
    (testing "a vocabulary with no resolver reads every path as the log keeps it"
      (is (= row (vocab/resolve-paths (:ok (vocab/vocabulary (dissoc decl :path-resolver))) :spec row {:home "/h"}))))
    (testing "a resolver is a named function, and :paths a vector of attributes"
      (is (= :unresolved-fn (:refused (vocab/vocabulary (assoc decl :path-resolver 'nope/missing)))))
      (is (= {:refused :shape :rel :cwds}
             (select-keys (vocab/vocabulary (assoc-in decl [:derived :cwds :paths] :cwd)) [:refused :rel]))))
    (testing "a derived relation's row is resolved at the attributes its :paths names"
      (is (= {:id 1 :cwd "/h/work/a" :name "work/b"}
             (vocab/resolve-paths v :cwds {:id 1 :cwd "work/a" :name "work/b"} {:home "/h"}))))
    (testing "a set of paths is resolved as a set"
      (let [v2 (:ok (vocab/vocabulary (assoc-in decl [:base :spec :attrs :logs] [:set :path])))]
        (is (= #{"/h/a" "/b"} (:logs (vocab/resolve-paths v2 :spec {:id 1 :logs #{"a" "/b"}} {:home "/h"}))))))
    (testing "a path is never a key attribute, nor held more than one collection deep"
      (is (= {:refused :path-key :rel :spec}
             (select-keys (vocab/vocabulary (assoc-in decl [:base :spec :key] [:cwd])) [:refused :rel])))
      (is (= {:refused :path-depth :rel :spec}
             (select-keys (vocab/vocabulary (assoc-in decl [:base :spec :attrs :logs] [:vector [:vector :path]]))
                          [:refused :rel]))))
    (testing "a :path type, the resolver and :paths are each part of the definition they are declared in"
      (let [moved (fn [d] (let [h (hashes d)] (is h) (set (filter #(not= (get h %) (get-in v [:hashes %])) (keys h)))))]
        (is (= #{:spec :cwds} (moved (assoc-in decl [:base :spec :attrs :cwd] :string))) "and every hash reading it")
        (is (= #{:spec :cwds} (moved (dissoc decl :path-resolver))))
        (is (= #{:cwds} (moved (update-in decl [:derived :cwds] dissoc :paths))))
        (is (= (hashes {:base base}) (hashes {:base base :path-resolver `fns/under-home}))
            "a resolver is no part of a base relation holding no path")))))

(deftest a-union-of-append-only-relations-is-append-only
  (let [decl {:base {:a {:key [:s :n] :attrs {:s :string :n :int} :append-only true}
                     :b {:key [:s :n] :attrs {:s :string :n :int} :append-only true}
                     :c {:key [:s :n] :attrs {:s :string :n :int}}}
              :derived {:ab {:union [:a :b] :key [:s :n]}
                        :ac {:union [:a :c] :key [:s :n]}}}
        fold {:group [:s] :key [:s] :fold {:init 0 :add `clojure.core/+ :extract `clojure.core/vector}}]
    (is (:ok (vocab/vocabulary (assoc-in decl [:derived :f] (assoc fold :reads {:x {:rel :ab}})))))
    (is (= :fold-needs-retract
           (:refused (vocab/vocabulary (assoc-in decl [:derived :f] (assoc fold :reads {:x {:rel :ac}}))))))))

(defn odd-n? [row] (odd? (:n row)))

(deftest a-select-over-an-append-only-relation-is-append-only
  (let [decl {:base {:a {:key [:s :n] :attrs {:s :string :n :int} :append-only true}
                     :c {:key [:s :n] :attrs {:s :string :n :int}}}
              :derived {:a-odd {:select {:from :a :where `odd-n?}}
                        :c-odd {:select {:from :c :where `odd-n?}}
                        :u {:union [:a-odd :a] :key [:s :n]}}}
        fold {:group [:s] :key [:s] :fold {:init 0 :add `clojure.core/+ :extract `clojure.core/vector}}
        ordered (assoc fold :fold {:init 0 :add `clojure.core/+ :extract `clojure.core/vector :order `clojure.core/vals})]
    (testing "a fold over it needs no :retract"
      (is (:ok (vocab/vocabulary (assoc-in decl [:derived :f] (assoc fold :reads {:x {:rel :a-odd}}))))))
    (testing "an ordered fold keeping no rows may read it, and a union of it"
      (is (:ok (vocab/vocabulary (assoc-in decl [:derived :f] (assoc ordered :reads {:x {:rel :a-odd}})))))
      (is (:ok (vocab/vocabulary (assoc-in decl [:derived :f] (assoc ordered :reads {:x {:rel :u}}))))))
    (testing "a select over a relation that can retract can retract"
      (is (= :fold-needs-retract
             (:refused (vocab/vocabulary (assoc-in decl [:derived :f] (assoc fold :reads {:x {:rel :c-odd}}))))))
      (is (= :ordered-fold-needs-append-only
             (:refused (vocab/vocabulary (assoc-in decl [:derived :f]
                                                   (assoc ordered :reads {:x {:rel :c-odd}}
                                                          :fold (assoc (:fold ordered) :retract `clojure.core/-))))))))))

(defn- coded [code]
  {:base {:unit (get base :unit)}
   :code code
   :derived {:closed {:select {:from :unit :where `fns/closed?}}
             :maps {:select {:from :unit :where `clojure.core/map?}}
             :by-project {:group-by {:from :maps :by [:project] :agg {:units :count}}}}})

(deftest a-code-key-moves-the-relations-naming-its-namespace-and-everything-downstream
  (let [h1 (hashes (coded {'nido.libraries.murmur.fns "f1" 'clojure.core "c1"}))
        h2 (hashes (coded {'nido.libraries.murmur.fns "f1" 'clojure.core "c2"}))]
    (is (and h1 h2))
    (is (= (select-keys h1 [:unit :closed]) (select-keys h2 [:unit :closed])))
    (is (not= (:maps h1) (:maps h2)))
    (is (not= (:by-project h1) (:by-project h2)) "downstream of a moved relation moves")
    (testing "without :code only the symbol is hashed"
      (is (= (hashes (dissoc (coded nil) :code)) (hashes (dissoc (coded {'clojure.core "x"}) :code)))))))

(deftest a-version-is-hashed-beside-the-code
  (let [d (fn [fkey version]
            (assoc-in (coded {'nido.libraries.murmur.fns fkey 'clojure.core "c1"})
                      [:derived :count] (cond-> {:group [:s] :key [:s] :fn `fns/standing :reads {:u {:rel :unit :bounded 1}}}
                                          version (assoc :version version))))]
    (is (not= (:count (hashes (d "f1" nil))) (:count (hashes (d "f2" nil)))) "without one, its code moves it")
    (is (not= (:count (hashes (d "f1" 3))) (:count (hashes (d "f2" 3)))) "with one, a changed body still moves it")
    (is (not= (:count (hashes (d "f1" 3))) (:count (hashes (d "f1" 4)))) "and so does the version")))

(deftest a-function-whose-namespace-has-no-code-key-is-refused
  (testing "a select's predicate"
    (is (= {:refused :code-unkeyed :rel :maps} (refusal (coded {'nido.libraries.murmur.fns "f1"})))))
  (let [only-core {'clojure.core "c1"}]
    (testing "a reading's group function"
      (is (= {:refused :code-unkeyed :rel :count}
             (refusal {:base {:unit (get base :unit)} :code only-core
                       :derived {:count {:group [:s] :key [:s] :fn `fns/standing :reads {:u {:rel :unit :bounded 1}}}}}))))
    (testing "a fold's functions"
      (is (= {:refused :code-unkeyed :rel :entry-count}
             (refusal {:base {:entry (get base :entry)} :code only-core
                       :derived {:entry-count (get-in fns/decl [:derived :entry-count])}}))))))

(deftest a-symbol-a-declaration-holds-as-data-needs-no-code-key
  (let [fold (fn [f] {:base {:entry (get base :entry)} :code {'nido.libraries.murmur.fns "f1"}
                      :derived {:entry-count (update (get-in fns/decl [:derived :entry-count]) :fold f)}})
        plain (hashes (fold identity))
        tagged (hashes (fold #(assoc-in % [:init 'data/tag] 0)))]
    (is plain)
    (is tagged "a qualified symbol in a fold's :init names no function")
    (is (not= (:entry-count plain) (:entry-count tagged)) "and is hashed with the declaration"))
  (testing "every function a fold names still needs one"
    (doseq [k [:add :retract :touches :extract :order]]
      (is (= {:refused :code-unkeyed :rel :f}
             (refusal {:base {:ask (get base :ask)} :code {'nido.libraries.murmur.fns "f1"}
                       :derived {:f {:group [:s] :key [:s] :reads {:a {:rel :ask}}
                                     :fold (assoc {:init {} :add `fns/asks-add :retract `fns/asks-add
                                                   :extract `fns/asks-extract :needs-rows true :order `fns/ask-v}
                                                  k `clojure.core/vector)}}}))
          k))))

(deftest a-residency-s-code-is-in-what-a-store-cut-is-compared-by
  (let [v (fn [ckey] (:ok (vocab/vocabulary {:base {:entry (get base :entry)}
                                             :code {'nido.libraries.murmur.fns "f1" 'clojure.core ckey}
                                             :admission {:attr :s :admits `fns/live?}
                                             :residency {:ends `clojure.core/identity :clock `clojure.core/identity}
                                             :derived {:entry-count (get-in fns/decl [:derived :entry-count])}})))
        a (v "c1") b (v "c2")]
    (is (and a b))
    (is (= (:hashes a) (:hashes b)) "no relation names the residency's functions")
    (is (not= (get-in a [:residency :declared]) (get-in b [:residency :declared])))))

(deftest a-path-resolver-that-is-no-qualified-symbol-is-refused-under-code-too
  (doseq [r [(fn [_ p] p) 'unqualified]]
    (is (= :unresolved-fn
           (:refused (vocab/vocabulary {:base {:files {:key [:s] :attrs {:s :string :p :path}}}
                                        :path-resolver r
                                        :code {'nido.libraries.murmur.fns "f1"}})))
        (pr-str r))))
