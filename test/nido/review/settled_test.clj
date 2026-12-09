;; test/nido/review/settled_test.clj
(ns nido.review.settled-test
  "What settles a subject, and every doubt that must not."
  (:require
   [babashka.fs :as fs]
   [babashka.process]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.record.fork :as fork]
   [nido.coordinator.record.workstream :as ws]
   [nido.review.digest :as digest]
   [nido.review.layers :as layers]
   [nido.review.settled :as settled]
   [nido.platform.jj :as jj]
   [nido.test.repos :as repos]))

(def ^:private c1 {:id "c1" :property "only the aggregate sums lines"
                   :falsified-by "a second summing path"})
(def ^:private c2 {:id "c2" :property "totals are derived"
                   :falsified-by "a stored total edited on its own"})

(defn- baseline
  [seq-n & claims]
  {:format :baseline :seq seq-n :shape "the aggregate sums" :composition "only it sees lines"
   :modules [{:id "m1" :module "aggregate" :hides "summing order" :interface "a total"}]
   :load-bearing (vec claims)})

(def ^:private enumerated
  "What a judge's :checked-at carries for an :interface it held: the search that enumerated it."
  (str settled/enumeration-mark "rg -n '^\\(defn [^-]' src/a.clj; rg -l 'a\\.aggregate' src test"))

(defn- read-at
  "Where a judge says it read each of `ids` — the evidence a confirmation settles by, with the
   enumeration an :interface owes."
  [ids]
  (zipmap ids (repeat ["src/a.clj:1" enumerated])))

(defn- review
  "A review; each id it confirms is confirmed with evidence unless `over` says where it was read."
  [seq-n baseline-seq & {:as over}]
  (merge {:format :baseline-review :seq seq-n :baseline-seq baseline-seq
          :verdict :sufficient :reason "ok" :code-identity "tree-a"}
         (when (:confirmed over) {:checked-at (read-at (:confirmed over))})
         over))

(defn- ledger
  [& {:keys [ws-id reviews decisions baselines designs retractions] :or {ws-id "ws-1"}}]
  {:ws-id ws-id :reviews (vec reviews) :decisions (vec decisions)
   :baselines (vec baselines) :designs (vec designs) :retractions (vec retractions)})

(def ^:private tree-a {:code-identity "tree-a"})
(defn- by [seq-n] {:ws-id "ws-1" :seq seq-n})
(def ^:private codex {:reviewer :codex})
(def ^:private claude {:reviewer :claude})

(deftest nothing-settles-without-an-identity-or-a-ledger
  (let [l (ledger :baselines [(baseline 1 c1)] :reviews [(review 2 1 :confirmed ["c1"])])]
    (is (= {} (settled/settled [l] (baseline 3 c1) {})))
    (is (= {} (settled/settled nil (baseline 3 c1) tree-a)))))

(deftest a-subject-confirmed-at-this-content-and-tree-is-settled-by-that-review
  (let [l (ledger :baselines [(baseline 1 c1 c2)] :reviews [(review 2 1 :confirmed ["c1"])])]
    (is (= {"c1" (by 2)} (settled/settled [l] (baseline 3 c1 c2) tree-a))
        "c2 was never confirmed, so it is still a check")))

(deftest a-changed-subject-is-a-check
  (let [l (ledger :baselines [(baseline 1 c1)] :reviews [(review 2 1 :confirmed ["c1"])])]
    (is (= {} (settled/settled [l] (baseline 3 (assoc c1 :property "reworded")) tree-a)))
    (testing "and every field of it counts, evidence included"
      (is (= {} (settled/settled [l] (baseline 3 (assoc c1 :evidence ["src/a.clj:1"])) tree-a))))))

(deftest a-confirmation-against-another-tree-settles-nothing
  (let [l (ledger :baselines [(baseline 1 c1)] :reviews [(review 2 1 :confirmed ["c1"])])]
    (is (= {} (settled/settled [l] (baseline 3 c1) {:code-identity "tree-b"})))))

(deftest a-review-that-read-no-single-tree-settles-nothing
  (let [l (ledger :baselines [(baseline 1 c1)]
                  :reviews [(dissoc (review 2 1 :confirmed ["c1"]) :code-identity)])]
    (is (= {} (settled/settled [l] (baseline 3 c1) tree-a)))))

(deftest a-holding-verdict-alone-settles-nothing
  (let [l (ledger :baselines [(baseline 1 c1)] :reviews [(review 2 1)])]
    (is (= {} (settled/settled [l] (baseline 3 c1) tree-a)))))

(deftest a-finding-at-the-key-stands-until-a-later-confirmation-answers-it
  ;; A finding was held for good, so a record amended elsewhere in answer to it left the claim a
  ;; check however often a later round confirmed it at the same content and key.
  (let [found (review 4 1 :verdict :falsified
                      :findings [{:claim-id "c1" :cites ["x"] :claim "wrong"}])]
    (testing "a finding after the confirmation unsettles"
      (is (= {} (settled/settled [(ledger :baselines [(baseline 1 c1)]
                                          :reviews [(review 2 1 :confirmed ["c1"]) found])]
                                 (baseline 5 c1) tree-a))))
    (testing "a later confirmation of the same content at the same key answers it"
      (is (= {"c1" (by 6)}
             (settled/settled [(ledger :baselines [(baseline 1 c1)]
                                       :reviews [found (review 6 1 :confirmed ["c1"])])]
                              (baseline 7 c1) tree-a))))
    (testing "and a judgement's :at orders them, whichever ledger each is on"
      (is (= {} (settled/settled [(ledger :baselines [(baseline 1 c1)]
                                          :reviews [(review 6 1 :confirmed ["c1"] :at "2026-09-01T10:00:00Z")])
                                  (ledger :ws-id "ws-2" :baselines [(baseline 1 c1)]
                                          :reviews [(assoc found :at "2026-09-02T10:00:00Z")])]
                                 (baseline 7 c1) tree-a))))
    (testing "but not a finding about the same id at other content"
      (is (= {"c1" (by 6)}
             (settled/settled [(ledger :baselines [(baseline 1 (assoc c1 :property "old"))
                                                   (baseline 5 c1)]
                                       :reviews [(review 4 1 :verdict :falsified
                                                         :findings [{:claim-id "c1"}])
                                                 (review 6 5 :confirmed ["c1"])])]
                              (baseline 7 c1) tree-a))))))

