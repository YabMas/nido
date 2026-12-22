(ns nido.coordinator.lane.brief-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.lane.brief :as brief]
   [nido.notion.client :as client]))

(def ^:private tref
  {:id "BR-5099" :page-id "34afca9f-403c-8076-a55f-e15171a138fe"
   :url "https://app.notion.com/p/x" :title "Setting Up L1 Correctly"})

(defn- para [s]
  {:block {:type "paragraph" :paragraph {:rich_text [{:plain_text s :type "text"}]}} :depth 0})

(defmacro ^:private with-notion
  "Stub the two Notion reads the brief makes."
  [{:keys [blocks comments]} & body]
  `(with-redefs [client/walk-blocks   (fn [~'_ ~'_ ~'_] ~blocks)
                 client/list-comments (fn [~'_ ~'_] {:status 200 :results ~comments})]
     ~@body))

(deftest brief-carries-body-ref-and-comments
  (with-notion {:blocks [(para "Allow the same L1 as L2.")]
                :comments [{:rich_text [{:plain_text "bumped to must" :type "text"}]
                            :created_time "2026-06-14T10:00:00.000Z"}]}
    (let [out (:brief (brief/ticket-brief tref "tok"))]
      (is (str/includes? out "Setting Up L1 Correctly"))
      (is (str/includes? out "BR-5099"))
      (is (str/includes? out "https://app.notion.com/p/x"))
      (is (str/includes? out "Allow the same L1 as L2."))
      (is (str/includes? out "bumped to must"))
      (testing "the entry says it is a transcription, not a reading"
        (is (str/includes? out "the ticket is authoritative"))))))

(deftest brief-reads-the-page-id-under-either-key
  (with-notion {:blocks [(para "body")] :comments []}
    (is (:brief (brief/ticket-brief {:id "BR-1" :notion-page-id "abc"} "tok"))
        "a payload carrying only :notion-page-id still resolves")
    (is (:unreadable (brief/ticket-brief {:id "BR-1"} "tok")) "no page id at all")
    (is (:unreadable (brief/ticket-brief tref "")) "no token")))

(deftest brief-says-why-a-page-could-not-be-read
  (with-redefs [client/walk-blocks   (fn [_ _ _] (throw (ex-info "boom" {})))
                client/list-comments (fn [_ _] {:status 200 :results []})]
    (is (str/includes? (:unreadable (brief/ticket-brief tref "tok")) "boom")))
  (testing "comments amend a ticket's scope, so a thread that failed to read is a ticket half read"
    (with-redefs [client/walk-blocks   (fn [_ _ _] [(para "the body")])
                  client/list-comments (fn [_ _] {:status 500 :error :server})]
      (is (str/includes? (:unreadable (brief/ticket-brief tref "tok")) "comments")))))

(deftest brief-of-a-page-with-no-words-says-it-holds-none
  (with-notion {:blocks [] :comments []}
    (is (str/includes? (:brief (brief/ticket-brief tref "tok")) "the page holds no words"))))

(deftest brief-keeps-a-body-whose-comments-are-forbidden
  (testing "comment reads are a separate Notion capability; losing them loses nothing else"
    (with-redefs [client/walk-blocks   (fn [_ _ _] [(para "the body")])
                  client/list-comments (fn [_ _] {:status 403 :error :http})]
      (let [out (:brief (brief/ticket-brief tref "tok"))]
        (is (str/includes? out "the body"))
        (is (not (str/includes? out "## Comments")))
        (is (str/includes? out "may not read this page's comments"))))))

(deftest a-ledger-owes-the-tickets-words-until-an-entry-tells-them
  ;; Only an entry that TELLS the ticket answers for its words: a start's own entries, or a
  ;; note, say nothing of what was asked.
  (is (brief/owed? {:entries []}))
  (is (brief/owed? {:entries [{:kind :note} {:kind :activated}]}))
  (doseq [k [:triage :proposed-ticket :issue :ticket]]
    (is (not (brief/owed? {:entries [{:kind :note} {:kind k}]})) (name k))))
