(ns tasks.nido-bench-copies-test
  "The benches' copies of a clutch's home, made for real on this machine: `ssh` and the runtime's
   `docker` are stand-ins on the PATH that run here what they are handed."
  (:require
   [babashka.fs :as fs]
   [babashka.process :as p]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.clutch :as clutch]
   [nido.platform.core :as core]
   [nido.platform.launch :as launch]
   [nido.platform.phonehome :as phonehome]
   [tasks.nido-bench-readings :as readings]
   [tasks.nido-bench-surfaces :as surfaces]))

(defn- program! [dir name & lines]
  (let [f (fs/path dir name)]
    (spit (str f) (str/join "\n" (cons "#!/bin/sh" lines)))
    (fs/set-posix-file-permissions f "rwxr-xr-x")))

(defn- home! [machine clutch]
  (let [home (str (fs/path machine "homes" clutch))]
    (fs/create-dirs (fs/path home "core" "blobs" "ab"))
    (spit (str (fs/path home "core" "blobs" "ab" "blob")) "content")
    (spit (str (fs/path home "projects.edn")) "{}")
    @(p/process ["python3" "-c"
                 (str "import sqlite3, sys\n"
                      "for n in ('murmur.db', 'control.db'):\n"
                      "    c = sqlite3.connect(sys.argv[1] + '/' + n); c.execute('create table t (x)')\n"
                      "    c.execute('insert into t values (?)', (n,)); c.commit(); c.close()\n")
                 (str home "/core")]
                {:out :inherit :err :inherit})
    home))

(defn- rows [dir]
  (str/split-lines
   (:out @(p/process ["python3" "-c"
                      (str "import sqlite3, sys\n"
                           "for n in ('murmur.db', 'control.db'):\n"
                           "    print(sqlite3.connect(sys.argv[1] + '/core/' + n).execute('select x from t').fetchone()[0])")
                      (str dir)] {:out :string :err :inherit}))))