(deftest a-finding-quoting-a-sibling-unsettles-the-sibling-too
  (let [confirmed (review 2 1 :confirmed ["c1" "c2"])
        found     (review 4 1 :verdict :falsified
                          :findings [{:claim-id "c1" :claim "wrong"
                                      :cites ["[c1] only the aggregate sums lines"
                                              "[c2] totals are derived"]}])]
    (is (= {} (settled/settled [(ledger :baselines [(baseline 1 c1 c2)] :reviews [confirmed found])]
                               (baseline 5 c1 c2) tree-a))
        "a counterexample quoting c2's text puts c2 in doubt; filing it under c1 must not leave c2
         shielded from the next judge")
    (testing "an id that only appears unbracketed in the prose names nothing"
      (is (= {"c2" (by 2)}
             (settled/settled [(ledger :baselines [(baseline 1 c1 c2)]
                                       :reviews [confirmed
                                                 (assoc-in found [:findings 0 :cites] ["see c2's wording"])])]
                              (baseline 5 c1 c2) tree-a))))))

(deftest a-retracted-baseline-settles-nothing
  (let [l (ledger :baselines [(baseline 1 c1)]
                  :reviews [(review 2 1 :confirmed ["c1"])]
                  :retractions [{:format :retraction :seq 3 :retracts {:seq 1}}])]
    (is (= {} (settled/settled [l] (baseline 4 c1) tree-a))))
  (testing "but a finding judged over a retracted baseline still stands at its key"
    (let [l (ledger :baselines [(baseline 1 c1) (baseline 3 c1)]
                    :reviews [(review 2 1 :confirmed ["c1"])
                              (review 4 3 :verdict :falsified :findings [{:claim-id "c1"}])]
                    :retractions [{:format :retraction :seq 5 :retracts {:seq 3}}])]
      (is (= {} (settled/settled [l] (baseline 6 c1) tree-a))))))

(deftest the-latest-confirming-review-is-named
  (let [l (ledger :baselines [(baseline 1 c1) (baseline 3 c1)]
                  :reviews [(review 2 1 :confirmed ["c1"]) (review 4 3 :confirmed ["c1"])])]
    (is (= {"c1" (by 4)} (settled/settled [l] (baseline 5 c1) tree-a)))))

(deftest whole-record-fields-settle-by-their-field-names
  (let [l (ledger :baselines [(baseline 1 c1)]
                  :reviews [(review 2 1 :confirmed ["shape" "composition" "m1"])])]
    (is (= {"shape" (by 2) "composition" (by 2) "m1" (by 2)}
           (settled/settled [l] (baseline 3 c1) tree-a)))
    (is (= {"composition" (by 2) "m1" (by 2)}
           (settled/settled [l] (assoc (baseline 3 c1) :shape "reshaped") tree-a)))))

(deftest an-interface-settles-only-on-a-confirmation-naming-its-enumeration
  ;; Two independent readings each confirmed an inventory at the sites it cites, and it settled
  ;; while still missing a member at the same tree: the sites a list names cannot show it complete.
  (let [sampled (review 2 1 :confirmed ["m1" "c1"] :checked-at {"m1" ["src/a.clj:1"] "c1" ["src/a.clj:1"]})
        l       (ledger :baselines [(baseline 1 c1)] :reviews [sampled])]
    (is (= {"c1" (by 2)} (settled/settled [l] (baseline 3 c1) tree-a))
        "a module stating an :interface is not settled by a confirmation that names no enumeration")
    (testing "the same confirmation naming the search that enumerated it counts"
      (is (= {"c1" (by 2) "m1" (by 2)}
             (settled/settled [(ledger :baselines [(baseline 1 c1)]
                                       :reviews [(assoc-in sampled [:checked-at "m1"]
                                                           ["src/a.clj:1" enumerated])])]
                              (baseline 3 c1) tree-a))))
    (testing "a module stating no :interface owes none"
      (is (= {"c1" (by 2) "m1" (by 2)}
             (settled/settled [(ledger :baselines [(update-in (baseline 1 c1) [:modules 0] dissoc :interface)]
                                       :reviews [sampled])]
                              (update-in (baseline 3 c1) [:modules 0] dissoc :interface) tree-a))))))

(deftest two-subjects-sharing-an-id-settle-only-together
  (let [claim-m1 {:id "m1" :property "p" :falsified-by "f"}
        l (ledger :baselines [(baseline 1 claim-m1)] :reviews [(review 2 1 :confirmed ["m1"])])]
    (is (= {"m1" (by 2)} (settled/settled [l] (baseline 3 claim-m1) tree-a)))
    (is (= {} (settled/settled [l] (assoc-in (baseline 3 claim-m1) [:modules 0 :hides] "moved")
                               tree-a))
        "the module moved under the shared id, so the id names a subject nobody checked")))

(deftest a-confirmation-that-cites-nothing-it-read-settles-nothing
  ;; A bare id is the judge's word. Settled on it, one skim of a subject shielded it from every later
  ;; round for as long as the tree held — and several such confirmations were false.
  (let [l (ledger :baselines [(baseline 1 c1)]
                  :reviews [(review 2 1 :confirmed ["c1"] :checked-at {})])]
    (is (= {} (settled/settled [l] (baseline 3 c1) tree-a))
        "a confirmation that names no file:line is re-checked, not banked")))

;; ── What a claim of a model rests on ────────────────────────────────────────

(def ^:private agg {:id "canvas.a/agg" :sort :module :hides "summing order" :interface "a total"})
(def ^:private one-path {:id "one-path" :about ["canvas.a/agg"] :statement "one summing path"
                         :falsified-by "a second path" :evidence {:by :round}})

(defn- model-baseline [seq-n & claims]
  {:format :baseline :strata [] :seq seq-n :model {:elements [agg] :claims (vec claims)}})

(deftest a-model-claim-is-keyed-on-its-subjects-not-on-the-tree
  (let [l [(ledger :baselines [(model-baseline 1 one-path)]
                   :reviews [(review 2 1 :confirmed ["one-path"]
                                     :subject-identities {"canvas.a/agg" "agg-1"})])]]
    (testing "a tree that moved elsewhere leaves it settled"
      (is (= {"one-path" (by 2)}
             (settled/settled l (model-baseline 3 one-path)
                              {:code-identity "tree-b" :subject-identities {"canvas.a/agg" "agg-1"}}))))
    (testing "its subject's declaration or code moving makes it a check again"
      (is (= {} (settled/settled l (model-baseline 3 one-path)
                                 {:code-identity "tree-b" :subject-identities {"canvas.a/agg" "agg-2"}}))))
    (testing "a subject nothing identifies now is a doubt, and a doubt checks"
      (is (= {} (settled/settled l (model-baseline 3 one-path)
                                 {:code-identity "tree-b" :subject-identities {}}))))))

(deftest a-claim-about-a-role-rests-on-its-players-too
  (let [role   {:id "canvas.a/summers" :sort :role :plays ["canvas.a/agg"]}
        claim  {:id "summers-once" :about ["canvas.a/summers"] :statement "each sums once"
                :falsified-by "a double sum" :evidence {:by :round}}
        record (fn [n] {:format :baseline :strata [] :seq n :model {:elements [agg role] :claims [claim]}})
        ids    {"canvas.a/agg" "agg-1" "canvas.a/summers" "role-1"}
        l      [(ledger :baselines [(record 1)]
                        :reviews [(review 2 1 :confirmed ["summers-once"] :subject-identities ids)])]]
    (is (= {"summers-once" (by 2)} (settled/settled l (record 3) {:subject-identities ids})))
    (is (= {} (settled/settled l (record 3) {:subject-identities (assoc ids "canvas.a/agg" "agg-2")}))
        "a player's code moving unsettles a claim about the role")))

(deftest a-claim-about-a-role-kept-from-the-baseline-rests-on-its-players-too
  (let [role      {:id "canvas.a/summers" :sort :role :plays ["canvas.a/agg"]}
        claim     {:id "summers-once" :about ["canvas.a/summers"] :statement "each sums once"
                   :falsified-by "a double sum" :evidence {:by :round}}
        design    (fn [n] {:format :design :strata [] :seq n :model {:claims [claim]}})
        effective (fn [n] (assoc (design n) :model {:elements [agg role] :claims [claim]}))
        ids       {"canvas.a/agg" "agg-1" "canvas.a/summers" "role-1"}
        l         [(ledger :designs [(design 1)]
                           :decisions [{:format :design-decision :seq 2 :design-seq 1 :recommend :proceed
                                        :confirmed ["summers-once"] :checked-at (read-at ["summers-once"])
                                        :subject-identities ids}])]]
    (is (= {"summers-once" (by 2)}
           (settled/settled l (design 3) {:subject-identities ids} (effective 3))))
    (is (= {} (settled/settled l (design 3) {:subject-identities (assoc ids "canvas.a/agg" "agg-2")}
                               (effective 3)))
        "a player's code moving unsettles it, though the design never restated the role")))

(deftest a-model-records-whole-record-fields-rest-on-the-whole-tree
  (let [design (fn [n] {:format :design :strata [] :seq n :shape "the aggregate sums" :composition "only it sees lines"
                        :model {:elements [agg] :claims [one-path]}})
        ids    {"canvas.a/agg" "agg-1"}
        l      [(ledger :designs [(design 1)]
                        :decisions [{:format :design-decision :seq 2 :design-seq 1 :recommend :proceed
                                     :confirmed ["shape" "composition" "one-path"]
                                     :checked-at (read-at ["shape" "composition" "one-path"])
                                     :code-identity "tree-a" :subject-identities ids}])]]
    (is (= {} (settled/settled [(ledger)] (design 3) {:code-identity "tree-a" :subject-identities ids}))
        "with nothing confirmed there is nothing settled — and a round is not stopped by asking")
    (is (= {"shape" (by 2) "composition" (by 2) "one-path" (by 2)}
           (settled/settled l (design 3) {:code-identity "tree-a" :subject-identities ids})))
    (is (= {"one-path" (by 2)}
           (settled/settled l (design 3) {:code-identity "tree-b" :subject-identities ids}))
        "a field of the whole record is keyed on the whole tree, a claim on its subjects")))

(deftest a-design-decision-confirms-as-a-review-does
  (let [design   (fn [n] {:format :design :strata [] :seq n
                          :model {:elements [agg] :claims [one-path]}})
        decision {:format :design-decision :seq 2 :design-seq 1 :recommend :proceed
                  :confirmed ["one-path"] :checked-at (read-at ["one-path"])
                  :subject-identities {"canvas.a/agg" "agg-1"}}
        l        [(ledger :designs [(design 1)] :decisions [decision])]
        reading  {:subject-identities {"canvas.a/agg" "agg-1"}}]
    (is (= {"one-path" (by 2)} (settled/settled l (design 3) reading)))
    (testing "and a claim a design had confirmed carries to a baseline stating the same claim"
      (is (= {"one-path" (by 2)} (settled/settled l (model-baseline 4 one-path) reading))))
    (testing "only while the baseline says the same of what it is about"
      (is (= {} (settled/settled l (assoc-in (model-baseline 4 one-path) [:model :elements 0 :hides] "more")
                                 reading))))))

(deftest a-confirmation-on-another-ledger-names-that-ledger
  (let [parent (ledger :ws-id "ws-parent"
                       :baselines [(model-baseline 1 one-path)]
                       :reviews [(review 2 1 :confirmed ["one-path"]
                                         :subject-identities {"canvas.a/agg" "agg-1"})])]
    (is (= {"one-path" {:ws-id "ws-parent" :seq 2}}
           (settled/settled [(ledger :ws-id "ws-child") parent] (model-baseline 3 one-path)
                            {:subject-identities {"canvas.a/agg" "agg-1"}})))))

(deftest the-ledgers-a-unit-reaches-are-its-own-its-parents-and-a-merged-childs
  (with-redefs [ws/read-ws     (fn [_ id] {:id id :entries []})
                fork/lineage   (fn [w] (when (= "ws-child" (:id w)) {:parent "ws-parent"}))
                settled/ledger (fn [_ id] {:ws-id id})]
    (is (= ["ws-child" "ws-parent"] (mapv :ws-id (settled/ledgers :nido "ws-child" {}))))
    (is (= ["ws-parent" "ws-child"]
           (mapv :ws-id (settled/ledgers :nido "ws-parent" {:merges {:ws-id "ws-child"}}))))
    (with-redefs [settled/ledger (fn [_ id] (when-not (= "ws-parent" id) {:ws-id id}))]
      (is (nil? (settled/ledgers :nido "ws-child" {}))
          "a ledger nobody could read settles nothing"))))

(deftest a-ledger-is-read-and-held-to-its-index-within-its-current-generation
  ;; An earlier generation's entry is cut before the parsed count is held against the index: one
  ;; that cannot be parsed there unsettles nothing in the generation a re-cut opened.
  (let [rows   [{:seq 1 :kind :intent} {:seq 2 :kind :baseline} {:seq 3 :kind :design}
                {:seq 4 :kind :design-decision} {:seq 5 :kind :tension} {:seq 6 :kind :recut}
                {:seq 7 :kind :generation} {:seq 8 :kind :design} {:seq 9 :kind :design-decision}]
        parsed {:baseline [{:seq 2}] :design [{:seq 3} {:seq 8}]
                ;; seq 4, the first generation's decision, cannot be parsed and is dropped
                :design-decision [{:seq 9}]}]
    (with-redefs [ws/read-ws    (fn [_ id] {:id id :entries rows})
                  ws/entries-of (fn [_ _ k] (get parsed k []))]
      (is (= {:ws-id "ws-1" :reviews [] :decisions [{:seq 9}] :baselines [{:seq 2}]
              :designs [{:seq 8}] :retractions []}
             (settled/ledger :nido "ws-1")))
      (with-redefs [ws/entries-of (fn [_ _ k] (get (assoc parsed :design-decision []) k []))]
        (is (nil? (settled/ledger :nido "ws-1"))
            "one in the current generation that cannot be parsed still settles nothing")))))

(deftest a-re-cut-unit-does-not-read-its-parents-ledger
  ;; Its fork base lies in its first generation: an unreadable parent unsettles nothing after it.
  (with-redefs [ws/read-ws     (fn [_ id] {:id id :entries (if (= "ws-child" id)
                                                             [{:seq 1 :kind :intent} {:seq 2 :kind :generation}]
                                                             [])})
                fork/lineage   (fn [w] (when (= "ws-child" (:id w)) {:parent "ws-parent"}))
                settled/ledger (fn [_ id] (when-not (= "ws-parent" id) {:ws-id id}))]
    (is (= ["ws-child"] (mapv :ws-id (settled/ledgers :nido "ws-child" {}))))))

(deftest an-elements-identity-moves-with-its-declaration-or-its-code
  (let [dir (fs/create-temp-dir)
        f   (str (fs/path dir "src" "a.clj"))]
    (try
      (fs/create-dirs (fs/parent f))
      (spit f "(ns a)")
      (let [row    {:id "canvas.a/agg" :sort :fukan.common.vocab.code.module/Module
                    :declaration "d1" :file "src/a.clj"}
            ids    #(settled/subject-identities {:status :listed :elements [%]} (str dir))
            before (ids row)]
        (is (= before (ids row)))
        (is (not= before (ids (assoc row :declaration "d2"))) "its declaration moved")
        (spit f "(ns a) (def x 1)")
        (is (not= before (ids row)) "its code moved")
        (is (nil? (settled/subject-identities {:status :unmodelled} (str dir)))
            "a project that declares no design identifies nothing"))
      (finally (fs/delete-tree dir)))))

(deftest code-listed-without-its-file-is-a-doubt-and-a-role-is-its-declaration
  (let [ids (settled/subject-identities
             {:status :listed
              :elements [{:id "canvas.a/agg" :sort :fukan.common.vocab.code.module/Module :declaration "d1"}
                         {:id "canvas.a/sum" :sort :fukan.common.vocab.code.operation/Operation :declaration "d2"}
                         {:id "canvas.a/summers" :sort :canvas.vocab.claim/Role :declaration "d3"}]}
             "/nowhere")]
    (is (not (contains? ids "canvas.a/agg"))
        "a module paired with nothing may be one whose code fukan could not read")
    (is (not (contains? ids "canvas.a/sum")))
    (is (string? (get ids "canvas.a/summers")) "a role has no code of its own to be missing")))

;; ── The code identity ───────────────────────────────────────────────────────

(def ^:private listing
  (str "a.clj: Ok(Resolved(Some(File { id: FileId(\"78981922613b\"), executable: false, copy_id: CopyId(\"\") })))\n"
       "link: Ok(Resolved(Some(Symlink(SymlinkId(\"c71e2c967ad3\")))))"))

(deftest the-code-identity-is-a-hash-of-the-listing
  (with-redefs [jj/jj! (fn [_ & _] {:exit 0 :out listing :err ""})]
    (is (string? (settled/code-identity "/w")))
    (is (= (settled/code-identity "/w") (settled/code-identity "/w")))))

(deftest every-doubt-about-the-listing-is-no-identity
  (doseq [[why answer] [["jj refused"         {:exit 1 :out "" :err "no repo"}]
                        ["an empty tree"      {:exit 0 :out "" :err ""}]
                        ["a line with no id"  {:exit 0 :out (str listing "\nb.clj: Ok(Resolved(None))") :err ""}]]]
    (with-redefs [jj/jj! (fn [_ & _] answer)]
      (is (nil? (settled/code-identity "/w")) why)))
  (with-redefs [jj/jj! (fn [_ & _] (throw (ex-info "boom" {})))]
    (is (nil? (settled/code-identity "/w")) "a throw")))

;; Four record runs re-judged every check (37–39) because an amend agent's clj-kondo and clojure-lsp,
;; run from src/main/brian, wrote caches into the reviewed tree and moved the identity under them.
(deftest a-tool-cache-is-not-the-code
  (let [cache (str "src/main/brian/.clj-kondo/.cache/v1/lock: Ok(Resolved(Some(File { id: FileId(\"aa\"), executable: false, copy_id: CopyId(\"\") })))\n"
                   "src/main/brian/.lsp/.cache/db.transit.json: Ok(Resolved(Some(File { id: FileId(\"bb\"), executable: false, copy_id: CopyId(\"\") })))\n"
                   ".cpcache/123.cp: Ok(Resolved(Some(File { id: FileId(\"cc\"), executable: false, copy_id: CopyId(\"\") })))\n")
        code  (str "src/x.cpcache/a.clj: Ok(Resolved(Some(File { id: FileId(\"dd\"), executable: false, copy_id: CopyId(\"\") })))\n"
                   ".clj-kondo/config.edn: Ok(Resolved(Some(File { id: FileId(\"ee\"), executable: false, copy_id: CopyId(\"\") })))\n")
        id    (fn [out] (with-redefs [jj/jj! (fn [_ & _] {:exit 0 :out out :err ""})]
                          (settled/code-identity "/w")))]
    (is (= (id (str listing "\n")) (id (str cache listing "\n")))
        "a cache an editor wrote at any depth must not void the confirmations banked at this tree")
    (is (= (digest/sha256-hex (str listing "\n")) (id (str listing "\n")))
        "a tree with no cache keeps the identity every ledger already holds for it")
    (is (not= (id (str listing "\n")) (id (str code listing "\n")))
        "a directory that only resembles a cache, or a tool's config, is code")
    (is (nil? (id cache)) "a tree that is all cache has nothing to identify")))

;; ── Reading the ledger ──────────────────────────────────────────────────────

(deftest an-entry-that-will-not-parse-settles-nothing
  (let [index {:entries [{:kind :baseline :seq 1} {:kind :baseline-review :seq 2}
                         {:kind :retraction :seq 3}]}
        parsed {:baseline [(baseline 1 c1)] :baseline-review [(review 2 1)]
                :retraction [{:format :retraction :seq 3 :retracts {:seq 1}}]}]
    (with-redefs [ws/read-ws (fn [_ _] index)
                  ws/entries-of (fn [_ _ k] (parsed k))]
      (is (= 1 (count (:retractions (settled/ledger :nido "ws-1"))))))
    (doseq [k [:baseline :baseline-review :retraction]]
      (with-redefs [ws/read-ws (fn [_ _] index)
                    ws/entries-of (fn [_ _ kind] (if (= k kind) [] (parsed kind)))]
        (is (nil? (settled/ledger :nido "ws-1"))
            (str "a " k " the index holds and nothing could read"))))))

;; ── What the record says around a subject ──────────────────────────────────

(def ^:private sibling {:id "sibling" :about ["canvas.a/agg"] :statement "the aggregate is the only writer"
                        :falsified-by "a second writer" :evidence {:by :round}})

(defn- confirmed-model [record ids]
  [(ledger :baselines [record]
           :reviews [(review 2 (:seq record) :confirmed ids :subject-identities {"canvas.a/agg" "agg-1"})])])

(def ^:private at-agg-1 {:subject-identities {"canvas.a/agg" "agg-1"}})

(deftest amending-a-sibling-claim-unsettles-a-claim-about-the-same-element
  ;; A claim is judged beside the other claims about its elements. A sibling amended to say something
  ;; that makes it false left it settled, because neither its words nor the element's code moved.
  (let [l (confirmed-model (model-baseline 1 one-path sibling) ["one-path"])]
    (is (= {"one-path" (by 2)} (settled/settled l (model-baseline 3 one-path sibling) at-agg-1)))
    (is (= {} (settled/settled l (model-baseline 3 one-path (assoc sibling :statement "two writers now"))
                               at-agg-1))
        "the sibling moved, so what one-path was confirmed beside is gone")
    (is (= {} (settled/settled l (model-baseline 3 one-path sibling
                                                 {:id "added" :about ["canvas.a/agg"] :statement "new"
                                                  :falsified-by "x" :evidence {:by :round}})
                               at-agg-1))
        "a sibling added about the same element unsettles it too")
    (is (= {"one-path" (by 2)}
           (settled/settled l (model-baseline 3 one-path sibling
                                              {:id "elsewhere" :about ["canvas.b/other"] :statement "new"
                                               :falsified-by "x" :evidence {:by :round}})
                            at-agg-1))
        "a claim about another element is not its context")))

(deftest amending-the-records-own-element-entry-unsettles-the-claims-about-it
  ;; An amender rewriting an element's interface in the record moves no code and no declaration, so
  ;; neither identity saw it — and every claim about that element stayed settled.
  (let [l (confirmed-model (model-baseline 1 one-path) ["one-path"])
        amended (assoc-in (model-baseline 3 one-path) [:model :elements 0 :interface] "a total and a tax")]
    (is (= {} (settled/settled l amended at-agg-1)))))

;; Four elements; `hub` is about three of them, `on-a` and `on-b` about one each.
(def ^:private four-elements
  (mapv (fn [k] {:id (str "canvas.a/" k) :sort :module :hides (str k " order")}) ["a" "b" "c" "d"]))
(def ^:private hub {:id "hub" :about ["canvas.a/a" "canvas.a/b" "canvas.a/c"] :statement "three strata"
                    :falsified-by "a fourth" :evidence {:by :round}})
(def ^:private on-a {:id "on-a" :about ["canvas.a/a"] :statement "a writes once"
                     :falsified-by "a second write" :evidence {:by :round}})
(def ^:private on-b {:id "on-b" :about ["canvas.a/b"] :statement "b reads whole"
                     :falsified-by "a partial read" :evidence {:by :round}})

(defn- hub-baseline [seq-n & claims]
  {:format :baseline :strata [] :seq seq-n :model {:elements four-elements :claims (vec claims)}})

(def ^:private all-four ["hub" "on-a" "on-b" "canvas.a/a" "canvas.a/b" "canvas.a/c" "canvas.a/d"])

(deftest amending-a-hub-claim-leaves-its-siblings-settled
  ;; Watched: amending one claim about 7 of 10 elements, then one about all 10, reset every subject
  ;; that shared an element with it, so the 14 readings round 2 paired banked nothing and the next
  ;; amendment reset them again. A record with a hub could not converge.
  (let [l       [(ledger :baselines [(hub-baseline 1 hub on-a on-b)]
                         :reviews [(review 2 1 :confirmed all-four)])]
        amended (hub-baseline 3 (assoc hub :statement "three strata, one shared") on-a on-b)]
    (is (= #{"on-a" "on-b" "canvas.a/a" "canvas.a/b" "canvas.a/c" "canvas.a/d"}
           (set (keys (settled/settled l amended tree-a))))
        "a hub amended re-reads the hub alone; what sits under it is still confirmed")
    (is (= #{"on-b" "canvas.a/b" "canvas.a/c" "canvas.a/d"}
           (set (keys (settled/settled l (hub-baseline 3 hub (assoc on-a :statement "a writes twice") on-b)
                                       tree-a))))
        "a claim that is no hub amended re-reads the hub, where the two are read side by side, and its own element")
    (let [other (assoc hub :id "hub-2" :statement "two layers")
          l     [(ledger :baselines [(hub-baseline 1 hub other on-a)]
                         :reviews [(review 2 1 :confirmed ["hub" "hub-2" "on-a"])])]]
      (is (= #{"on-a"} (set (keys (settled/settled l (hub-baseline 3 hub (assoc other :statement "three layers") on-a)
                                                   tree-a))))
          "a hub amended re-reads every other hub sharing an element, or two hubs could contradict unread"))))

