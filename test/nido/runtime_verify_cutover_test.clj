(ns nido.runtime-verify-cutover-test
  "What dev/runtime/verify-cutover.sh's rehearsal removes: its own clutch's, by exact name or label,
   never another's whose name begins with its own; and that a name the runtime does not hold ends no
   run of it. The script's own functions, over a stand-in
   `docker` that keeps names and labels in files and filters as Docker does."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(def ^:private stand-in
  "#!/usr/bin/env python3
import os, re, sys
d = os.environ['STATE']; a = sys.argv[1:]
def rows(k): return [l.rstrip('\\n').split('\\t') for l in open(f'{d}/{k}')]   # name, label
def keep(k, name): r = [x for x in rows(k) if x[0] != name]; open(f'{d}/{k}', 'w').write(''.join('\\t'.join(x) + '\\n' for x in r))
def listed(k):
    fs = [a[i + 1] if x == '--filter' else x[9:] for i, x in enumerate(a) if x == '--filter' or x.startswith('--filter=')]
    for n, l in rows(k):
        if all((f[6:] == l) if f.startswith('label=') else re.search(f[5:], ('/' if k == 'containers' else '') + n) for f in fs): print(n)
if os.environ.get('DOWN'): sys.exit('Cannot connect to the Docker daemon')
kind = {'volume': 'volumes', 'network': 'networks'}.get(a[0], 'containers')
if a[0] == 'container': a = a[1:]
verb = a[1] if a[0] in ('volume', 'network') else a[0]
if verb in ('ps', 'ls'): listed(kind)
elif verb == 'inspect':
    if a[-1] not in [n for n, _ in rows(kind)]:   # as Docker 29: an empty line, and exit 1
        print(); sys.exit('Error response from daemon: No such ' + kind[:-1] + ': ' + a[-1])
    print(a[-1])
elif verb == 'rm':
    for n in [x for x in a[a.index('rm') + 1:] if not x.startswith('-')]: keep(kind, n)
else: sys.exit('stand-in docker: ' + repr(a))
")

(deftest a-rehearsal-clears-its-own-clutch-never-one-its-name-begins
  (let [d (str (fs/create-temp-dir))
        script (slurp "dev/runtime/verify-cutover.sh")
        from   (or (str/index-of script "# What is this run's, by exact name") (str/index-of script "clear_clutch() {"))
        fns    (subs script from (str/index-of script "cleanup() {" from))
        left   (fn [k] (mapv #(first (str/split % #"\t")) (remove str/blank? (str/split-lines (slurp (str d "/" k))))))
        rows   (fn [& rs] (apply str (map (fn [[n l]] (str n "\t" l "\n")) rs)))]
    (try
      (fs/create-dirs (fs/path d "bin"))
      (spit (str d "/bin/docker") stand-in)
      (fs/set-posix-file-permissions (fs/path d "bin" "docker") "rwxr-xr-x")
      (spit (str d "/containers")
            (rows ["nido-build-c-core" "nido.clutch=build-c"] ["nido-build-c-brian-s1" "nido.clutch=build-c"]
                  ["nido-build-c-gate" ""] ["nido-build-c-signer" ""]
                  ["nido-build-c-2-core" "nido.clutch=build-c-2"] ["nido-build-c-2-gate" ""] ["nido-build-c-retire" ""]))
      (spit (str d "/volumes")
            (rows ["nido-build-c-code" ""] ["nido-build-c-signer-key" ""] ["nido-build-c-brian-pg-data" ""]
                  ["nido-build-c-2-code" ""] ["nido-build-c-2-signer-key" ""] ["nido-machine" ""]))
      (spit (str d "/networks")
            (rows ["nido-build-c" "nido.clutch=build-c"] ["nido-build-c-api" "nido.clutch=build-c"] ["nido-build-c-s1" "nido.clutch=build-c"]
                  ["nido-build-c-2" "nido.clutch=build-c-2"] ["nido-build-cx" ""]))
      (spit (str d "/t.volumes") "nido-build-c-brian-pg-data\n")
      (let [r (babashka.process/sh {:extra-env {"PATH" (str d "/bin:" (System/getenv "PATH")) "STATE" d}}
                                   "sh" "-euc" (str "C=build-c; P=nido-$C; T=" d "/t\n" fns "clear_clutch"))]
        (is (= 0 (:exit r)) (:err r)))
      (is (= ["nido-build-c-2-core" "nido-build-c-2-gate" "nido-build-c-retire"] (left "containers")))
      (is (= ["nido-build-c-2-code" "nido-build-c-2-signer-key" "nido-machine"] (left "volumes")))
      (is (= ["nido-build-c-2" "nido-build-cx"] (left "networks")))
      (finally (fs/delete-tree d)))))

(deftest a-name-the-runtime-does-not-hold-is-no-container-and-ends-no-run
  (let [d      (str (fs/create-temp-dir))
        script (slurp "dev/runtime/verify-cutover.sh")
        part   (fn [a b] (let [i (str/index-of script a)] (subs script i (str/index-of script b i))))
        fns    (part "# What is this run's, by exact name" "clear_clutch() {")
        images (part "own_containers | sort -u | while" "sed 's/^/  | /' $T/images.out")
        run    (fn [env body]
                 (babashka.process/sh {:extra-env (merge {"PATH" (str d "/bin:" (System/getenv "PATH")) "STATE" d} env)}
                                      "sh" "-euc" (str "C=build-c; n=$C; P=nido-$C; T=" d "/t; mkdir -p $T\n" fns body)))]
    (try
      (fs/create-dirs (fs/path d "bin"))
      (spit (str d "/bin/docker") stand-in)
      (fs/set-posix-file-permissions (fs/path d "bin" "docker") "rwxr-xr-x")
      (spit (str d "/containers") "nido-build-c-core\tnido.clutch=build-c\nnido-build-c-gate\t\n")
      (spit (str d "/volumes") "nido-build-c-code\t\n")
      (spit (str d "/networks") "")
      (let [r (run {} (str images "cat $T/images.out"))]
        (is (= [0 "nido-build-c-core\nnido-build-c-gate\n"] [(:exit r) (:out r)])
            "the gates set aside and the signer are not there: no line stands for them, and the run goes on"))
      (is (= "nido-build-c-code\n" (:out (run {} "own_volumes"))))
      (is (= "gone\n" (:out (run {} "gone container $P-importing && echo gone; gone container $P-core && echo gone || true; none_left && echo none || true"))))
      (is (= "" (:out (run {"DOWN" "1"} "gone container $P-importing && echo gone; none_left && echo none || true")))
          "a runtime that does not answer has said of nothing that it is gone")
      (is (str/includes? (:out (run {"DOWN" "1"} "own_volumes")) "nido-build-c-code\n")
          "nor that a volume is")
      (finally (fs/delete-tree d)))))
