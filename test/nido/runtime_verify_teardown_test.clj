(ns nido.runtime-verify-teardown-test
  "What the clearing of a scratch clutch in dev/runtime/verify-*.sh removes: its own clutch's, by exact
   name or label, never another's whose name begins with its own. Each script's own function, over a
   stand-in `docker` that keeps names and labels in files and filters as Docker does."
  (:require [babashka.fs :as fs]
            [babashka.process :as process]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private stand-in
  "#!/usr/bin/env python3
import os, re, sys
d = os.environ['STATE']; a = sys.argv[1:]
def rows(k): return [l.rstrip('\\n').split('\\t') for l in open(f'{d}/{k}')]   # name, label
def keep(k, name): r = [x for x in rows(k) if x[0] != name]; open(f'{d}/{k}', 'w').write(''.join('\\t'.join(x) + '\\n' for x in r))
def listed(k):
    fs = [a[i + 1] for i, x in enumerate(a) if x == '--filter']
    for n, l in rows(k):
        if all((f[6:] == l) if f.startswith('label=') else re.search(f[5:], ('/' if k == 'containers' else '') + n) for f in fs): print(n)
kind = {'volume': 'volumes', 'network': 'networks'}.get(a[0], 'containers')
verb = a[1] if a[0] in ('volume', 'network') else a[0]
if verb in ('ps', 'ls'): listed(kind)
elif verb == 'rm':
    for n in [x for x in a[a.index('rm') + 1:] if not x.startswith('-')]: keep(kind, n)
else: sys.exit('stand-in docker: ' + repr(a))
")

(defn- cleared
  "What is left of `rows`, {kind [[name label] …]}, once `script`'s function `f` cleared clutch build-c, beside
   the functions the script reads from files of its own."
  [script f rows]
  (let [d (str (fs/create-temp-dir))
        text (slurp (str "dev/runtime/" script))
        from (str/index-of text (str "\n" f "() {"))
        body (subs text from (+ 3 (str/index-of text "\n}\n" from)))
        read (apply str (map #(str ". ./" (second %) "\n") (re-seq #"(?m)^\. \"\$_tr/([^\"]+)\"" text)))]
    (try
      (fs/create-dirs (fs/path d "bin"))
      (spit (str d "/bin/docker") stand-in)
      (fs/set-posix-file-permissions (fs/path d "bin" "docker") "rwxr-xr-x")
      (doseq [[k rs] rows] (spit (str d "/" (name k)) (apply str (map #(str (str/join "\t" %) "\n") rs))))
      (let [r (process/sh {:extra-env {"PATH" (str d "/bin:" (System/getenv "PATH")) "STATE" d}}
                          "sh" "-euc" (str "C=build-c; P=nido-$C\n" read body f))]
        (is (= 0 (:exit r)) (:err r)))
      (into {} (for [k (keys rows)]
                 [k (mapv #(first (str/split % #"\t")) (remove str/blank? (str/split-lines (slurp (str d "/" (name k))))))]))
      (finally (fs/delete-tree d)))))

(deftest a-scratch-clutch-is-cleared-never-one-its-name-begins
  (doseq [[script f more] [["verify-clutch.sh" "clear_clutch" {:containers [["nido-build-c-desk" ""]]}]
                           ["verify-sessions.sh" "clear_clutch"]
                           ["verify-signer.sh" "clear_all"]
                           ["verify-verbs.sh" "clear_clutch" {:containers [["nido-build-c-git" ""]]}]
                           ;; its agents run as a clutch of their own, nido-build-c-agent, beside a model of theirs
                           ["verify-review.sh" "clear_clutch"
                            {:containers [["nido-build-c-judge-model" ""] ["nido-build-c-agent-model" ""]
                                          ["nido-ctr-1" "nido.clutch=nido-build-c-agent"]]
                             :volumes    [["nido-build-c-agent-code" ""] ["nido-nido-build-c-agent-signer" ""]]
                             :networks   [["nido-build-c-agent-net" ""]]}]]
          :let [others {:containers [["nido-build-c-2-core" "nido.clutch=build-c-2"] ["nido-build-c-2-gate" ""]
                                     ["nido-build-c-2-signer" ""] ["nido-build-c-2-judge-model" ""]
                                     ["nido-build-c-2-agent-model" ""] ["nido-ctr-2" "nido.clutch=nido-build-c-2-agent"]
                                     ["nido-build-c-agent-2-model" ""] ["nido-ctr-3" "nido.clutch=nido-build-c-agent-2"]]
                        :volumes    [["nido-build-c-2-code" ""] ["nido-machine" ""] ["nido-build-c-2-agent-code" ""]
                                     ["nido-nido-build-c-2-agent-signer" ""] ["nido-build-c-agent-2-code" ""]]
                        :networks   [["nido-build-c-2" ""] ["nido-build-c-2-agent-net" ""] ["nido-build-c-agent-2-net" ""]]}]]
    (testing script
      (is (= (update-vals others #(mapv first %))
             (cleared script f
                      (merge-with into
                                  {:containers [["nido-build-c-core" "nido.clutch=build-c"] ["nido-build-c-demo-s1" "nido.clutch=build-c"]
                                                ["nido-build-c-gate" ""] ["nido-build-c-ci-gate-prev" ""] ["nido-build-c-signer" ""]]
                                   :volumes    [["nido-build-c-code" ""] ["nido-build-c-signer-key" ""]]
                                   :networks   [["nido-build-c" ""] ["nido-build-c-api" ""]]}
                                  more others)))))))

(deftest the-prune-is-asked-for-this-runs-releases-alone
  (let [text (slurp "dev/runtime/verify-clutch.sh")
        [_ asked]  (re-find #"(?m)^own_tags=\"(.*)\"$" text)
        ;; every release the script names is one it asks for
        named (set (map second (re-seq #"(?m)(?:^|; )(R[12X][A-Z]?)=nido:" text)))]
    (is (= named (set (map #(subs % 1) (str/split (str asked) #" ")))))
    ;; and one its teardown removes, at its end and where it died before
    (is (= [named named] (for [[_ tags] (re-seq #"(?m)^ *docker image rm (\$R1 \$R2 .*?) (?:nido:|>)" text)]
                           (set (map #(subs % 1) (str/split tags #" "))))))
    (is (every? #(str/includes? % ":reference t") (filter #(str/includes? % ":prune-images") (str/split-lines text))))
    (is (empty? (filter #(re-find #"(:prune-images|image rm).*nido:\$\{?C\}?[^ ]*\*" %) (str/split-lines text))))))