(deftest a-subject-reopened-by-its-context-is-a-knock-on
  ;; Watched: a claim confirmed in round 1 and refuted in round 2, both at one tree and on the same
  ;; words, read as the judge disagreeing with itself — nothing said a sibling's amendment reopened it.
  (let [on-a-2  (assoc on-a :id "on-a-2" :statement "a is written by one job")
        l       [(ledger :baselines [(hub-baseline 1 hub on-a on-a-2 on-b)]
                         :reviews [(review 2 1 :confirmed ["hub" "on-a" "on-a-2" "on-b"])])]
        amended (hub-baseline 3 hub on-a (assoc on-a-2 :statement "a is written by two jobs") on-b)]
    (is (= {"on-a" {:ws-id "ws-1" :seq 2 :moved ["on-a-2"]}
            "hub"  {:ws-id "ws-1" :seq 2 :moved ["on-a-2"]}}
           (settled/knock-ons l amended tree-a))
        "each names the confirmation it is asked past and the sibling whose amendment reopened it")
    (is (not (contains? (settled/knock-ons l amended tree-a) "on-a-2"))
        "the amended claim is read again for its own words, which is no knock-on")
    (is (not (contains? (settled/knock-ons l amended tree-a) "on-b"))
        "a subject still settled is not read again at all")
    (is (= {} (settled/knock-ons l amended {:code-identity "tree-b"}))
        "at another tree a subject is read again because the code moved")
    (let [l [(ledger :baselines [(hub-baseline 1 hub on-a on-a-2 on-b)]
                     :reviews [(review 2 1 :confirmed ["hub" "on-a" "on-a-2" "on-b"])
                               (review 3 1 :verdict :falsified :findings [{:claim-id "on-a"}])])]]
      (is (not (contains? (settled/knock-ons l amended tree-a) "on-a"))
          "a subject whose last reading found against it is owed a reading anyway"))))

