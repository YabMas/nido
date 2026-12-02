(ns nido.notion.client-test
  (:require
   [cheshire.core]
   [clojure.test :refer [deftest is]]
   [nido.notion.client :as notion]
   [nido.platform.secrets :as secrets]))

(defn- stub-sh [result]
  (fn [_args] result))

(deftest keychain-token-returns-trimmed-secret-on-success
  (with-redefs [secrets/keychain? (constantly true)
                secrets/sh! (stub-sh {:exit 0 :out "secret_token\n" :err ""})]
    (is (= "secret_token" (notion/keychain-token)))))

(deftest keychain-token-returns-nil-on-non-zero-exit
  (with-redefs [secrets/keychain? (constantly true)
                secrets/sh! (stub-sh {:exit 44 :out "" :err "not found"})]
    (is (nil? (notion/keychain-token)))))

(deftest keychain-set-shells-security-add-with--U-and--w
  (let [calls (atom [])]
    (with-redefs [secrets/keychain? (constantly true)
                secrets/sh! (fn [args] (swap! calls conj args)
                                        {:exit 0 :out "" :err ""})]
      (notion/keychain-set! "my-token")
      (let [[args] @calls]
        (is (= "security"             (nth args 0)))
        (is (= "add-generic-password" (nth args 1)))
        (is (some #{"-U"} args))
        (is (some #{"-w"} args))
        ;; -s names the nido-notion item of the clutch the test runs as
        (is (some (fn [[a b]] (and (= a "-s") (= b (#'secrets/item-name "nido-notion"))))
                  (partition 2 1 args)))))))

(deftest data-source-query-posts-filter-body
  (let [captured (atom nil)]
    (with-redefs [notion/http-request
                  (fn [_method url opts]
                    (reset! captured {:url url :body (:body opts)})
                    {:status 200 :body "{\"results\":[],\"has_more\":false}"})]
      (notion/data-source-query "ds-1" "token-x"
                                {:filter {:property "Status"
                                          :status {:equals "Needs verification"}}})
      (let [{:keys [url body]} @captured
            decoded (cheshire.core/parse-string body true)]
        (is (re-find #"/v1/data_sources/ds-1/query" url))
        (is (= {:property "Status" :status {:equals "Needs verification"}}
               (:filter decoded)))))))

(deftest data-source-query-no-filter-still-works
  (let [captured (atom nil)]
    (with-redefs [notion/http-request
                  (fn [_method url opts]
                    (reset! captured {:url url :body (:body opts)})
                    {:status 200 :body "{\"results\":[],\"has_more\":false}"})]
      (notion/data-source-query "ds-1" "token-x" {})
      (let [decoded (cheshire.core/parse-string (:body @captured) true)]
        (is (nil? (:filter decoded))
            "no :filter in opts means no filter key in the request body")
        (is (= 100 (:page_size decoded))
            "default page-size is 100")))))

(deftest resolve-data-source-id-extracts-from-database-fetch
  (notion/clear-data-source-cache!)
  (with-redefs [notion/http-request
                (fn [_method url _opts]
                  (cond
                    (re-find #"/v1/databases/db-1" url)
                    {:status 200
                     :body (cheshire.core/generate-string
                             {:id "db-1"
                              :data_sources [{:id "ds-from-db-1" :name "main"}]})}
                    :else {:status 404 :body ""}))]
    (is (= "ds-from-db-1" (notion/resolve-data-source-id "db-1" "token-x")))))

(deftest resolve-data-source-id-caches
  (let [calls (atom 0)]
    (notion/clear-data-source-cache!)
    (with-redefs [notion/http-request
                  (fn [_method _url _opts]
                    (swap! calls inc)
                    {:status 200
                     :body (cheshire.core/generate-string
                             {:id "db-cached" :data_sources [{:id "ds-cached"}]})})]
      (notion/resolve-data-source-id "db-cached" "token-x")
      (notion/resolve-data-source-id "db-cached" "token-x")
      (is (= 1 @calls) "second call should hit the cache, not the API"))))

(def ^:private fixture
  (cheshire.core/parse-string (slurp "test/fixtures/notion/query-response.json") true))

(deftest normalise-page-extracts-required-top-level-fields
  (let [[page] (:results fixture)
        ev    (notion/normalise-page page)]
    (is (= :notion-view (:source ev)))
    (is (= "page-abc-123" (:page-id ev)))
    (is (= "https://notion.so/Login-loops-page-abc-123" (:url ev)))
    (is (= "Login redirect loops on Safari" (:title ev)))
    (is (= "2026-05-15T13:00:00.000Z" (:created-time ev)))
    (is (= "2026-05-15T13:30:00.000Z" (:edited-time ev)))))

(deftest normalise-page-promotes-properties-to-top-level
  (let [[page] (:results fixture)
        ev    (notion/normalise-page page)]
    (is (= "Untriaged" (:status ev)))
    (is (= "P0"        (:priority ev)))
    (is (= "alice"     (:owner ev)))
    (is (= "ABC-123"   (:ticket-id ev)))
    (is (= ["auth" "browser"] (:tags ev)))))

(deftest normalise-page-keeps-properties-map
  (let [[page] (:results fixture)
        ev    (notion/normalise-page page)]
    (is (= "Untriaged" (get-in ev [:properties :status])))
    (is (= "ABC-123"   (get-in ev [:properties :ticket-id])))))

(deftest normalise-page-handles-empty-title
  (let [page {:id "p" :url "u" :created_time "t" :last_edited_time "t"
              :properties {:Name {:type "title" :title []}}}]
    (is (= "" (:title (notion/normalise-page page))))))

(deftest normalise-page-handles-unknown-property-type
  (let [page {:id "p" :url "u" :created_time "t" :last_edited_time "t"
              :properties {:Weird {:type "files" :files [{:name "x"}]}}}]
    ;; Unknown types render as the raw property map so debugging is possible.
    (is (some? (get-in (notion/normalise-page page) [:properties :weird])))))

(deftest retrieve-block-children-returns-results-and-cursor
  (let [captured (atom nil)]
    (with-redefs [notion/http-request
                  (fn [method url opts]
                    (reset! captured {:method method :url url :opts opts})
                    {:status 200
                     :body (cheshire.core/generate-string
                             {:results [{:id "b1" :type "paragraph"}]
                              :has_more true
                              :next_cursor "cur-2"})})]
      (let [r (notion/retrieve-block-children "page-1" "tok" {})]
        (is (= 200 (:status r)))
        (is (= [{:id "b1" :type "paragraph"}] (:results r)))
        (is (true? (:has_more r)))
        (is (= "cur-2" (:next_cursor r)))
        (is (re-find #"/v1/blocks/page-1/children" (:url @captured)))))))

(deftest retrieve-block-children-passes-cursor
  (let [captured (atom nil)]
    (with-redefs [notion/http-request
                  (fn [_method url _opts]
                    (reset! captured url)
                    {:status 200
                     :body (cheshire.core/generate-string
                             {:results [] :has_more false})})]
      (notion/retrieve-block-children "page-1" "tok" {:start-cursor "cur-X"})
      (is (re-find #"start_cursor=cur-X" @captured)))))

(deftest retrieve-block-children-handles-auth
  (with-redefs [notion/http-request (fn [_ _ _] {:status 401 :body ""})]
    (is (= :auth (-> (notion/retrieve-block-children "p" "t" {}) :error)))))

(deftest walk-blocks-paginates-and-recurses-children
  ;; page-1 has [b1 (no children), b2 (has children=true)]; b2 has [b3].
  ;; Two pages of /blocks/page-1/children, then b2's children.
  (let [responses (atom {"page-1?"        [{:status 200
                                            :body (cheshire.core/generate-string
                                                    {:results [{:id "b1" :type "paragraph" :has_children false}]
                                                     :has_more true
                                                     :next_cursor "p1-cur"})}
                                           {:status 200
                                            :body (cheshire.core/generate-string
                                                    {:results [{:id "b2" :type "toggle" :has_children true}]
                                                     :has_more false})}]
                         "b2?"             [{:status 200
                                            :body (cheshire.core/generate-string
                                                    {:results [{:id "b3" :type "paragraph" :has_children false}]
                                                     :has_more false})}]})
        next!     (fn [k]
                    (let [[h & t] (get @responses k)]
                      (swap! responses assoc k (vec t))
                      h))]
    (with-redefs [notion/http-request
                  (fn [_method url _opts]
                    (cond
                      (re-find #"/v1/blocks/page-1/children" url) (next! "page-1?")
                      (re-find #"/v1/blocks/b2/children"     url) (next! "b2?")))]
      (let [ids (->> (notion/walk-blocks "page-1" "tok" {})
                     (map (comp :id :block)))]
        (is (= ["b1" "b2" "b3"] ids))))))

(deftest walk-blocks-respects-max-total
  ;; Two paginated responses of 50 + 100 blocks; max-total=30 caps result at 30.
  (let [responses (atom
                    [{:status 200
                      :body (cheshire.core/generate-string
                              {:results (vec (for [i (range 50)]
                                               {:id (str "b" i)
                                                :type "paragraph"
                                                :has_children false}))
                               :has_more true
                               :next_cursor "more"})}
                     {:status 200
                      :body (cheshire.core/generate-string
                              {:results (vec (for [i (range 100 200)]
                                               {:id (str "b" i)
                                                :type "paragraph"
                                                :has_children false}))
                               :has_more false})}])
        ix        (atom 0)]
    (with-redefs [notion/http-request
                  (fn [_ _ _]
                    (let [r (nth @responses @ix)]
                      (swap! ix inc)
                      r))]
      (let [walked (notion/walk-blocks "p" "t" {:max-total 30})]
        (is (= 30 (count walked)))))))

(deftest walk-blocks-assigns-depths-with-children-incremented
  ;; Same shape as walk-blocks-paginates-and-recurses-children, but verifying :depth.
  (let [responses (atom {"page-1?" [{:status 200
                                     :body (cheshire.core/generate-string
                                             {:results [{:id "b1" :type "paragraph" :has_children false}
                                                        {:id "b2" :type "toggle"    :has_children true}]
                                              :has_more false})}]
                         "b2?"     [{:status 200
                                     :body (cheshire.core/generate-string
                                             {:results [{:id "b3" :type "paragraph" :has_children false}]
                                              :has_more false})}]})
        next!     (fn [k]
                    (let [[h & t] (get @responses k)]
                      (swap! responses assoc k (vec t))
                      h))]
    (with-redefs [notion/http-request
                  (fn [_method url _opts]
                    (cond
                      (re-find #"/v1/blocks/page-1/children" url) (next! "page-1?")
                      (re-find #"/v1/blocks/b2/children"     url) (next! "b2?")))]
      (let [walked (notion/walk-blocks "page-1" "tok" {})]
        (is (= [0 0 1] (mapv :depth walked))
            "root-level blocks are depth 0; b3 (child of b2) is depth 1")))))

(deftest walk-blocks-respects-max-depth
  ;; A 3-deep tree (page → b1 → b1c → b1cc). With :max-depth 1, only depth 0 and 1
  ;; should appear — depth 2 is excluded.
  (let [responses (atom {"page-1?" [{:status 200
                                     :body (cheshire.core/generate-string
                                             {:results [{:id "b1" :type "toggle" :has_children true}]
                                              :has_more false})}]
                         "b1?"     [{:status 200
                                     :body (cheshire.core/generate-string
                                             {:results [{:id "b1c" :type "toggle" :has_children true}]
                                              :has_more false})}]
                         "b1c?"    [{:status 200
                                     :body (cheshire.core/generate-string
                                             {:results [{:id "b1cc" :type "paragraph" :has_children false}]
                                              :has_more false})}]})
        next!     (fn [k]
                    (let [[h & t] (get @responses k)]
                      (swap! responses assoc k (vec t))
                      h))]
    (with-redefs [notion/http-request
                  (fn [_method url _opts]
                    (cond
                      (re-find #"/v1/blocks/page-1/children" url) (next! "page-1?")
                      (re-find #"/v1/blocks/b1/children"     url) (next! "b1?")
                      (re-find #"/v1/blocks/b1c/children"    url) (next! "b1c?")))]
      (let [walked (notion/walk-blocks "page-1" "tok" {:max-depth 1})
            ids    (mapv (comp :id :block) walked)]
        (is (= ["b1" "b1c"] ids)
            "with :max-depth 1, depth-0 (b1) and depth-1 (b1c) included; depth-2 (b1cc) excluded")))))

(deftest extract-value-formats-unique-id
  (is (= "BR-5236"
         (#'notion/extract-value {:type "unique_id"
                                  :unique_id {:prefix "BR" :number 5236}}))
      "unique_id renders as <prefix>-<number>")
  (is (= "42"
         (#'notion/extract-value {:type "unique_id"
                                  :unique_id {:prefix nil :number 42}}))
      "missing prefix renders the number alone"))

(deftest walk-blocks-throws-on-fetch-failure
  ;; A page-level error (e.g. auth) during the walk must throw — not return partial results.
  (with-redefs [notion/http-request (fn [_ _ _] {:status 401 :body ""})]
    (let [ex (try
               (notion/walk-blocks "page-1" "tok" {})
               nil
               (catch clojure.lang.ExceptionInfo e e))]
      (is (some? ex)
          "walk-blocks must throw, not return")
      (is (= :auth (-> (ex-data ex) :error :error))
          "ex-data carries the underlying retrieve-block-children error")
      (is (= "page-1" (-> (ex-data ex) :block))
          "ex-data identifies which block failed"))))

(deftest create-page!-posts-a-data-source-page-and-reads-back-br
  ;; NB: the captured request body is parsed WITHOUT keywordizing (plain string
  ;; keys throughout) — "Task result" as a keywordized key would be the keyword
  ;; :Task\ result, which isn't valid Clojure reader syntax to write literally.
  ;; String keys keep every assertion below unambiguous.
  (let [captured (atom nil)]
    (with-redefs [notion/http-request
                  (fn [method url opts]
                    (reset! captured {:method method :url url
                                      :body (cheshire.core/parse-string (:body opts) false)})
                    {:status 200
                     :body (cheshire.core/generate-string
                             {:id "pg-new" :url "https://notion.so/pg-new"
                              :properties {"ID" {:type "unique_id"
                                                 :unique_id {:prefix "BR" :number 4900}}
                                           "Task result" {:type "title"
                                                          :title [{:plain_text "Logo bug"}]}}})})]
      (let [r (notion/create-page! "ds-1" "tok"
                                   {:title "Logo bug" :description "grounded findings"
                                    :type "bug" :status "Not started" :priority "2 - Should"})]
        (is (= "BR-4900" (:id r)))
        (is (= "pg-new" (:page-id r)))
        ;; request shape
        (is (= :post (:method @captured)))
        (is (= "https://api.notion.com/v1/pages" (:url @captured)))
        (let [b (:body @captured)]
          (is (= {"type" "data_source_id" "data_source_id" "ds-1"} (get b "parent")))
          (is (= [{"text" {"content" "Logo bug"}}] (get-in b ["properties" "Task result" "title"])))
          (is (= {"name" "Not started"} (get-in b ["properties" "Status" "status"])))
          (is (= {"name" "bug"} (get-in b ["properties" "Type" "select"])))
          (is (= {"name" "2 - Should"} (get-in b ["properties" "Priority" "select"]))))))))

(deftest paragraph-blocks-splits-on-blank-lines
  (let [blocks (notion/paragraph-blocks "first para\nsecond line\n\nthird para")]
    (is (= 2 (count blocks))
        "blank lines become block boundaries, single newlines do not")
    (is (= ["first para\nsecond line" "third para"]
           (mapv #(get-in % [:paragraph :rich_text 0 :text :content]) blocks)))))

(deftest paragraph-blocks-keeps-every-block-under-the-rich-text-cap
  ;; One paragraph of 2159 chars — the exact shape that 400'd a real Apply.
  (let [para   (apply str (repeat 300 "abcdefg "))   ; 2400 chars, space-separated
        blocks (notion/paragraph-blocks para)]
    (is (< 1 (count blocks))
        "an over-cap paragraph must be split, not sent whole")
    (is (every? #(<= (count (get-in % [:paragraph :rich_text 0 :text :content]))
                     notion/rich-text-limit)
                blocks)
        "every emitted block respects Notion's 2000-char rich_text cap")
    (is (= (apply str (repeat 300 "abcdefg"))
           (->> blocks
                (map #(get-in % [:paragraph :rich_text 0 :text :content]))
                (apply str)
                (remove #{\space \newline})
                (apply str)))
        "no content is dropped across the split")))

(deftest paragraph-blocks-splits-a-word-with-no-break-point
  (let [blocks (notion/paragraph-blocks (apply str (repeat 5000 "x")))]
    (is (= [2000 2000 1000]
           (mapv #(count (get-in % [:paragraph :rich_text 0 :text :content])) blocks))
        "a break-less run is hard-cut at the cap rather than looping forever")))

(deftest paragraph-blocks-yields-one-empty-block-for-blank-text
  (is (= [{:object "block" :type "paragraph"
           :paragraph {:rich_text [{:text {:content ""}}]}}]
         (notion/paragraph-blocks nil)
         (notion/paragraph-blocks "   "))))

(deftest create-page!-sends-description-as-capped-paragraph-blocks
  (let [captured (atom nil)
        long-desc (str "intro\n\n" (apply str (repeat 400 "word ")))]
    (with-redefs [notion/http-request
                  (fn [_ _ opts]
                    (reset! captured (cheshire.core/parse-string (:body opts) false))
                    {:status 200 :body (cheshire.core/generate-string
                                         {:id "p" :url "u" :properties {}})})]
      (notion/create-page! "ds-1" "tok" {:title "t" :description long-desc
                                         :type "bug" :status "Not started"})
      (let [children (get @captured "children")]
        (is (< 1 (count children)))
        (is (every? #(<= (count (get-in % ["paragraph" "rich_text" 0 "text" "content"]))
                         notion/rich-text-limit)
                    children)
            "a >2000-char description must not go out as one block — Notion 400s the whole request")))))

(deftest create-page!-omits-priority-when-nil
  (with-redefs [notion/http-request
                (fn [_ _ opts]
                  (let [b (cheshire.core/parse-string (:body opts) false)]
                    (is (not (contains? (get b "properties") "Priority")))
                    {:status 200 :body (cheshire.core/generate-string
                                         {:id "p" :url "u" :properties {}})}))]
    (notion/create-page! "ds-1" "tok" {:title "t" :description "d" :type "bug"
                                       :status "Not started" :priority nil})))

(deftest create-page!-maps-errors
  (with-redefs [notion/http-request (fn [_ _ _] {:status 401})]
    (is (= {:error :auth} (notion/create-page! "ds-1" "tok" {:title "t" :description "d"
                                                             :type "bug" :status "Not started"})))))

(deftest delete-block-sends-delete-and-maps-status
  (let [captured (atom nil)]
    (with-redefs [notion/http-request
                  (fn [method url _opts]
                    (reset! captured {:method method :url url})
                    {:status 200 :body ""})]
      (is (= {:ok true} (notion/delete-block! "blk-1" "tok")))
      (is (= :delete (:method @captured)))
      (is (re-find #"/v1/blocks/blk-1$" (:url @captured)))))
  (with-redefs [notion/http-request (fn [_ _ _] {:status 401 :body ""})]
    (is (= :auth (:error (notion/delete-block! "b" "t"))))))

(deftest prepend-block-children-patches-with-position-start
  (let [captured (atom nil)]
    (with-redefs [notion/http-request
                  (fn [method url opts]
                    (reset! captured {:method method :url url
                                      :body (cheshire.core/parse-string (:body opts) true)})
                    {:status 200 :body "{}"})]
      (is (= {:ok true}
             (notion/prepend-block-children! "page-1" [{:object "block" :type "callout"}] "tok")))
      (is (= :patch (:method @captured)))
      (is (re-find #"/v1/blocks/page-1/children$" (:url @captured)))
      (is (= {:type "start"} (get-in @captured [:body :position])))
      (is (= 1 (count (get-in @captured [:body :children]))))))
  (with-redefs [notion/http-request (fn [_ _ _] {:status 500 :body ""})]
    (is (= :server (:error (notion/prepend-block-children! "p" [] "t"))))))
(deftest section-blocks-lays-out-headed-text-and-numbered-items
  (let [blocks (notion/section-blocks [{:heading "Where" :text "The chat."}
                                       {:heading "Steps" :items ["Open it." "Ask."]}])]
    (is (= ["heading_3" "paragraph" "heading_3" "numbered_list_item" "numbered_list_item"]
           (mapv :type blocks)))
    (is (= "Ask." (get-in (last blocks) [:numbered_list_item :rich_text 0 :text :content])))))

(deftest callout-block-nests-sections-under-a-bold-title-and-ends-with-the-link
  (let [b (notion/callout-block {:icon "🐞" :title "Bug report"
                                 :sections [{:heading "Where" :text "The chat."}]
                                 :link {:text "Reported in Slack" :url "https://s/1"}})]
    (is (= "callout" (:type b)))
    (is (= {:type "emoji" :emoji "🐞"} (get-in b [:callout :icon])))
    (is (true? (get-in b [:callout :rich_text 0 :annotations :bold])))
    (is (= ["heading_3" "paragraph" "paragraph"] (mapv :type (get-in b [:callout :children]))))
    (is (= "https://s/1" (get-in b [:callout :children 2 :paragraph :rich_text 0 :text :link :url])))))

(deftest create-page-sends-the-extra-task-properties-and-prebuilt-children
  (let [captured (atom nil)]
    (with-redefs [notion/http-request
                  (fn [_m _url opts]
                    (reset! captured (cheshire.core/parse-string (:body opts) false))
                    {:status 200 :body (cheshire.core/generate-string {:id "pg" :properties {}})})]
      (notion/create-page! "ds-1" "tok" {:title "t" :type "bug" :status "Needs verification"
                                         :lifecycle "Development" :app-domain "Teacher"
                                         :ball-holder "user-1"
                                         :children [{:object "block" :type "divider" :divider {}}]})
      (let [props (get @captured "properties")]
        (is (= {"name" "Development"} (get-in props ["Lifecycle" "select"])))
        (is (= [{"name" "Teacher"}] (get-in props ["App Domain" "multi_select"])))
        (is (= [{"id" "user-1"}] (get-in props ["Ball Holder" "people"]))))
      (is (= ["divider"] (mapv #(get % "type") (get @captured "children")))))))

(deftest append-to-toggle-joins-an-existing-toggle-rather-than-doubling-it
  (let [writes (atom [])]
    (with-redefs [notion/retrieve-block-children
                  (fn [_ _ _] {:status 200 :has_more false
                               :results [{:id "t-1" :type "toggle"
                                          :toggle {:rich_text [{:plain_text "Engineering notes & history"}]}}]})
                  notion/append-block-children! (fn [id children _] (swap! writes conj [id children]) {:ok true})]
      (is (= {:ok true} (notion/append-to-toggle! "pg" "Engineering notes & history"
                                                  [{:heading "Fix" :text "f"}] "tok")))
      (is (= "t-1" (ffirst @writes)) "appended inside the existing toggle")
      (is (= ["heading_3" "paragraph"] (mapv :type (second (first @writes))))))))

(deftest append-to-toggle-creates-the-toggle-when-the-page-has-none
  (let [writes (atom [])]
    (with-redefs [notion/retrieve-block-children (fn [_ _ _] {:status 200 :has_more false :results []})
                  notion/append-block-children! (fn [id children _] (swap! writes conj [id children]) {:ok true})]
      (notion/append-to-toggle! "pg" "Engineering notes & history" [{:heading "Fix" :text "f"}] "tok")
      (is (= "pg" (ffirst @writes)))
      (is (= "toggle" (:type (first (second (first @writes)))))))))

(deftest append-to-toggle-writes-nothing-when-the-page-cannot-be-read
  (with-redefs [notion/retrieve-block-children (fn [_ _ _] {:status 0 :error :network})
                notion/append-block-children! (fn [& _] (throw (ex-info "must not write" {})))]
    (is (= :network (:error (notion/append-to-toggle! "pg" "x" [] "tok"))))))

(deftest normalise-page-never-lets-a-property-replace-its-own-fields
  (let [rt   (fn [s] {:type "rich_text" :rich_text [{:plain_text s}]})
        page {:id "p" :url "u" :created_time "t0" :last_edited_time "t1"
              :properties {:Name {:type "title" :title [{:plain_text "T"}]}
                           :Properties (rt "a string") (keyword "Page ID") (rt "not-the-id")
                           (keyword "Edited Time") (rt "never")}}
        ev   (notion/normalise-page page)]
    (is (map? (:properties ev)) "a property named Properties leaves the nested map in place")
    (is (= "a string" (get-in ev [:properties :properties])))
    (is (= "p" (:page-id ev)))
    (is (= "t1" (:edited-time ev)))))
