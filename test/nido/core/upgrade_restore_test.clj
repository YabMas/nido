(ns nido.core.upgrade-restore-test
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [nido.core.release :as release]))

(defn- home! [old?]
  (let [home (str (fs/create-temp-dir {:prefix "restore"}))
        from (str (fs/create-temp-dir {:prefix "from"}))
        ps   (release/paths home)]
    (spit (str (fs/path from "deps.edn")) "{}")
    (fs/create-dirs (:core ps))
    (when old?
      (fs/create-sym-link (:current ps) (release/install-release! ps from "r1" nil)))
    {:home home :from from :ps ps}))

(defn- upgrade! [{:keys [home from]} restored overrides]
  (release/upgrade! (merge {:home home :from-dir from :rev "r2" :timeout-ms 10
                            :stop! (fn []) :start! (fn []) :rebuild! (fn [_])
                            :start-others! (constantly nil)
                            :restore-others! (fn [] (reset! restored true) nil)}
                           overrides)))

(deftest a-check-that-throws-still-puts-the-others-back
  (let [h (home! true) restored (atom false)
        r (with-redefs [release/serving? (fn [& _] (throw (ex-info "api namespace failed to load" {})))]
            (upgrade! h restored {}))]
    (is @restored "the intake host and the dashboard are put back")
    (is (= "r1" (:unrestored r)) (pr-str r))
    (is (str/includes? (:why r) "checking that the previous core serves failed") (pr-str r))))

(deftest with-no-previous-release-the-others-are-still-put-back
  (let [{:keys [ps] :as h} (home! false) restored (atom false)
        r (with-redefs [release/serving? (constantly true)]
            (upgrade! h restored {:start-others! (constantly "the dashboard did not serve")}))]
    (is @restored "the intake host and the dashboard are put back")
    (is (contains? r :unrestored) (pr-str r))
    (is (nil? (:unrestored r)))
    (is (str/includes? (:why r) "no previous release for the core to serve as") (pr-str r))
    (is (not (fs/exists? (:current ps))) "current no longer names the failed release")))
