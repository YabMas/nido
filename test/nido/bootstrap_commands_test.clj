(ns nido.bootstrap-commands-test
  "A command that mounts the runtime's socket is root on its host, so what it runs is named by content
   id: a CI build can move any tag."
  (:require [babashka.fs :as fs]
            [babashka.process]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [tasks.nido-container :as c]))

(defn- bootstrap-image [& args]
  (apply @(requiring-resolve 'nido.platform.runtime/bootstrap-image) args))

(def ^:private takes-a-value #{"-v" "-e" "-u" "-w" "--name" "--label" "--network" "--mount" "--entrypoint"})

(defn- image-run
  "The image a `docker run` command's text names: its first word that is no option nor one's value."
  [cmd]
  (loop [[w & ws :as all] (rest (drop-while #(not= "run" %) (re-seq #"(?:\"[^\"]*\"|[^\s\"])+" (str/replace cmd #"\\+n?\s" " "))))]
    (cond (empty? all) nil
          (takes-a-value w) (recur (rest ws))
          (str/starts-with? w "-") (recur ws)
          :else (str/replace w "\"" ""))))

(defn- socket-runs [text]
  (->> (re-seq #"docker run(?:[^\n`]|\\\n)*" text)
       (filter #(str/includes? % "docker.sock"))))

(def ^:private by-id
  "What a shell name of the recipe's may be set from: a content id, never a tag."
  {"$R" #"\bR=\$\(cat \"\$X-image\"( 2>/dev/null)?\)"
   "$I" #"\bI=\$\((docker inspect -f '\{\{\.Image\}\}' \"nido-\$\{?n(:\?)?\}?-core\"|cat \"\$(\{X:\?\}|X)-back/image\")\)"})

(deftest no-command-with-the-runtimes-socket-names-an-image-by-tag
  (let [doc   (str/join "\n" (map slurp ["CLAUDE.md" "docs/reference/cutover.md" "docs/reference/runtime.md"]))
        help  (:message (try (with-redefs [nido.platform.enclosure.container/runtime? (constantly false)
                                           tasks.nido-container/fail! (fn [& m] (throw (ex-info (str/join " " m) {})))]
                               (c/up ":clutch" "c"))
                             (catch clojure.lang.ExceptionInfo e {:message (ex-message e)})))
        texts (into {"CLAUDE.md" (slurp "CLAUDE.md") "the verbs' help" help}
                    (map (juxt str (comp slurp str)))
                    (concat ["README.md" "bb.edn"] (fs/glob "src" "**.clj") (fs/glob "docs" "**.md")))]
    (is (< 5 (count (socket-runs doc))) "the recipe's commands are read")
    (is (= 1 (count (socket-runs help))) "and the help's")
    (doseq [[f t] texts, cmd (socket-runs t) :let [img (image-run cmd)]]
      (is (or (contains? by-id img) (re-find #"^sha256:" (str img))) (str f ": " img " in " cmd)))
    (doseq [[n from] by-id, l (str/split-lines doc)
            set (re-seq (re-pattern (str "(?<![\\w-])" (subs n 1) "=\\S.*")) l)]
      (is (re-find from set) (str n " is set from a content id: " set)))))

(deftest a-bootstrap-verb-starts-from-a-content-id-or-the-image-it-runs-in
  (let [id    (str "sha256:" (str/join (repeat 64 "a")))
        asked (atom [])
        call  (fn [argv _] (swap! asked conj argv) {:exit 0 :out (str id "\n")})]
    (is (= id (bootstrap-image call id "h")))
    (is (= [] @asked) "a named id is taken as it is")
    (is (= id (bootstrap-image call nil "h")))
    (is (= ["inspect" "--type" "container" "-f" "{{.Image}}" "h"] (vec (rest (first @asked)))) "else the image of its own container")
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"may have moved that tag" (bootstrap-image call "nido:abc" "h")))
    (testing "an unread container is refused, never read as a tag"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"could not be read" (bootstrap-image (fn [_ _] {:exit 1 :err "no such"}) nil "h")))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"could not be read" (bootstrap-image (fn [_ _] {:exit 0 :out "nido:abc"}) nil "h"))))))

(deftest every-script-of-the-runtime-parses-under-the-hosts-sh
  ;; round 13, 8: macOS's /bin/sh is bash 3.2, which refuses what a newer shell reads
  (let [scripts (map str (fs/glob "dev/runtime" "**.sh"))]
    (is (< 10 (count scripts)))
    (when (fs/exists? "/bin/sh")
      (doseq [f scripts :let [{:keys [exit err]} (babashka.process/sh "/bin/sh" "-n" f)]]
        (is (= 0 exit) (str f ": " err))))))

(deftest a-probe-that-makes-a-bounded-call-says-what-enclosure-it-runs-in
  ;; round 13, 21: in none, every bounded call is refused, and a step that expects a refusal passes
  ;; having shown nothing
  (let [probes (for [f (map str (fs/glob "dev/runtime" "**.sh"))
                     p (rest (str/split (str/replace (slurp f) #"(?m)^\s*#.*$" "") #"(?=docker (?:run|exec) )"))
                     :when (re-find #"\b(?:l|launch)/call!" p)]
                 [f p])]
    (is (<= 2 (count probes)))
    (doseq [[f p] probes]
      (is (str/includes? p "-e NIDO_ENCLOSURE=") (str f ": " (first (str/split-lines p)))))))

(deftest the-build-hands-on-the-id-it-reported-and-no-other
  (fs/with-temp-dir [d {}]
    (let [f  (str (fs/path d "image")) id (str "sha256:" (str/join (repeat 64 "b")))]
      (spit f "an earlier build's")
      (with-redefs [nido.platform.enclosure.container/runtime? (constantly true)
                    tasks.nido-container/build-images! (fn [& _] (is (not (fs/exists? f)) "the earlier one is gone first") {:id id})]
        (c/image-build ":id-file" f ":commit" "x"))
      (is (= id (str/trim (slurp f)))))))
