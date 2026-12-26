(ns nido.ui.domain-test
  "The Domain slice: one reading of a project's vocabulary per commit of `main`, read off the
   request path, drawn by an explorer only once there is a vocabulary to draw, and rendered from
   the value fukan's `domain` verb prints."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [nido.design.check :as design]
   [nido.design.explorer :as explorer]
   [nido.platform.jj :as jj]
   [nido.platform.project :as project]
   [nido.ui.components.domain :as domain-c]
   [nido.ui.domain :as domain]
   [nido.ui.server :as server]
   [nido.ui.views :as views]
   [hiccup2.core :as h]))

(use-fixtures :each (fn [t] (reset! @#'domain/held {}) (t) (reset! @#'domain/held {})))

(def ^:private shop
  "What fukan's `domain` verb prints for a small shop: one vocabulary drawing on another, a value
   shape spoken only through what embeds it, and words nothing speaks."
  {:vocabularies {"shop" {:draws-on ["web"] :shapes {"address" :value "customer" :entity "order" :entity}}
                  "web"  {:draws-on [] :shapes {"web.session" :entity}}}
   :coverage {"shop" {:spoken 4 :total 6 :through 1
                      :shapes {"address"  {:sort :value :spoken 1 :total 1 :through 1
                                           :attributes {"address/city" {:kind "stored" :spoken? true :takes 0 :gives 0 :views 0
                                                                        :namespaces [] :through ["customer/address"]}}}
                               "customer" {:sort :entity :spoken 2 :total 3 :through 0
                                           :attributes {"customer/id"      {:kind "stored" :spoken? true :takes 6 :gives 4 :views 1 :namespaces ["shop.billing"]}
                                                        "customer/address" {:kind "stored" :spoken? true :takes 0 :gives 4 :views 1 :namespaces ["shop.billing"]}
                                                        "customer/orders"  {:kind "many" :spoken? false :takes 0 :gives 0 :views 0 :namespaces [] :refers-to "order"}}}
                               "order"    {:sort :entity :spoken 1 :total 2 :through 0
                                           :attributes {"order/id"    {:kind "stored" :spoken? true :takes 12 :gives 8 :views 3 :namespaces ["shop.checkout"]}
                                                        "order/total" {:kind "stored" :spoken? false :takes 0 :gives 0 :views 0 :namespaces []}}}}}
              "web"  {:spoken 0 :total 1 :through 0
                      :shapes {"web.session" {:sort :entity :spoken 0 :total 1 :through 0
                                              :attributes {"web.session/id" {:kind "stored" :spoken? false :takes 0 :gives 0 :views 0 :namespaces []}}}}}}
   :domain-map {:entities ["customer" "order" "web.session"] :parts [["customer" "order"]]
                :references [["customer" "order"]]}
   :context-map [["shop.billing" "customer"]]
   :footprint [["shop.billing" "customer"] ["shop.checkout" "order"]]
   :languages [["shop.billing" "shop"] ["shop.front" "shop"] ["shop.front" "web"]]
   :translators [{:ns "shop.front" :fn "receipt" :vocabularies ["shop" "web"]}]
   :unread-claims []
   :unspoken [["shop" "customer" "customer/orders"] ["shop" "order" "order/total"] ["web" "web.session" "web.session/id"]]})

(defn- html [x] (str (h/html x)))

;; ---------------------------------------------------------------------------
;; The reading, held per commit of main

(defn- world
  "Stubs for a project whose `main` is `@commit`: jj answers it, materializing makes a fresh dir,
   fukan's reading answers `@reading` once `gate` is delivered, and an explorer records the dir it
   was started over."
  [commit reading gate started stopped]
  {#'project/get-project      (constantly {:directory "/repo"})
   #'jj/jj!                   (fn [& _] {:exit 0 :out @commit :err ""})
   #'jj/materialize-tree!     (fn [_ rev _] (str (fs/create-temp-dir {:prefix (str "d-" rev "-")})))
   #'design/design-of         (constantly nil)
   #'design/domain            (fn [_ _] @gate @reading)
   #'explorer/start!          (fn [_ dir opts] (swap! started conj [dir opts]) {:dir dir})
   #'explorer/address         (fn [_] {:status :serving :port 1})
   #'explorer/stop!           (fn [h] (swap! stopped conj (:dir h)) nil)})

(defn- settled
  "`(domain/ensure! p)` once the background reading has finished."
  [p]
  (loop [n 0]
    (let [a (domain/ensure! p)]
      (if (and (= :reading (:status a)) (< n 200)) (do (Thread/sleep 10) (recur (inc n))) a))))

(deftest the-reading-runs-off-the-request-and-draws-once-there-is-a-vocabulary
  (let [commit  (atom "c1")
        reading (atom {:status :read :readings shop})
        gate    (promise)
        started (atom [])
        stopped (atom [])]
    (with-redefs-fn (world commit reading gate started stopped)
      (fn []
        (is (= {:status :reading} (domain/ensure! "p")) "a visit answers at once while fukan reads")
        (is (empty? @started) "and nothing is drawn before there is a vocabulary")
        (deliver gate true)
        (let [a (settled "p")]
          (is (= :read (:status a)))
          (is (= shop (:readings a)))
          (is (= {:status :serving :port 1} (:drawing a))))
        (is (= 1 (count @started)))
        (is (= {:plane "domain"} (second (first @started))) "the explorer draws the domain plane")
        (settled "p")
        (is (= 1 (count @started)) "a visit with main where it was reuses the reading")
        (reset! commit "c2")
        (settled "p")
        (is (= 2 (count @started)) "main moved: a new reading of its own tree")
        (is (= [(ffirst @started)] @stopped) "and the old drawing is stopped")
        (is (not (fs/exists? (ffirst @started))) "with its tree deleted")
        (doseq [[d] @started] (fs/delete-tree d))))))

(deftest a-code-with-no-vocabulary-draws-nothing
  (let [started (atom [])]
    (with-redefs-fn (world (atom "c1") (atom {:status :unmodelled :readings {:vocabularies {}}})
                           (doto (promise) (deliver true)) started (atom []))
      (fn []
        (is (= :unmodelled (:status (settled "p"))))
        (is (empty? @started))))))

(deftest a-reading-fukan-did-not-finish-is-shown-until-asked-for-again
  (let [reading (atom {:status :undecidable :cause :timeout :error "slow"})
        calls   (atom 0)]
    (with-redefs-fn (assoc (world (atom "c1") reading (doto (promise) (deliver true)) (atom []) (atom []))
                           #'design/domain (fn [_ _] (swap! calls inc) @reading))
      (fn []
        (is (= :undecidable (:status (settled "p"))))
        (is (= :undecidable (:status (settled "p"))) "a visit shows the failure, and reads nothing again")
        (is (= 1 @calls))
        (reset! reading {:status :read :readings shop})
        (domain/ensure! "p" {:reread? true})
        (is (= :read (:status (settled "p"))) "until the person asks for it again")
        (is (= 2 @calls))
        (domain/ensure! "p" {:reread? true})
        (is (= 2 @calls) "a reading that answered is not read again on asking")))))

(deftest a-main-whose-files-could-not-be-read-is-undecidable
  (with-redefs-fn (assoc (world (atom "c1") (atom nil) (promise) (atom []) (atom []))
                         #'jj/materialize-tree!
                         (fn [& _] (throw (ex-info "src/a.clj could not be read" {:unreadable "src/a.clj"}))))
    (fn []
      (let [a (domain/ensure! "p")]
        (is (= :undecidable (:status a)))
        (is (str/includes? (:error a) "src/a.clj could not be read"))))))

(deftest a-project-without-main-says-so
  (with-redefs [project/get-project (constantly {:directory "/repo"})
                jj/jj!              (fn [& _] {:exit 1 :out "" :err "no such revision"})]
    (is (= {:status :no-main} (domain/ensure! "p")))))

;; ---------------------------------------------------------------------------
;; The drawing, forwarded

(deftest forwarding-before-anything-started-starts-nothing
  (let [resp (domain/forward "p" "api/graph" nil)]
    (is (= 502 (:status resp)))
    (is (str/includes? (:body resp) "Open the Domain page"))))

(deftest a-drawing-that-ended-is-started-again-over-the-reading-s-own-tree
  (let [address (atom {:status :serving :port 1})
        reads   (atom 0)
        started (atom [])]
    (with-redefs-fn (assoc (world (atom "c1") (atom {:status :read :readings shop}) (doto (promise) (deliver true))
                                  started (atom []))
                           #'explorer/address (fn [_] @address)
                           #'design/domain    (fn [_ _] (swap! reads inc) {:status :read :readings shop}))
      (fn []
        (settled "p")
        (is (= 1 (count @started)))
        (reset! address {:status :ended :why :idle})
        (let [resp (domain/forward "p" "api/drawing" "plane=domain")]
          (is (= 503 (:status resp)) "answered that it is starting, never an error")
          (is (= 2 (count @started)))
          (is (apply = @started) "over the same tree, on the same plane")
          (is (= 1 @reads) "nothing read again"))
        (domain/ensure! "p")
        (is (= 3 (count @started)) "a visit starts an ended one too")
        (reset! address {:status :failed :error "x"})
        (is (= 502 (:status (domain/forward "p" "" nil))) "a request leaves a failure to be read")
        (is (= 3 (count @started)))
        (domain/ensure! "p")
        (is (= 4 (count @started)) "and a visit tries it again")
        (fs/delete-tree (ffirst @started))))))

(deftest asking-to-read-again-lands-on-the-plain-page
  (let [asked (atom nil)]
    (with-redefs [domain/ensure! (fn [& args] (reset! asked args) {:status :reading})]
      (let [resp (server/handle-request {:request-method :get :uri "/domain"
                                         :query-string "scope=nido&reread=1"})]
        (is (= ["nido" {:reread? true}] @asked))
        (is (= 302 (:status resp)))
        (is (= "/domain?scope=nido" (get-in resp [:headers "Location"])))))))

(deftest the-drawing-is-reached-under-its-project
  (let [seen (atom nil)]
    (with-redefs [domain/forward (fn [& args] (reset! seen args) {:status 200 :body ""})]
      (server/handle-request {:request-method :get :uri "/domain/explorer/nido/api/graph"
                              :query-string "plane=domain"})
      (is (= ["nido" "api/graph" "plane=domain"] @seen)))
    (let [resp (server/handle-request {:request-method :get :uri "/domain/explorer/nido"
                                       :query-string "embed=1"})]
      (is (= "/domain/explorer/nido/?embed=1" (get-in resp [:headers "Location"]))))))

;; ---------------------------------------------------------------------------
;; The page

(deftest the-readings-show-each-vocabulary-and-what-the-code-speaks-of-it
  (let [out (html (domain-c/readings shop))]
    (testing "each vocabulary, what it draws on and its spoken figures"
      (is (str/includes? out "draws on web"))
      (is (str/includes? out "3 shapes · 4 of 6 attributes spoken · 1 through embedding"))
      (is (str/includes? out "1 shape · 0 of 1 attribute spoken")))
    (testing "a value shape spoken only through the attribute embedding it says so"
      (is (str/includes? out "through customer/address")))
    (testing "the unspoken words, what a shape refers to and what holds it"
      (is (str/includes? out "customer/orders"))
      (is (str/includes? out "held by customer")))
    (testing "the readings across vocabularies, only where there is something"
      (is (str/includes? out "Who speaks which vocabulary"))
      (is (str/includes? out "shop.front/receipt"))
      (is (not (str/includes? out "Unread claims")) "an empty reading is left out"))
    (testing "a vocabulary nothing speaks says so once, rather than listing every word as unspoken"
      (is (str/includes? out "speaks a word of it yet"))
      (is (str/includes? out "all of it"))
      (is (not (str/includes? out "web.session/id</span>"))))))

(def ^:private ctx {:needs-count 0 :daemon {:state :up} :scope "nido" :projects ["nido"]})

(deftest the-page-says-what-state-the-reading-is-in
  (testing "read: the readings, then the drawing framed under the project"
    (let [out (views/domain-page ctx {:status :read :readings shop :drawing {:status :serving}} "embed=1&plane=domain")]
      (is (str/includes? out "4 of 6 attributes spoken"))
      (is (re-find #"src=\"/_framed/[0-9a-f]{40}/domain/explorer/nido/\?embed=1&amp;plane=domain\"" out)
          "at an address of the frame's own")))
  (testing "read, with no design to draw on"
    (is (str/includes? (views/domain-page ctx {:status :read :readings shop} "")
                       "declares no design for fukan")))
  (testing "reading: says so, and reloads"
    (let [out (views/domain-page ctx {:status :reading} "")]
      (is (str/includes? out "fukan is reading nido"))
      (is (str/includes? out "window.location.reload()"))))
  (testing "no vocabulary, no main, and a reading fukan did not finish"
    (is (str/includes? (views/domain-page ctx {:status :unmodelled} "") "No Lexicon vocabulary is declared"))
    (is (str/includes? (views/domain-page ctx {:status :no-main} "") "no main bookmark"))
    (let [out (views/domain-page ctx {:status :undecidable :error "timed out"} "")]
      (is (str/includes? out "vocabulary: timed out"))
      (is (str/includes? out "href=\"/domain?scope=nido&amp;reread=1\"") "with a way to read it again"))))