(deftest a-knock-on-says-who-confirmed-it-and-whether-what-it-describes-moved
  ;; Watched: an untouched claim confirmed by codex, knocked on by a sibling's amendment and
  ;; confirmed again by claude stayed a first reading, so its refutation run never ended. Pairing
  ;; the two needs the first judge, and is honest only while the subject's own element entries
  ;; stand as that judge read them.
  (let [on-a-2  (assoc on-a :id "on-a-2" :statement "a is written by one job")
        l       [(ledger :baselines [(hub-baseline 1 hub on-a on-a-2 on-b)]
                         :reviews [(review 2 1 :confirmed ["hub" "on-a" "on-a-2" "on-b"] :judged-by codex)])]
        sibling (hub-baseline 3 hub on-a (assoc on-a-2 :statement "a is written by two jobs") on-b)
        element (assoc-in sibling [:model :elements 0 :hides] "a order and a cadence")]
    (is (= {:ws-id "ws-1" :seq 2 :moved ["on-a-2"] :judged-by codex}
           (get (settled/knock-ons l sibling tree-a) "on-a"))
        "only a sibling moved: the confirmation names its judge, and nothing it described has moved")
    (is (true? (:elements-moved? (get (settled/knock-ons l element tree-a) "on-a")))
        "an element entry the subject is about moved: what that judge read is not what is there now")))

