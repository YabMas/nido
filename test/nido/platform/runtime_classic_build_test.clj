(ns nido.platform.runtime-classic-build-test
  "The classic builder sets none of BuildKit's platform arguments; `classic-build!` passes them as
   the base image's own platform (r5-sessions I2)."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.platform.core :as core]
            [nido.platform.enclosure.container :as container]
            [nido.platform.runtime :as runtime]))

(def ^:private base (str "sha256:" (apply str (repeat 64 "a"))))
(def ^:private built (str "sha256:" (apply str (repeat 64 "b"))))

(defn- fake-call [platform calls]
  (fn [argv _]
    (swap! calls conj argv)
    (cond
      (some #{"inspect"} argv) {:exit 0 :out (str platform "\n")}
      (some #{"build"} argv)   {:exit 0 :out (str built "\n")})))

(deftest a-classic-build-is-told-its-target-platform
  (testing "an arm64 base: TARGETARCH is arm64, so an arch-aware Dockerfile picks arm64 tools"
    (let [calls (atom [])
          id    (runtime/classic-build! (fake-call "linux/arm64/v8" calls)
                                        {:dockerfile "/d/session.Dockerfile" :context "/d" :base base})
          b     (some #(when (some #{"build"} %) %) @calls)
          args  (into {} (keep (fn [[a v]] (when (= "--build-arg" a) (str/split v #"=" 2))))
                      (partition 2 1 b))]
      (is (= built id))
      (is (= base (get args "BASE")))
      (is (= "arm64" (get args "TARGETARCH")))
      (is (= "linux" (get args "TARGETOS")))
      (is (= "linux/arm64/v8" (get args "TARGETPLATFORM")))
      (is (= "/d" (last b)) "the context stays last")))
  (testing "an amd64 base"
    (let [calls (atom [])]
      (runtime/classic-build! (fake-call "linux/amd64/" calls) {:dockerfile "f" :context "c" :base base})
      (let [b (some #(when (some #{"build"} %) %) @calls)]
        (is (some #{"TARGETARCH=amd64"} b))
        (is (some #{"TARGETPLATFORM=linux/amd64"} b)))))
  (testing "a platform that cannot be read passes none, rather than a wrong one"
    (is (= [] (runtime/platform-args "")))
    (is (= [] (runtime/platform-args nil)))))

(deftest a-failed-build-says-what-the-step-printed-not-only-its-command
  (let [err (str "Step 6/9 : RUN npm install\n ---> Running in 04e980167fc5\n"
                 "\u001b[91mnpm error the cause\n\u001b[0m\n"
                 "The command '/bin/sh -c " (apply str (repeat 400 "x")) "' returned a non-zero code: 1\n")
        call (fn [argv _] (if (some #{"build"} argv) {:exit 1 :out "" :err err} {:exit 0 :out "linux/arm64/\n"}))
        why (with-redefs [container/runtime? (constantly false)]
              (try (runtime/classic-build! call {:dockerfile "/d/session.Dockerfile" :context "/d" :base base})
                   (catch Exception e (ex-message e))))]
    (is (str/includes? why "/ npm error the cause / "))
    (is (str/ends-with? why "returned a non-zero code: 1"))
    (is (not (str/includes? why "\u001b")))
    (is (< (count why) 700))))

(deftest a-failed-build-leaves-all-it-printed-on-the-clutch-s-volume
  (let [root (str (fs/create-temp-dir {:prefix "nido-build-log"}))
        fail (fn [argv _] (if (some #{"build"} argv)
                            {:exit 1 :out "Step 1/2 : FROM x\n" :err "first cause\nlast line"}
                            {:exit 0 :out "linux/arm64/\n"}))
        why  (fn [] (try (runtime/classic-build! fail {:dockerfile "/d/session.Dockerfile" :context "/d" :base base})
                         (catch Exception e (ex-message e))))]
    (try
      (with-redefs [core/nido-root (constantly root)]
        (with-redefs [container/runtime? (constantly false)]
          (is (str/ends-with? (why) "last line") "outside the runtime nothing is kept")
          (is (not (fs/exists? (fs/path root "runtime")))))
        (with-redefs [container/runtime? (constantly true)]
          (let [log (second (re-find #"all it printed: (\S+)" (why)))]
            (is (str/starts-with? log root))
            (is (str/includes? (slurp log) "Step 1/2 : FROM x"))
            (is (str/includes? (slurp log) "first cause")))
          (dotimes [_ 25] (runtime/keep-build-log! "f" {:exit 1}))
          (is (<= (count (fs/list-dir (fs/path root "runtime" "builds"))) 20) "the newest are kept")))
      (finally (fs/delete-tree root)))))
