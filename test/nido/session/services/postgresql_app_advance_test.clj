(ns nido.session.services.postgresql-app-advance-test
  "`ready-shared-for-app!`: the advance every app start on a running runtime makes first. A
   :shared runtime's cluster is readied with the opts the :postgresql service's own start passes
   (`one-derivation-of-shared-ready-opts`); any other runtime is left untouched
   (`private-runtimes-not-advanced`)."
  (:require
   [nido.platform.launch]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.core :as core]
   [nido.session.engine :as engine]
   [nido.session.service :as service]
   [nido.session.services.postgresql :as pg]
   [nido.session.shared-pg :as shared]))

(def ^:private shared-def
  {:type :postgresql :name :pg :mode :shared :db-name "brian" :db-user "owner"
   :schema "brian" :app-db-user "brian_app" :max-connections 900 :session-connections 45})

(defn- runtime [pg-def]
  {:instance-id    "brian--a"
   :project-name   "brian"
   :project-dir    "/tmp/wt"
   :service-defs   (cond-> [{:type :process :name :repl} {:type :eval :name :app}]
                     pg-def (conj pg-def))
   :service-states {:pg {:mode (:mode pg-def)}}})

(deftest an-app-start-advances-a-shared-runtime-with-the-opts-its-service-start-passes
  (let [readied (atom [])]
    (with-redefs [shared/admit!              (fn [& _] {:admitted {}})
                  shared/ensure-ready!       (fn [p opts] (swap! readied conj [p opts]) {:port 7450})
                  engine/source-project-root (fn [dir] (str "/src-of" dir))
                  core/log-step              (constantly nil)]
      (service/start-service! shared-def
                              {:session {:project-name "brian" :instance-id "brian--a"
                                         :project-dir "/tmp/wt"}}
                              {})
      (pg/ready-shared-for-app! (runtime shared-def))
      (let [[at-service at-app] @readied]
        (is (= 2 (count @readied)))
        (is (= at-service at-app) "the two cannot advance the cluster differently")
        (is (= ["brian" {:db-name "brian" :owner-user "owner" :schema "brian"
                         :app-user "brian_app" :source-repo "/src-of/tmp/wt"
                         :max-connections 900}]
               at-app))))))

(deftest a-failed-advance-is-thrown-to-the-app-start
  (with-redefs [shared/ensure-ready!       (fn [& _] (throw (ex-info "Advancing shared cluster failed applying V234__add_foo.sql" {})))
                engine/source-project-root (fn [_] "/x")]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Advancing shared cluster failed"
                          (pg/ready-shared-for-app! (runtime shared-def))))))

(deftest a-private-runtime-is-not-advanced
  (let [touched (atom [])
        touch   (fn [k] (fn [& _] (swap! touched conj k) (throw (ex-info (str "touched " k) {}))))]
    (with-redefs [shared/ensure-ready!       (touch :ensure-ready)
                  shared/ensure-up!          (touch :ensure-up)
                  shared/with-lock           (touch :lock)
                  engine/source-project-root (touch :source-repo)
                  nido.platform.launch/sh!   (touch :shell)]
      (doseq [[label rt] [[":clone" (runtime (assoc shared-def :mode :clone))]
                          [":isolated" (runtime (assoc shared-def :mode :isolated))]
                          ["no :mode (the :clone default)" (runtime (dissoc shared-def :mode))]
                          ["no :postgresql service" (runtime nil)]]]
        (testing label
          (is (nil? (pg/ready-shared-for-app! rt)))))
      (is (empty? @touched) "no cluster, no shared lock, no jj, no psql"))))

(deftest a-templated-definition-is-advanced-as-its-start-resolved-it
  ;; The runtime's start substitutes a definition before the service reads it and records it as
  ;; declared; an app start must resolve the recorded one the same way, or it advances a
  ;; database literally named by its template.
  (let [readied (atom [])
        templ   (assoc shared-def :db-name "{{session.project-name}}")
        ctx     {:session {:project-name "brian" :instance-id "brian--a" :project-dir "/tmp/wt"}}]
    (with-redefs [shared/admit!              (fn [& _] {:admitted {}})
                  shared/ensure-ready!       (fn [p opts] (swap! readied conj [p opts]) {:port 7450})
                  engine/source-project-root (fn [dir] (str "/src-of" dir))
                  core/log-step              (constantly nil)]
      (let [started (#'engine/start-each! ctx [templ] {})]
        (pg/ready-shared-for-app! (assoc (runtime nil)
                                         :service-defs   (:service-defs started)
                                         :service-states (:service-states started)
                                         :context        (:ctx started))))
      (let [[at-service at-app] @readied]
        (is (= 2 (count @readied)))
        (is (= "brian" (:db-name (second at-service))))
        (is (= at-service at-app) "the app start advances the database the start readied")))))