(deftest a-changed-yardstick-unsettles-what-was-judged-against-the-old-one
  ;; A design resting on a re-surveyed baseline, or written for a goal that moved, is judged against
  ;; a different yardstick however identical its claims are.
  (let [design   (fn [n base intent] {:format :design :strata [] :seq n :baseline {:seq base}
                                      :intent {:seq intent} :model {:elements [agg] :claims [one-path]}})
        decision {:format :design-decision :seq 5 :design-seq 4 :recommend :proceed
                  :confirmed ["one-path"] :checked-at (read-at ["one-path"])
                  :subject-identities {"canvas.a/agg" "agg-1"}}
        l        [(ledger :designs [(design 4 2 1)] :decisions [decision])]]
    (is (= {"one-path" (by 5)} (settled/settled l (design 6 2 1) at-agg-1)))
    (is (= {} (settled/settled l (design 6 3 1) at-agg-1)) "the baseline was re-surveyed")
    (is (= {} (settled/settled l (design 6 2 7) at-agg-1)) "the intent was replaced")))

(deftest a-baselines-subjects-stay-settled-when-only-its-intent-moves
  ;; Watched: a baseline re-cited unchanged under an amended intent at an unchanged tree had every
  ;; claim re-judged over two full rounds; a baseline is surveyed without knowing the change.
  (let [base     (fn [n intent] (assoc (baseline n c1) :intent {:seq intent}))
        l        (ledger :baselines [(base 1 1)] :reviews [(review 2 1 :confirmed ["c1"])])]
    (is (= {"c1" (by 2)} (settled/settled [l] (base 3 9) tree-a)))))

