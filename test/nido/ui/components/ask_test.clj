(ns nido.ui.components.ask-test
  "The gate card: answering in words, its agent-written prose rendered through the one Markdown
   renderer, and a gate click decoded through the blocks."
  (:require [cheshire.core]
            [clojure.java.io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [hiccup2.core :as h]
            [nido.libraries.ui.block :as block]
            [nido.ui.components.ask :as ask]))

(defn- html [x] (str (h/html x)))

(defn- route [_ {:keys [action]}] (str "/a/" (name action)))

(defn- card [ask actions & {:as more}]
  (block/render ask/card "ws-1" (merge {:project "nido" :ws-id "ws-1" :ask ask :actions actions} more)
                {} route))

(def ^:private two-questions
  {:kind      :question
   :question  "Should the card ask the general question?"
   :submit    :answer-questions
   :questions [{:question "Should the card ask the general question?"
                :options  [{:letter "A" :label "General" :summary "Ask it."}
                           {:letter "B" :label "As written" :summary "Show it."}]}
               {:question "May alternatives show as their own questions?" :options []}]})

(def ^:private submit-action {:id :answer-questions :kind :mutation :label "Send answers" :words? true})

(deftest a-submitting-card-offers-every-question-an-answer
  (let [out (html (card two-questions [submit-action]))]
    (testing "an option-less question gets a words field under its own index"
      (is (str/includes? out "data-bind=\"ask.ws_2d1.words.q1\""))
      (is (not (str/includes? out "ask.ws_2d1.words.q0\"")) "a question with options is answered by them"))
    (testing "the card's state holds a letter and words per question, so a submit posts every index"
      (is (str/includes? out "&quot;answers&quot;:{&quot;q0&quot;:&quot;&quot;,&quot;q1&quot;:&quot;&quot;}"))
      (is (str/includes? out "&quot;words&quot;:{&quot;q0&quot;:&quot;&quot;,&quot;q1&quot;:&quot;&quot;}")))
    (testing "a question answered in words counts as answered in the stepper"
      (is (str/includes? out "$ask.ws_2d1.words.q1")))))

(deftest a-card-that-does-not-submit-has-no-words-field
  (let [out (html (card (dissoc two-questions :submit) []))]
    (is (not (str/includes? out "qc-words")))
    (is (not (str/includes? out "words&quot;")))))

(deftest a-submit-that-records-no-words-offers-no-words-field
  ;; A triage Accept reads only letters back, so words typed there would be dropped unseen.
  (let [out (html (card (assoc two-questions :submit :apply) [{:id :apply :kind :mutation :label "Accept"}]))]
    (is (not (str/includes? out "qc-words")))
    (is (not (str/includes? out "words&quot;")))))

(deftest a-pending-card-offers-no-words-field
  (is (not (str/includes? (html (card two-questions [submit-action] :pending? true))
                          "qc-words"))))

(def ^:private notes-action {:id :answer-questions :kind :mutation :label "Send answers" :notes? true})

(deftest a-card-that-records-notes-offers-every-question-a-note
  (let [out (html (card two-questions [notes-action]))]
    (testing "every question, with options or without, has a note field under its own index"
      (is (str/includes? out "data-bind=\"ask.ws_2d1.notes.q0\""))
      (is (str/includes? out "data-bind=\"ask.ws_2d1.notes.q1\""))
      (is (= 2 (count (re-seq #"data-bind=\"ask\.ws_2d1\.notes\.q\d\"" out))) "one note field per question, no more"))
    (testing "no words field beside it: the note is the question's text field"
      (is (not (str/includes? out "ask.ws_2d1.words."))))
    (testing "the card's state holds a letter and a note per question, so Send posts each in question order"
      (is (str/includes? out "&quot;answers&quot;:{&quot;q0&quot;:&quot;&quot;,&quot;q1&quot;:&quot;&quot;}"))
      (is (str/includes? out "&quot;notes&quot;:{&quot;q0&quot;:&quot;&quot;,&quot;q1&quot;:&quot;&quot;}")))
    (testing "a question with only a note counts as answered in the stepper"
      (is (str/includes? out "$ask.ws_2d1.notes.q0")))))

(deftest a-one-question-card-that-records-notes-chooses-then-sends
  (let [one (-> two-questions (update :questions (comp vec (partial take 1))))
        out (html (card one [notes-action]))]
    (is (str/includes? out "data-bind=\"ask.ws_2d1.notes.q0\""))
    (is (not (str/includes? (subs out (str/index-of out "qc-opts") (str/index-of out "class=\"controls\"")) "@post"))
        "no option posts by itself: choosing is page state until Send")
    (is (str/includes? out "/a/answer-questions") "Send answers is the submit")))

(deftest a-pending-card-offers-no-note-field
  (is (not (str/includes? (html (card two-questions [notes-action] :pending? true)) "qc-words"))))

;; The fukan blocker that prompted this (ws-20261117-2786b5, entry 75), trimmed: its body is a
;; three-finding bullet list, and its recommended option enumerates (1) … (2) … inline.
(def ^:private summary
  (str "The review loop is holding 3 findings it has no move for:\n\n"
       "- **Apply scalar substitutions** — re-derives names from the `where` as written.\n"
       "- **Judge nested negations** — under invariant `an-engine-refusal-is-a-sentence`.\n"
       "- **Traverse measure bodies** — Round 2 wrote `clause-refs`.\n\n"
       "It names the repair."))

(def ^:private repair
  (str "(1) Before landing, attribute against the `where*` that `q` compiles (see pressure). "
       "(2) Amend the design record. (3) Decide whether a law should read like a query refusal."))

(def ^:private the-ask
  {:kind :blocker
   :question "Is that repair owed here?"
   :questions [{:question "Is that repair owed here?"
                :context [summary]
                :recommendation "Take the **repair** the verdict names"
                :after "Your answer is recorded; the `parked` findings stay open."
                :options [{:letter "a" :label "The design stands"
                           :summary "The findings are answered by the design as written."
                           :consequence "They are declined on the record."}
                          {:letter "c" :label "Take the repair the verdict names"
                           :summary repair
                           :consequence "The design record is *untouched*."
                           :recommended? true}]}]
   :answer-does []})

(defn- prose-card [ask] (html (card ask [])))

(deftest the-gate-body-renders-its-markdown
  (let [out (prose-card the-ask)]
    (testing "the findings are a list with bold titles and code spans, not one paragraph of marks"
      (is (str/includes? out "<li><strong>Apply scalar substitutions</strong> — re-derives names from the <code>where</code> as written.</li>"))
      (is (= 3 (count (re-seq #"<li><strong>" out))))
      (is (not (str/includes? out "**")) "no literal bold marks")
      (is (not (str/includes? out "`")) "no literal backticks"))
    (testing "the option's (1) … (2) … items are separate list items"
      (is (str/includes? out "<ol><li>Before landing, attribute against the <code>where*</code> that <code>q</code> compiles (see pressure).</li><li>Amend the design record.</li><li>Decide whether a law should read like a query refusal.</li></ol>")))
    (testing "Recommended, Once answered and an option's consequence render too"
      (is (str/includes? out "<strong>repair</strong>"))
      (is (str/includes? out "<code>parked</code>"))
      (is (str/includes? out "<em>untouched</em>")))))

(deftest the-gate-card-escapes-agent-html
  (let [x   "<script>alert(1)</script>"
        out (prose-card (-> the-ask
                            (assoc :question x)
                            (update-in [:questions 0] assoc :question x :context [x] :recommendation x :after x)
                            (update-in [:questions 0 :options 0] assoc :summary x :consequence x)))]
    (is (not (str/includes? out "<script>")) "no field lets agent HTML through as markup")
    (is (<= 6 (count (re-seq #"&lt;script&gt;" out))) "each field shows it as text")))

(deftest an-option-renders-its-links-as-text-inside-its-button
  ;; An <a> inside the option's <button> is invalid HTML; the prose around the card keeps its links.
  (let [link "see [the record](https://example.com/r)"
        out  (prose-card (-> the-ask
                             (update-in [:questions 0] assoc :context [link])
                             (update-in [:questions 0 :options 0] assoc :summary link :consequence link)))
        opts (subs out (str/index-of out "qc-opts"))]
    (is (str/includes? out "<a href=\"https://example.com/r\"") "the question's context links")
    (is (not (str/includes? opts "<a ")) "no option summary or consequence carries an <a>")
    (is (str/includes? opts "see <span>the record</span>"))))

(deftest a-gate-click-is-decoded-only-through-the-blocks
  (let [body (fn [m] (cheshire.core/generate-string {:ask {:ws_2d1 m}}))]
    (is (= {:ok {:answers {:q0 "A" :q1 ""}}}
           (block/decode-action ask/card :submit (body {:answers {:q0 "A" :q1 ""} :step 1}) "ws-1")))
    (is (= {:ok {}} (block/decode-action ask/card :submit (body {}) "ws-1"))
        "a card with nothing to submit sends no choices")
    (is (= :invalid (:failure (block/decode-action ask/card :submit (body {:answers {:q0 3}}) "ws-1"))))
    (is (= {:ok {:text "go"}}
           (block/decode-action ask/bar :reply
                                      (cheshire.core/generate-string {:ask_2dbar {:ws_2d1 {:reply "go" :evidence ""}}})
                                "ws-1")))))

(deftest an-option-has-one-button-its-own
  ;; Whatever its descriptor's kind: a :resume one is also what the bar's reply boxes are drawn from.
  (doseq [kind [:mutation :resume]]
    (let [out (html (card {:kind :answer-blocker :question "Replace the pages?"
                           :questions [{:question "Replace the pages?"
                                        :options [{:letter "A" :label "Replace" :action :option-a}]}]
                           :answer-does []}
                          [{:id :option-a :kind kind :label "Choose"}]))]
      (is (= 1 (count (re-seq #"/a/option-a" out))) (str kind)))))
