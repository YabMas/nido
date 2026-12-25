(ns nido.ui.forms
  "What the forms the dashboard's pages draw outside a block post: each form an action of the UI
   library, its fields named here and nowhere else. A page binds its controls to the names `form`
   declares, and the server reads the body back with `posted`, so the two cannot spell a field
   differently."
  (:require [clojure.string :as str]
            [nido.libraries.ui.action :as action]))

(defn- per-row
  "The signal `prefix` names on the row `parts` identify: letters, digits and underscores only."
  [prefix parts]
  (keyword (str/replace (str/join "_" (cons prefix parts)) #"[^A-Za-z0-9_]" "_")))

(defn- distinct-part
  "Free text `s` as a part of a signal's name that no other text shares: every character but an ASCII
   letter or digit is written as _ and its four hex digits. Led by a letter, so joining it to the
   parts before it never makes the double underscore Datastar keeps for modifiers."
  [s]
  (apply str "i" (map #(if (re-matches #"[A-Za-z0-9]" (str %)) % (format "_%04x" (int %))) (str s))))

(defn ^{:malli/schema [:=> [:cat :keyword [:* :any]] [:vector :any]]}
  form
  "Form `k` as an action. `row` identifies the row a form drawn once per row stands on:
   `:drain-reject`'s is the recipe proposal's number, `:establish-reject`'s the workstream's id and
   the proposal's number; `:finding-done`'s the workstream's id, the seq of the entry that filed the
   round and the finding's id. `:drain-start` offers no project where the scope names one, and no
   workstream where the project has none to choose, so a post may leave those two out."
  [k & row]
  (case k
    :drain-start      [:post k {:project [:signal :drain_project :string {:optional true}]
                                :exit    [:signal :drain_exit :string]
                                :source  [:signal :drain_source [:enum "ws" "commit"]]
                                :ws      [:signal :drain_established_ws :string {:optional true}]
                                :commit  [:signal :drain_established_commit :string]}]
    :drain-reject     [:post k {:reason [:signal (per-row "drReason" row) :string]}]
    :establish-start  [:post k {:candidate [:signal :establish_candidate :string]}]
    :establish-reject [:post k {:reason [:signal (per-row "esReason" row) :string]}]
    :pickup           [:post k {:ticket [:signal :pickup :string]}]
    :findings         [:post k {:findings [:signal :findings :string]
                                :staging  [:signal :staging :string]}]
    ;; A finding's id is whatever its filer wrote, and this name is what tells the round's rows apart.
    :finding-done     (let [[ws-id round id] row]
                        [:post k {:by [:signal (per-row "fdBy" [ws-id round (distinct-part id)])
                                       :string {:optional true}]}])))

(defn ^{:malli/schema [:=> [:cat [:vector :any] :keyword] :string]}
  bound
  "The signal `form`'s field `k` is typed into."
  [[_ _ fields] k]
  (name (second (get fields k))))

(defn ^{:malli/schema [:=> [:cat :string :int] :string]}
  finding-asking
  "The signal naming which finding of the round entry `round` of workstream `ws-id` filed asks whether it
   is done: one at a time. Underscored, so no request sends it."
  [ws-id round]
  (name (per-row "_fdAsk" [ws-id round])))

(defn ^{:malli/schema [:=> [:cat [:vector :any] :string] :string]}
  posting
  "The expression that posts `form` to `url`."
  [form url]
  (action/expression form (constantly url)))

(defn ^{:malli/schema [:=> [:cat [:vector :any] [:maybe :string]] :map]}
  posted
  "What `form` posted, read from `body` by its own declaration, as the library's decoder answers:
   `{:ok fields}` or a named `:failure`."
  [form body]
  (action/decode form body))