(deftest a-judgement-keeps-only-the-identities-its-record-rests-on
  (let [role   {:id "canvas.a/summers" :sort :role :plays ["canvas.a/agg"]}
        claim  {:id "summers-once" :about ["canvas.a/summers"] :statement "s" :falsified-by "f"
                :evidence {:by :round}}
        record {:format :baseline :strata [] :model {:elements [role] :claims [claim]}
                :health [{:id "h1" :axis :design :observation "o"}]}]
    (is (= #{"canvas.a/summers" "canvas.a/agg"}
           (settled/rested-on record (assoc-in record [:model :elements] [agg role]))))
    (is (= #{} (settled/rested-on (baseline 1 c1) (baseline 1 c1))) "a record with no model rests on none")))

(deftest a-subject-stating-only-its-id-and-sort-has-nothing-to-check
  (is (settled/nothing-to-check? [{:id "k" :sort :kind}]))
  (is (settled/nothing-to-check? [{:id "k" :sort :operation :readings []}]))
  (is (not (settled/nothing-to-check? [agg])) "a module states what it hides")
  (is (not (settled/nothing-to-check? [one-path])) "a claim is always checkable")
  (is (not (settled/nothing-to-check? ["the aggregate sums"])) "a whole-record field is too"))

(deftest a-strata-identity-moves-with-the-code-of-its-modules
  ;; A stratum's reading is about how the code of its modules is written, so a `sound` read at one
  ;; tree is not settled at a tree where those modules moved.
  (let [dir (fs/create-temp-dir)
        f   (str (fs/path dir "src" "a.clj"))]
    (try
      (fs/create-dirs (fs/parent f))
      (spit f "(ns a)")
      (let [module  {:id "canvas.a/agg" :sort :fukan.common.vocab.code.module/Module
                     :declaration "d1" :file "src/a.clj"}
            stratum {:id "canvas.strata/core" :sort :canvas.vocab.strata/Stratum :declaration "s1"
                     :refs {:provided-by ["canvas.a/agg"]}}
            ids     #(get (settled/subject-identities {:status :listed :elements %} (str dir))
                          "canvas.strata/core")
            before  (ids [module stratum])]
        (is (string? before))
        (spit f "(ns a) (def x 1)")
        (is (not= before (ids [module stratum])) "a providing module's code moved")
        (is (nil? (ids [(dissoc module :file) stratum]))
            "a provider paired with no file is a doubt, and a doubt identifies nothing"))
      (finally (fs/delete-tree dir)))))

(deftest a-plain-git-checkout-has-a-code-identity
  ;; A project that is a git repository and no jj one had no identity at all, so nothing it confirmed
  ;; could ever settle — and nothing said so.
  (let [dir (str (fs/create-temp-dir))
        git (fn [& args] (apply babashka.process/shell {:dir dir :out :string :err :string} "git" args))]
    (try
      (git "init" "-q")
      (spit (str (fs/path dir "a.clj")) "(ns a)")
      (spit (str (fs/path dir ".gitignore")) "target/\n")
      (let [before (settled/code-identity dir)]
        (is (string? before))
        (is (= before (settled/code-identity dir)) "the same tree read twice is one identity")
        (fs/create-dirs (fs/path dir "target"))
        (spit (str (fs/path dir "target" "out.txt")) "build output")
        (is (= before (settled/code-identity dir)) "an ignored file is not the code")
        (fs/create-dirs (fs/path dir "src" ".clj-kondo" ".cache" "v1"))
        (spit (str (fs/path dir "src" ".clj-kondo" ".cache" "v1" "lock")) "")
        (is (= before (settled/code-identity dir)) "an unignored tool cache is not the code either")
        (spit (str (fs/path dir "a.clj")) "(ns a) (def x 1)")
        (is (not= before (settled/code-identity dir)) "an uncommitted edit moves it")
        (is (empty? (str/trim (:out (git "status" "--porcelain" "--untracked-files=no"))))
            "reading the identity stages nothing into the repository's own index"))
      (finally (fs/delete-tree dir)))))

(deftest a-directory-in-no-repository-has-no-identity
  (let [dir (str (fs/create-temp-dir))]
    (try (is (nil? (settled/code-identity dir)))
         (let [why (:unreadable (settled/tree-reading dir))]
           (is (str/includes? why "jj root exited")
               "it says jj found no repository, which is why git was asked")
           (is (str/includes? why "git rev-parse --show-toplevel exited")
               "and which git step failed, since a tree with no identity settles nothing all run"))
         (finally (fs/delete-tree dir)))))

(defn- build-jj-repo!
  "Into `root`: a jj repository `repo` holding a.clj, committed, and a workspace `work` on it."
  [root]
  (let [home (str (fs/path root "repo"))]
    (jj/jj! (str root) "git" "init" "repo")
    (spit (str (fs/path home "a.clj")) "(ns a)")
    (jj/jj! home "commit" "-m" "base")
    (jj/jj! home "workspace" "add" "--name" "work" (str (fs/path root "work")))))

(defn- jj-repo!
  "A copy of the namespace's one repository (`build-jj-repo!`), at a directory of the caller's
   own, which the caller removes. Answers [root home work]."
  []
  (let [root (repos/copy! ::jj-repo build-jj-repo!)]
    [root (str (fs/path root "repo")) (str (fs/path root "work"))]))

(defn- loose-objects
  "Every loose object file in the git store behind the jj repository at `home`."
  [home]
  (set (map str (fs/glob (fs/path home ".jj" "repo" "store" "git" "objects") "??/*"))))

(deftest a-stale-workspace-is-identified-by-its-files
  ;; A copy jj refuses as stale left five rounds without identity, so nothing settled, though the
  ;; files every judge read were frozen. They can be identified without asking jj to snapshot.
  (let [[root home work] (jj-repo!)]
    (try
      (jj/jj! home "restore" "--from" "root()" "--into" "work@")
      (let [objects (loose-objects home)
            {:keys [identity stale unreadable]} (settled/tree-reading work)]
        (is (nil? unreadable))
        (is (settled/read-from-disk? identity) "an identity marked as read from the files")
        (is (str/includes? stale "jj debug tree -r @ exited 1") "jj's refusal is still said")
        (is (str/includes? stale "stale"))
        (is (= identity (settled/code-identity work)) "the same files read twice are one identity")
        (is (= objects (loose-objects home)) "reading them writes nothing into the repository's store")
        (is (true? (layers/stale? work)) "and leaves the copy as stale as it found it")
        (spit (str (fs/path work "a.clj")) "(ns a) (def x 1)")
        (is (not= identity (settled/code-identity work)) "an edit to the files moves it"))
      (finally (fs/delete-tree root)))))

(deftest a-stale-workspace-whose-files-cannot-be-read-says-both
  (with-redefs [jj/jj! (fn [_ & args]
                         (cond
                           (= ["debug" "tree" "-r" "@"] args)
                           {:exit 1 :out "" :err "Error: The working copy is stale (not updated since operation 87994e892b2b).\nHint: Run `jj workspace update-stale` to update it."}
                           (= ["root"] args) {:exit 0 :out "/w" :err ""}
                           :else {:exit 1 :out "" :err "no store"}))]
    (let [{:keys [identity unreadable]} (settled/tree-reading "/w")]
      (is (nil? identity))
      (is (str/includes? unreadable "stale") "jj's refusal")
      (is (str/includes? unreadable "the files on disk could not be read either: jj workspace root exited 1")
          "and why its files were no answer either"))))

(deftest a-moved-tree-says-which-paths-moved
  ;; A tree that moved under a judge was recorded as two unequal hashes, which cannot tell a person
  ;; editing the live worktree from an agent the loop launched. The paths can.
  (let [[root _ work] (jj-repo!)]
    (try
      (let [before (settled/code-identity work)]
        (spit (str (fs/path work "a.clj")) "(ns a) (def x 1)")
        (spit (str (fs/path work "b.clj")) "(ns b)")
        (let [after (settled/code-identity work)]
          (is (= ["a.clj" "b.clj"] (settled/moved-paths before after)) "an edit and an addition")
          (is (= [] (settled/moved-paths after after)) "nothing moves between a tree and itself")
          (is (nil? (settled/moved-paths before "a-hash-never-listed"))
              "an identity whose listing is not held is unknown, never an empty move")))
      (finally (fs/delete-tree root)))))

(deftest a-subjects-grounds-are-the-elements-it-rests-on
  (let [b (model-baseline 1 one-path)]
    (is (= #{"canvas.a/agg"} (settled/grounds b b ["one-path"])))
    (is (nil? (settled/grounds {:format :baseline :load-bearing [c1]} {} ["c1"]))
        "a subject outside a model rests on the whole tree, which no element's identity answers")
    (is (nil? (settled/grounds b b ["one-path" "not-a-subject"])) "an id the record does not carry")))

(deftest a-moved-tree-keeps-the-identities-its-moves-did-not-touch
  ;; dd03c1: test files moved under the judge, and every confirmation it made was discarded,
  ;; though no confirmed subject's module had moved.
  (let [root (str (fs/create-temp-dir))]
    (try
      (spit (str (fs/path root "a.clj")) "(ns a)")
      (spit (str (fs/path root "b.clj")) "(ns b)")
      (let [listing {:status :listed
                     :elements [{:id "canvas.a/a" :sort :module :declaration "d1" :file "a.clj"}
                                {:id "canvas.a/b" :sort :module :declaration "d2" :file "b.clj"}]}
            ids     (settled/subject-identities listing root)]
        (spit (str (fs/path root "b.clj")) "(ns b) (def x 1)")
        (is (= (select-keys ids ["canvas.a/a"])
               (settled/held-identities ids listing root ["b.clj" "test/b_test.clj"] ["canvas"]))
            "the element whose file moved is dropped, the other kept")
        (is (= (select-keys ids ["canvas.a/a"])
               (settled/held-identities (select-keys ids ["canvas.a/a"]) listing root ["test/b_test.clj"] ["canvas"]))
            "a move outside every element's file keeps all it was handed")
        (is (nil? (settled/held-identities ids listing root ["canvas/a.clj"] ["canvas"]))
            "a declaration that moved can move any element, so nothing is kept")
        (is (nil? (settled/held-identities ids listing root nil ["canvas"]))
            "with what moved unknown, nothing is kept"))
      (finally (fs/delete-tree root)))))

;; ── Two readings, and what a reversal overturns ─────────────────────────────

(deftest a-subject-settles-on-its-second-consecutive-confirmation
  ;; One judge held and broke the same claim a round apart on text nobody touched, and a record
  ;; loop ended on the one clean reading between. A single confirmation is a sample.
  (let [once  (ledger :baselines [(baseline 1 c1)] :reviews [(review 2 1 :confirmed ["c1"])])
        twice (ledger :baselines [(baseline 1 c1)]
                      :reviews [(review 2 1 :confirmed ["c1"] :judged-by codex)
                                (review 4 1 :confirmed ["c1"] :judged-by claude)])]
    (is (= #{"c1"} (settled/single-readings [once] (baseline 5 c1) tree-a))
        "one reading is still put to the judge")
    (is (= #{} (settled/single-readings [twice] (baseline 5 c1) tree-a))
        "the second consecutive reading at the same key, by another judge, settles it")
    (testing "two confirmations by one judge are one judge's sample, taken twice"
      ;; Watched: a claim one judge confirmed in four rounds at one tree was refuted in the fifth on
      ;; a fact present from the first.
      (doseq [[a b] [[codex codex] [nil nil] [codex nil]]]
        (let [l (ledger :baselines [(baseline 1 c1)]
                        :reviews [(review 2 1 :confirmed ["c1"] :judged-by a)
                                  (review 4 1 :confirmed ["c1"] :judged-by b)])]
          (is (= #{"c1"} (settled/single-readings [l] (baseline 5 c1) tree-a)) (pr-str [a b])))))
    (testing "a stand-in asked in the other judge's place still pairs"
      (let [l (ledger :baselines [(baseline 1 c1)]
                      :reviews [(review 2 1 :confirmed ["c1"] :judged-by claude)
                                (review 4 1 :confirmed ["c1"] :judged-by {:reviewer :claude :instead-of :codex})])]
        (is (= #{} (settled/single-readings [l] (baseline 5 c1) tree-a))
            "with codex out of quota there is no other judge to ask, and refusing would re-read it until the quota lifts")))

    (testing "a finding between two confirmations ends the pair"
      (let [l (ledger :baselines [(baseline 1 c1)]
                      :reviews [(review 2 1 :confirmed ["c1"])
                                (review 3 1 :verdict :falsified :findings [{:claim-id "c1"}])
                                (review 4 1 :confirmed ["c1"])])]
        (is (= #{"c1"} (settled/single-readings [l] (baseline 5 c1) tree-a)))))
    (testing "an unchecked reading between two confirmations ends the pair"
      ;; Watched: a subject the judge said three times it could not check settled through the rounds
      ;; that happened to confirm it.
      (let [l (ledger :baselines [(baseline 1 c1)]
                      :reviews [(review 2 1 :confirmed ["c1"])
                                (review 3 1 :unchecked [{:id "c1" :reason "outside the repo"}])
                                (review 4 1 :confirmed ["c1"])])]
        (is (= #{"c1"} (settled/single-readings [l] (baseline 5 c1) tree-a))))
      (let [l (ledger :baselines [(baseline 1 c1)]
                      :reviews [(review 2 1 :confirmed ["c1"])
                                (review 3 1 :unchecked [{:id "c1" :reason "outside the repo"}])])]
        (is (= {} (settled/settled [l] (baseline 5 c1) tree-a))
            "nor does a confirmation stand once the reading after it could not check it")))
    (testing "a confirmation at another tree is no first reading here"
      (let [l (ledger :baselines [(baseline 1 c1)]
                      :reviews [(review 2 1 :confirmed ["c1"] :code-identity "tree-b")
                                (review 4 1 :confirmed ["c1"])])]
        (is (= #{"c1"} (settled/single-readings [l] (baseline 5 c1) tree-a)))))))

(deftest only-a-confirmation-that-says-where-it-read-counts
  (is (= #{"c1"} (settled/checked-confirmations
                  {:confirmed ["c1" "c2"] :checked-at {"c1" ["src/a.clj:1"]}}))))

(deftest an-earlier-runs-finding-is-what-a-confirmation-now-overturns
  (let [found (fn [n run] (review n 1 :verdict :falsified :run-id run
                                  :findings [{:claim-id "c1" :cites ["x"] :claim "a second path"}]))]
    (testing "the newest finding by another run, with whether the subject moved since"
      (let [l (ledger :baselines [(baseline 1 c1)] :reviews [(found 2 "old") (found 4 "older")])]
        (is (= {"c1" {:ws-id "ws-1" :seq 4 :restated? false
                      :finding {:claim-id "c1" :cites ["x"] :claim "a second path"}}}
               (settled/prior-findings [l] :baseline (baseline 5 c1) "now")))
        (is (true? (get-in (settled/prior-findings [l] :baseline (baseline 5 (assoc c1 :property "reworded")) "now")
                           ["c1" :restated?]))
            "restated, so the judge knows a confirmation is not a pure reversal")))
    (testing "this run's own findings reached its amender already, and are left out"
      (let [l (ledger :baselines [(baseline 1 c1)] :reviews [(found 2 "now")])]
        (is (= {} (settled/prior-findings [l] :baseline (baseline 5 c1) "now")))))))

(defn- design
  [seq-n breaks & claims]
  {:format :design :seq seq-n :shape "the design's own shape"
   :baseline {:seq 1 :relation :revisit :breaks breaks}
   :model {:claims (vec claims) :elements [{:id "m1" :sort :module :hides "summing order"}]}})

(defn- decision
  [seq-n design-seq & {:as over}]
  (merge {:format :design-decision :seq seq-n :design-seq design-seq :recommend :proceed
          :reason "ok" :code-identity "tree-a"}
         (when (:confirmed over) {:checked-at (read-at (:confirmed over))})
         over))

(deftest a-baseline-finding-is-no-prior-finding-against-its-designs-subject-of-the-same-id
  ;; A design's `shape` inherited a refutation of its baseline's `shape`, and confirming the
  ;; design's own recorded a false :overturns of a finding about a different record.
  (let [l (ledger :baselines [(baseline 1 c1)]
                  :reviews [(review 2 1 :verdict :falsified :run-id "old"
                                    :findings [{:claim-id "shape" :cites ["x"] :claim "wrong order"}])]
                  :designs [(design 3 [])])]
    (is (= {} (settled/prior-findings [l] :design (design 4 []) "now"))
        "a baseline review's finding is about the baseline, whatever id it shares")
    (is (contains? (settled/prior-findings [l] :baseline (baseline 5 c1) "now") "shape")
        "and it is still the last word against the baseline's own")))

(deftest a-finding-a-later-confirmation-answered-is-no-longer-prior
  ;; An answered finding shown again is a reversal the judge is asked to justify twice, and a
  ;; confirmation of it records an :overturns of something already overturned.
  (let [found (review 2 1 :verdict :falsified :run-id "old"
                      :findings [{:claim-id "c1" :cites ["x"] :claim "a second path"}])]
    (is (= {} (settled/prior-findings
               [(ledger :baselines [(baseline 1 c1)]
                        :reviews [found (review 3 1 :confirmed ["c1"] :run-id "later")])]
               :baseline (baseline 5 c1) "now")))
    (testing "a confirmation from a retracted record answers nothing"
      (is (contains? (settled/prior-findings
                      [(ledger :baselines [(baseline 1 c1) (baseline 4 c1)]
                               :reviews [found (review 6 4 :confirmed ["c1"] :run-id "later")]
                               :retractions [{:seq 7 :retracts {:seq 4}}])]
                      :baseline (baseline 8 c1) "now")
                     "c1")))
    (testing "a confirmation that says nowhere it read answers nothing"
      (is (contains? (settled/prior-findings
                      [(ledger :baselines [(baseline 1 c1)]
                               :reviews [found (review 3 1 :confirmed ["c1"] :checked-at {})])]
                      :baseline (baseline 5 c1) "now")
                     "c1")))
    (testing "a finding after the confirmation is prior again"
      (is (= 4 (get-in (settled/prior-findings
                        [(ledger :baselines [(baseline 1 c1)]
                                 :reviews [found (review 3 1 :confirmed ["c1"])
                                           (review 4 1 :verdict :falsified :run-id "old"
                                                   :findings [{:claim-id "c1" :cites ["y"] :claim "again"}])])]
                        :baseline (baseline 5 c1) "now")
                       ["c1" :seq]))))))

(deftest a-relation-honest-finding-is-restated-when-the-ids-place-under-breaks-moves
  ;; A :breaks-membership finding fixed by an amendment was shown as `reads the same now`, because
  ;; only the element was compared, and the judge re-reported it as instructed.
  (let [m1        {:id "m1" :sort :module :hides "summing order"}
        overclaim {:claim-id "m1" :check :relation-honest :cites ["[m1] Declared :breaks includes it"]
                   :claim "m1 stands, so listing it under :breaks claims too much"}
        found     (decision 4 3 :recommend :amend :run-id "old" :findings [overclaim])
        l         (fn [& ds] (ledger :designs [(design 3 ["m1"])] :decisions (into [found] ds)))]
    (is (true? (get-in (settled/prior-findings [(l)] :design (design 5 []) "now") ["m1" :restated?]))
        "the element reads the same, but :breaks no longer lists the id the finding was about")
    (is (false? (get-in (settled/prior-findings [(l)] :design (design 5 ["m1"]) "now") ["m1" :restated?])))
    (is (true? (get-in (settled/prior-findings [(l)] :design (assoc-in (design 5 ["m1"]) [:baseline :relation] :extends) "now")
                       ["m1" :restated?]))
        "the relation the record declares is part of the record")
    (testing "a later ruling the record's :breaks agrees with answers it"
      (is (= {} (settled/prior-findings
                 [(ledger :designs [(design 3 ["m1"]) (design 5 [])]
                          :decisions [found (decision 6 5 :relation-rulings [{:id "m1" :ruling :stands}])])]
                 :design (design 7 []) "now"))))
    (testing "a ruling :breaks contradicts, or a confirmation of the element, does not"
      (is (contains? (settled/prior-findings
                      [(l (decision 6 3 :relation-rulings [{:id "m1" :ruling :stands}]
                                    :confirmed ["m1"]))]
                      :design (design 7 ["m1"]) "now")
                     "m1")))))

;; Watched: repairs landed in an element the finding never cited (lane/establish.clj, entry 26 of
;; design-loop-365dbd06), and the confirmations after them counted as judges disagreeing.
(deftest a-finding-is-restated-when-anything-in-the-record-is
  (let [restated? (fn [cites now]
                    (get-in (settled/prior-findings
                             [(ledger :designs [(design 3 [] c1)]
                                      :decisions [(decision 4 3 :run-id "old"
                                                            :findings [{:claim-id "c1" :cites cites :claim "y"}])])]
                             :design now "now")
                            ["c1" :restated?]))]
    (is (true? (restated? ["across-shape#1"] (assoc (design 5 [] c1) :shape "another shape"))))
    (is (true? (restated? ["Goal: 'the shape of each record is kept'"]
                          (assoc-in (design 5 [] c1) [:model :elements 0 :hides] "reworded")))
        "a repair in an element the finding never cited is a repair")
    (is (true? (restated? ["c1#1"] (design 5 ["b1"] c1))) "a moved :breaks is a moved record")
    (is (false? (restated? ["c1#1"] (design 5 [] c1))) "a byte-identical record is the judges disagreeing")))

;; Watched: design-loop-2ca20fd6 entry 5 filed `:breaks does not match` under the design claim it
;; was read beside, citing the baseline id; a ruling on that id agreeing with the amended :breaks
;; left it shown as a reversal two rounds running.
(deftest a-relation-honest-finding-is-answered-by-rulings-on-the-baseline-ids-it-cites
  (let [omitted {:claim-id "c1" :check :relation-honest
                 :cites ["[b1] 'a label for a click'" "c1#1 requires the chosen label"]
                 :claim ":breaks does not match the per-id rulings — ruled breaks, absent from :breaks: b1"}
        found   (decision 4 3 :recommend :amend :run-id "old" :findings [omitted])
        prior   (fn [ruling breaks]
                  (settled/prior-findings
                   [(ledger :designs [(design 3 [] c1) (design 5 breaks c1)]
                            :decisions [found (decision 6 5 :relation-rulings [{:id "b1" :ruling ruling}])])]
                   :design (design 7 breaks c1) "now"))]
    (is (= {} (prior :breaks ["b1"])) "ruled breaks, and :breaks now lists it")
    (is (contains? (prior :breaks []) "c1") "ruled breaks, and :breaks still omits it")
    (is (contains? (settled/prior-findings
                    [(ledger :designs [(design 3 [] c1) (design 5 ["b1"] c1)]
                             :decisions [found (decision 6 5 :relation-rulings [{:id "b2" :ruling :stands}])])]
                    :design (design 7 ["b1"] c1) "now")
                   "c1")
        "a ruling on an id the finding does not cite answers nothing")))

(deftest a-finding-whose-words-stand-is-answered-by-a-moved-intent-or-a-persons-answer
  ;; Watched: overturns citing a restated intent and the person's answers were counted as judges
  ;; disagreeing on the same words.
  (let [on     (fn [intent d] (assoc d :intent {:seq intent}))
        found  (decision 4 3 :run-id "old" :findings [{:claim-id "c1" :cites ["x"] :claim "y"}])
        l      (ledger :designs [(on 1 (design 3 [] c1))] :decisions [found])
        prior  (fn [ls d & [answers]]
                 (get (settled/prior-findings ls :design d "now" (or answers {})) "c1"))
        same   (on 1 (design 9 [] c1))]
    (is (= [false nil] ((juxt :restated? :answered?) (prior [l] same))) "nothing moved: a reversal")
    (is (= [false true] ((juxt :restated? :answered?) (prior [l] (on 7 (design 9 [] c1))))))
    (is (true? (:answered? (prior [l] same {"ws-1" [2 6]}))))
    (is (nil? (:answered? (prior [l] same {"ws-1" [2]}))) "an answer before the finding is not one to it")
    (is (nil? (:answered? (prior [l] same {"ws-2" [6]}))) "a seq says nothing about another ledger")
    (is (= [true nil] ((juxt :restated? :answered?)
                       (prior [l] (on 7 (design 9 [] (assoc c1 :property "reworded"))))))
        "restated words are a repair, whatever else moved")
    (is (nil? (:answered? (prior [(ledger :designs [same]) (assoc l :ws-id "parent")]
                                 (on 7 (design 9 [] c1)))))
        "a parent's intent is numbered on the parent's ledger")))

(deftest a-standing-confirmation-names-the-run-that-made-it
  ;; A second reading pairs with a confirmation that is often another run's, and the pairing is
  ;; worth recording with that run — which only the judgement carries.
  (let [l (ledger :baselines [(baseline 1 c1)]
                  :reviews [(review 2 1 :confirmed ["c1"] :run-id "baseline-loop-first")])]
    (is (= {"c1" {:ws-id "ws-1" :seq 2 :run-id "baseline-loop-first"}}
           (settled/settled [l] (baseline 3 c1) tree-a)))
    (is (= {"c1" (by 2)}
           (settled/settled [(ledger :baselines [(baseline 1 c1)] :reviews [(review 2 1 :confirmed ["c1"])])]
                            (baseline 3 c1) tree-a))
        "and a judgement with no run, appended by hand, names none")))

(deftest an-owed-ruling-between-two-confirmations-ends-the-pair
  ;; Watched: holds, owed, holds at one tree settled as two consecutive confirmations, although the
  ;; judge in the middle said the claim was not yet true of the tree.
  (let [l (ledger :designs [(design 1 [] c1)]
                  :decisions [(decision 2 1 :confirmed ["c1"] :judged-by codex)
                              (decision 3 1 :owed ["c1"] :judged-by claude)
                              (decision 4 1 :confirmed ["c1"] :judged-by claude)])]
    (is (= #{"c1"} (settled/single-readings [l] (design 5 [] c1) tree-a)))
    (is (= {} (settled/settled [(update l :decisions pop)] (design 5 [] c1) tree-a))
        "and a confirmation does not stand once the reading after it held the claim owed")))

(defn- owing
  "A decision holding c1 :owed, with where it read that."
  [seq-n design-seq & {:as over}]
  (merge (decision seq-n design-seq :owed ["c1"] :owed-at {"c1" ["src/a.clj:1"]}) over))

(deftest an-owed-reading-stands-to-be-paired-and-never-settles
  ;; An interrupted design loop on an unbuilt design holds every claim owed, and its first reading
  ;; has to be there for another run's judge to pair with.
  (let [d    (design 5 [] c1)
        at   (fn [& js] (ledger :designs [(design 1 [] c1)] :decisions js))
        owed (fn [l] (settled/owed-readings [l] d tree-a d))
        one  (at (owing 2 1 :run-id "dead" :judged-by codex))]
    (is (= {"c1" {:ws-id "ws-1" :seq 2 :run-id "dead" :judged-by codex :first-reading true}} (owed one)))
    (testing "two independent owed readings are a pair, and still settle nothing"
      (let [l (at (owing 2 1 :judged-by codex) (owing 3 1 :judged-by claude))]
        (is (= {"c1" {:ws-id "ws-1" :seq 3 :judged-by claude}} (owed l)))
        (is (= {} (settled/settled [l] d tree-a)))))
    (testing "one judge twice is still a first reading"
      (is (true? (get-in (owed (at (owing 2 1 :judged-by codex) (owing 3 1 :judged-by codex)))
                         ["c1" :first-reading]))))
    (testing "a later finding, or an unchecked reading a tool failing or no reason left, leaves nothing to pair with"
      (is (= {} (owed (at (owing 2 1) (decision 3 1 :findings [{:claim-id "c1"}])))))
      (is (= {} (owed (at (owing 2 1) (decision 3 1 :unchecked [{:id "c1" :reason "r" :tool-failure true}])))))
      (is (= {} (owed (at (owing 2 1) (decision 3 1 :unchecked [{:id "c1" :reason ""}]))))))
    (testing "nor does one at another tree, citing nothing, over reworded text or a retracted record"
      (is (= {} (owed (at (owing 2 1 :code-identity "tree-b")))))
      (is (= {} (owed (at (owing 2 1 :owed-at {})))))
      (is (= {} (let [d (design 5 [] (assoc c1 :property "reworded"))]
                  (settled/owed-readings [one] d tree-a d))))
      (is (= {} (owed (assoc one :retractions [{:seq 4 :retracts {:seq 1}}])))))))

(deftest a-design-claim-left-unchecked-for-a-reason-pairs-with-an-owed-ruling
  ;; Watched (design-loop-9998c8bd): a claim only the deployed change can show was left unchecked
  ;; by one reviewer and ruled owed by the other, alternately, for six rounds, and never paired.
  (let [d     (design 5 [] c1)
        at    (fn [& js] (ledger :designs [(design 1 [] c1)] :decisions js))
        owed  (fn [l] (settled/owed-readings [l] d tree-a d))
        shrug (fn [n who] (decision n 1 :judged-by who
                                    :unchecked [{:id "c1" :reason "only the deployed service shows it"}]))
        first? (fn [l] (get-in (owed l) ["c1" :first-reading]))]
    (is (= {"c1" {:ws-id "ws-1" :seq 2 :judged-by codex :unchecked true :first-reading true}}
           (owed (at (shrug 2 codex))))
        "it stands to be paired, marked as the unchecked reading it is")
    (testing "after an independent owed ruling or one like it, it is the second reading"
      (is (nil? (first? (at (owing 2 1 :judged-by claude) (shrug 3 codex)))))
      (is (nil? (first? (at (shrug 2 claude) (shrug 3 codex))))))
    (testing "and an owed ruling after it is the second reading"
      (is (nil? (first? (at (shrug 2 codex) (owing 3 1 :judged-by claude))))))
    (testing "but not after a confirmation, nor by the same judge"
      (is (true? (first? (at (decision 2 1 :confirmed ["c1"] :checked-at {"c1" ["src/a.clj:1"]}
                                       :judged-by claude)
                             (shrug 3 codex)))))
      (is (true? (first? (at (owing 2 1 :judged-by codex) (shrug 3 codex))))))
    (testing "and it settles nothing"
      (is (= {} (settled/settled [(at (owing 2 1 :judged-by claude) (shrug 3 codex))] d tree-a))))))

(deftest an-owed-ruling-answers-an-earlier-runs-finding
  ;; Watched: four judges held the same claims owed, and each was shown the same five findings
  ;; another run had made and asked to justify reversing them again.
  (let [found (decision 2 1 :run-id "old" :findings [{:claim-id "c1" :cites ["x"] :claim "y"}])
        prior (fn [j] (settled/prior-findings [(ledger :designs [(design 1 [] c1)] :decisions [found j])]
                                              :design (design 5 [] c1) "now"))]
    (is (= {} (prior (owing 3 1 :run-id "now"))))
    (is (contains? (prior (owing 3 1 :run-id "now" :owed-at {})) "c1")
        "one that says nowhere it read answers nothing")))

(deftest the-same-subjects-are-ones-the-judgement-kept-and-nothing-moved
  (let [j {:subject-identities {"a" "1"}}]
    (is (settled/same-subjects? {:subject-identities {"a" "1" "b" "2"}} j))
    (is (not (settled/same-subjects? {:subject-identities {"a" "2"}} j)))
    (is (not (settled/same-subjects? {:subject-identities {}} j)))
    (is (not (settled/same-subjects? {:subject-identities {"a" "1"}} {})) "none kept is not none moved")))

(deftest a-second-reading-is-independent-only-when-asked-of-another-judge
  (is (settled/independent? codex claude))
  (is (not (settled/independent? codex codex)))
  (is (settled/independent? claude {:reviewer :claude :instead-of :codex})
      "asked of codex, answered by its stand-in: there was no third judge to ask")
  (is (not (settled/independent? nil claude)) "a reading nobody can attribute pairs with nothing")
  (is (not (settled/independent? codex nil))))
