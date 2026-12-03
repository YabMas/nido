(ns nido.platform.phonehome-test
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.clutch :as clutch]
   [nido.platform.phonehome :as phonehome]))

(defn- with-homes
  "Call `f` with a mothership home and a clutch acting for another, current-clutch redefined per
   call by `as`."
  [f]
  (let [m (str (fs/create-temp-dir {:prefix "ph-"}))
        mother {:name "mothership" :home (str m "/homes/mothership") :mothership? true}
        other  {:name "brian" :home (str m "/homes/brian")}]
    (try (with-redefs [clutch/clutches (constantly [mother other])]
           (f (fn [c g] (with-redefs [clutch/current (constantly [:clutch c])] (g)))
              mother other))
         (finally (doseq [d [m (:home mother) (:home other)]] (fs/delete-tree d))))))

(deftest a-message-travels-to-the-mothership-and-stays-pending-until-acknowledged
  (with-homes
    (fn [as mother other]
      (let [{:keys [id kind]} (as other #(phonehome/send! {:kind :defect :body "boom"}))]
        (is (= :defect kind))
        (let [got (as mother phonehome/pending)]
          (is (= [{:id id :kind :defect :body "boom" :origin "brian"}]
                 (map #(dissoc % :sent-at) got)))
          (is (= got (as mother phonehome/pending))
              "a reader that died before acknowledging finds it again")
          (as mother #(phonehome/ack! id))
          (is (= [] (as mother phonehome/pending)) "an acknowledged message is not answered again")
          (as mother #(phonehome/ack! id))
          (is (= [] (as mother phonehome/pending)) "a second ack! changes nothing"))))))

(deftest a-message-sent-again-under-its-id-is-handed-off-once
  (with-homes
    (fn [as mother other]
      (let [id "defect-0123abcd"]
        (is (= {:id id :kind :defect} (as other #(phonehome/send! {:kind :defect :body "boom" :id id}))))
        (as other #(phonehome/send! {:kind :defect :body "boom" :id id}))
        (is (= [id] (map :id (as mother phonehome/pending))) "pending, it is not handed off twice")
        (as mother #(phonehome/ack! id))
        (as other #(phonehome/send! {:kind :defect :body "boom" :id id}))
        (is (= [] (as mother phonehome/pending)) "acknowledged, it is not handed off again")))))

(deftest concurrent-hand-offs-of-one-id-leave-one-whole-message
  (with-homes
    (fn [as mother other]
      (let [id "defect-concurrent" body (apply str (repeat 200000 "x"))]
        ;; One redefinition around every sender: with-redefs swaps a var's root, so eight of them
        ;; interleaved on eight threads restore one another's value and leave it redefined for
        ;; every test that runs after this one.
        (as other
            (fn []
              (run! deref (doall (for [_ (range 8)]
                                   (future (phonehome/send! {:kind :defect :body body :id id})))))))
        (is (= [body] (map :body (as mother phonehome/pending))) "one message, whole")
        (is (empty? (fs/glob (fs/path (:home mother) "phonehome" "inbox") ".*.tmp"))
            "no writer's temp file is left")))))

(deftest a-send-never-waits-on-the-destination
  (with-homes
    (fn [as mother other]
      (is (not (fs/exists? (:home mother))) "no service, not even a home, at the destination")
      (as other #(phonehome/send! {:kind :daily-report :body "[]"}))
      (is (= 1 (count (as mother phonehome/pending)))))))

(deftest a-kind-it-does-not-carry-is-refused
  (with-homes
    (fn [as _ other]
      (is (= :kind-refused
             (try (as other #(phonehome/send! {:kind :chat :body "hi"})) nil
                  (catch clojure.lang.ExceptionInfo e (:refused (ex-data e)))))))))

(deftest before-adoption-the-legacy-home-receives
  (let [h (str (fs/create-temp-dir {:prefix "legacy-"}))]
    (try (with-redefs [clutch/current (constantly [:legacy h])]
           (phonehome/send! {:kind :defect :body "x"})
           (is (= "legacy" (:origin (first (phonehome/pending))))))
         (finally (fs/delete-tree h)))))

(deftest a-file-that-is-not-a-message-is-moved-aside-never-answered
  (let [h (str (fs/create-temp-dir {:prefix "legacy-"}))]
    (try (with-redefs [clutch/current (constantly [:legacy h])]
           (fs/create-dirs (fs/path h "phonehome" "inbox"))
           (spit (str (fs/path h "phonehome" "inbox" "junk.edn")) "{:kind :chat}")
           (spit (str (fs/path h "phonehome" "inbox" "renamed.edn"))
                 (pr-str {:id "other" :kind :defect :body "x" :origin "brian"}))
           (is (= [] (phonehome/pending)))
           (is (= 2 (count (fs/list-dir (fs/path h "phonehome" "rejected"))))
               "a message ack! could not find by its id is moved aside, not re-emitted forever")
           (is (not (fs/exists? (fs/path h "phonehome" "received")))
               "…and never taken for acknowledged")
           (phonehome/send! {:kind :defect :body "whole" :id "renamed"})
           (is (= ["whole"] (map :body (phonehome/pending)))
               "so a hand-off under the id of one moved aside is made again"))
         (finally (fs/delete-tree h)))))
