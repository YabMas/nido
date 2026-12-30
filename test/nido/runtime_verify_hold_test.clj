(ns nido.runtime-verify-hold-test
  "dev/runtime/hold.sh: a brian that did not come up holds verify-sessions.sh only where D6_HOLD says so, for a
   bounded time in all, and goes on by the word it is given."
  (:require [babashka.fs :as fs]
            [babashka.process :as process]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- held
  "What `script`, run after hold.sh is read, prints with `env`; `d`/decl holds a declaration."
  [d env script]
  (fs/create-dirs (fs/path d "decl"))
  (spit (str (fs/path d "decl" "session.edn")) "{}")
  (let [r (process/sh {:extra-env env} "sh" "-euc" (str ". ./dev/runtime/hold.sh\n" script))]
    (is (= 0 (:exit r)) (:err r))
    (:out r)))

(deftest a-failed-brian-is-held-only-where-it-is-asked-for
  (fs/with-temp-dir [d {}]
    (is (= "go-on\n" (held d {} (str "hold 'it broke' " d "/decl; echo $HELD"))) "at once, and nothing said")
    (is (= ["decl"] (map fs/file-name (fs/list-dir d))))))

(deftest a-hold-ends-by-the-word-given-and-its-time-is-one-for-all
  (fs/with-temp-dir [d {}]
    (let [h   (str (fs/path d "hold"))
          env {"D6_HOLD" h "D6_HOLD_FOR" "60"}]
      (doseq [word ["again" "go-on" "end"]]
        (testing word
          (let [out (held d env (str "( while [ ! -e " h "/held ]; do sleep 0.1; done; cat " h "/held; ls " h "/declaration; : > " h "/" word " ) &\n"
                                     "hold 'the up\nbroke' " d "/decl; echo \"[$HELD]\"; ls " h))]
            (is (re-find #"(?m)^HELD \d\d:\d\d:\d\d UTC, for (60|59)s at most: the up broke$" out) "one line says what failed")
            (is (str/includes? out "\nsession.edn\n") "the declaration lies there to be changed")
            (is (str/ends-with? out (str ": " word " (the word given)\n[" word "]\ndeclaration\n")) out))))
      (testing "a changed declaration is not written over, and a word left from before ends nothing"
        (spit (str h "/declaration/session.edn") "{:changed 1}")
        (spit (str h "/end") "")
        (let [out (held d (assoc env "D6_HOLD_FOR" "2") (str "hold x " d "/decl; echo \"[$HELD]\"; hold y " d "/decl; echo \"[$HELD]\""))]
          (is (= "{:changed 1}" (slurp (str h "/declaration/session.edn"))))
          (is (re-find #"go-on \(its time was over\)\n\[go-on\]\n  \| not held: the time for it is over\n\[go-on\]\n$" out) out)))
      (testing "nothing goes on while the clutch is searched"
        (is (re-find #"searched\n.*HELD NO MORE"
                     (held d env (str ": > " h "/searching; ( while [ ! -e " h "/held ]; do sleep 0.1; done; : > " h "/end; sleep 3; echo searched; rm " h "/searching ) &\n"
                                      "hold x " d "/decl")))))
      (testing "but a search that was killed holds nothing for ever"
        (is (str/includes? (held d (assoc env "D6_SEARCH_FOR" "2")
                                 (str ": > " h "/searching; ( while [ ! -e " h "/held ]; do sleep 0.1; done; : > " h "/end ) &\nhold x " d "/decl"))
                           "not waited for any longer"))))))