(defn- copy!
  "Run `readings copy args` with `bin` first on the PATH and the copies under `into`."
  [bin into remotes machine & args]
  (let [ran (atom nil)
        run (fn [argv in]
              (reset! ran @(p/process argv {:in in :out :string :err :string
                                            :extra-env {"PATH" (str bin ":" (System/getenv "PATH"))}})))]
    (with-redefs-fn {#'readings/copies-dir (constantly (str into))
                     #'clutch/remotes      (fn [& _] remotes)
                     #'clutch/machine-dir  (constantly (str machine))
                     ;; a copy of this machine's replaces the process; one over ssh is a call it waits for
                     #'launch/exec!        (fn [argv _] (run argv ""))
                     #'launch/sh!          (fn [opts argv] (run argv (:in opts)))
                     #'readings/exit!      (fn [_] nil)}
      #(apply readings/readings "copy" args))
    @ran))

(deftest a-copy-holds-the-stores-the-blobs-and-the-registry
  (let [d       (str (fs/canonicalize (fs/create-temp-dir {:prefix "bench-copy-"})))
        bin     (str (fs/create-dirs (fs/path d "bin")))
        machine (str (fs/path d "machine"))
        home    (home! machine "far")
        whole?  (fn [dir]
                  (and (= ["murmur.db" "control.db"] (rows dir))
                       (= "content" (slurp (str (fs/path dir "core" "blobs" "ab" "blob"))))
                       (fs/exists? (fs/path dir "projects.edn"))
                       (str/includes? (slurp (str (fs/path dir "copy.edn"))) (pr-str home))))]
    (try
      ;; the last word of ssh's argv is the command line the login shell there reads
      (program! bin "ssh" "for a in \"$@\"; do last=$a; done" (str "echo \"$*\" >> " d "/ssh.log") "exec sh -c \"$last\"")
      (program! bin "docker"
                "case \"$1\" in ps) echo c1;; inspect) echo sha256:1;;"
                " run) for a in \"$@\"; do last=$a; done; exec sh -c \"$last\";; esac")
      (testing "of a clutch on this machine"
        (let [r (copy! bin (fs/path d "here") [] machine ":clutch" "far")]
          (is (zero? (:exit r)) (:err r))
          (is (whole? (fs/path d "here" "far")))))
      (testing "of a clutch whose home is on the machine volume of another machine's runtime"
        (let [remotes [{:host "faraway" :machine machine :volume "nido-machine"}]
              r (copy! bin (fs/path d "volume") remotes machine ":clutch" "far" ":host" "faraway")]
          (is (zero? (:exit r)) (:err r))
          (is (whole? (fs/path d "volume" "far")))
          (is (not (fs/exists? (fs/path d "volume" "far" "copy.tar"))))
          (is (re-find #"-o BatchMode=yes .*faraway sh -c .*docker run" (slurp (str d "/ssh.log"))))))
      (testing "a stream that fails leaves no copy"
        (program! bin "ssh" "printf garbage; exit 255")
        (let [remotes [{:host "faraway" :machine machine :volume "nido-machine"}]
              r (copy! bin (fs/path d "cut") remotes machine ":clutch" "far" ":host" "faraway")]
          (is (not (zero? (:exit r))))
          (is (= [] (map str (fs/list-dir (fs/path d "cut")))))))
      (testing "a clutch with no home on this machine is refused by name"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no clutch near has its home on this machine"
                              (copy! bin (fs/path d "none") [] machine ":clutch" "near"))))
      (finally (fs/delete-tree d)))))

(deftest a-copy-over-ssh-hands-ssh-and-rsync-s-ssh-each-option-whole
  (let [d       (str (fs/canonicalize (fs/create-temp-dir {:prefix "bench-ssh-"})))
        bin     (str (fs/create-dirs (fs/path d "bin")))
        machine (str (fs/path d "machine"))
        given   {:config "/a dir/it's \"the\" $config" :pub "/a dir/key.pub" :known ["/ctl/known" "/d/known"]}
        options (rest (drop-last 2 (phonehome/ssh-argv "faraway" "" given)))]
    (home! machine "far")
    (try
      ;; each argument on a line of its own, then the command run here
      (program! bin "ssh"
                (str "{ echo ==; printf '%s\\n' \"$@\"; } >> " d "/ssh.log")
                "while :; do case \"$1\" in -n) shift;; -*) shift 2;; *) break;; esac; done"
                "shift; exec sh -c \"$*\"")
      ;; -a -e <program> <host:path>… <dir>, the program split at its spaces as rsync does
      (program! bin "rsync"
                (str "printf '%s\\n' \"$3\" >> " d "/rsync.log")
                "e=$3; shift 3; for to in \"$@\"; do :; done"
                "while [ $# -gt 1 ]; do p=${1#*:}"
                "  $e \"${1%%:*}\" tar -cf - -C \"${p%/*}\" \"${p##*/}\" | tar -xf - -C \"$to\" || exit 1; shift; done")
      (let [r (with-redefs [phonehome/with-ssh! (fn [f] (f (fn [host command] (phonehome/ssh-argv host command given))
                                                          (fn [opts argv] (launch/sh! opts argv))))]
                (copy! bin (fs/path d "copies") [{:host "faraway" :machine machine}] machine ":clutch" "far" ":host" "faraway"))
            calls (rest (str/split (slurp (str d "/ssh.log")) #"(?m)^==\n"))]
        (is (zero? (:exit r)) (:err r))
        (is (= ["murmur.db" "control.db"] (rows (fs/path d "copies" "far"))))
        (is (= "content" (slurp (str (fs/path d "copies" "far" "core" "blobs" "ab" "blob")))))
        (is (= 3 (count (str/split-lines (slurp (str d "/rsync.log"))))))
        (is (= 7 (count calls)) "the backup, four files fetched, one asked for, the removal")
        (doseq [c calls]
          (is (= (concat options ["faraway"])
                 (take (inc (count options)) (remove #{"-n"} (str/split-lines c)))))))
      (finally (fs/delete-tree d)))))

(deftest the-surface-bench-clones-the-home-on-this-platform
  (let [d (str (fs/create-temp-dir {:prefix "bench-clone-"}))
        home (home! (fs/path d "machine") "near")]
    (try
      (fs/create-dirs (fs/path home "state" "x"))
      (with-redefs-fn {#'core/nido-home (constantly home)}
        #(#'surfaces/clone-store! (str (fs/path d "clone"))))
      (is (= "content" (slurp (str (fs/path d "clone" "core" "blobs" "ab" "blob")))))
      (is (not (fs/exists? (fs/path d "clone" "state"))) "what no surface reads is left out")
      (finally (fs/delete-tree d)))))
