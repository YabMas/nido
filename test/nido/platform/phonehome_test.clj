(ns nido.platform.phonehome-test
  (:require
   [babashka.fs :as fs]
   [babashka.process]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.clutch :as clutch]
   [nido.platform.launch :as launch]
   [nido.platform.phonehome :as phonehome]
   [nido.platform.secrets]))

(defn- with-homes
  "Call `f` with a mothership home and a clutch acting for another, current-clutch redefined per
   call by `as`."
  [f]
  (let [m (str (fs/create-temp-dir {:prefix "ph-"}))
        mother {:name "mothership" :home (str m "/homes/mothership") :mothership? true}
        other  {:name "brian" :home (str m "/homes/brian")}]
    (try (with-redefs [clutch/clutches (constantly [mother other])]
           (f (fn [c g] (with-redefs [clutch/current (constantly [:clutch c])] (g)))
              mother other))
         (finally (doseq [d [m (:home mother) (:home other)]] (fs/delete-tree d))))))

(deftest a-message-travels-to-the-mothership-and-stays-pending-until-acknowledged
  (with-homes
    (fn [as mother other]
      (let [{:keys [id kind]} (as other #(phonehome/send! {:kind :defect :body "boom"}))]
        (is (= :defect kind))
        (let [got (as mother phonehome/pending)]
          (is (= [{:id id :kind :defect :body "boom" :origin "brian"}]
                 (map #(dissoc % :sent-at) got)))
          (is (= got (as mother phonehome/pending))
              "a reader that died before acknowledging finds it again")
          (as mother #(phonehome/ack! id))
          (is (= [] (as mother phonehome/pending)) "an acknowledged message is not answered again")
          (as mother #(phonehome/ack! id))
          (is (= [] (as mother phonehome/pending)) "a second ack! changes nothing"))))))

(deftest a-message-sent-again-under-its-id-is-handed-off-once
  (with-homes
    (fn [as mother other]
      (let [id "defect-0123abcd"]
        (is (= {:id id :kind :defect} (as other #(phonehome/send! {:kind :defect :body "boom" :id id}))))
        (as other #(phonehome/send! {:kind :defect :body "boom" :id id}))
        (is (= [id] (map :id (as mother phonehome/pending))) "pending, it is not handed off twice")
        (as mother #(phonehome/ack! id))
        (as other #(phonehome/send! {:kind :defect :body "boom" :id id}))
        (is (= [] (as mother phonehome/pending)) "acknowledged, it is not handed off again")))))

(deftest concurrent-hand-offs-of-one-id-leave-one-whole-message
  (with-homes
    (fn [as mother other]
      (let [id "defect-concurrent" body (apply str (repeat 200000 "x"))]
        ;; One redefinition around every sender: with-redefs swaps a var's root, so eight of them
        ;; interleaved on eight threads restore one another's value and leave it redefined for
        ;; every test that runs after this one.
        (as other
            (fn []
              (run! deref (doall (for [_ (range 8)]
                                   (future (phonehome/send! {:kind :defect :body body :id id})))))))
        (is (= [body] (map :body (as mother phonehome/pending))) "one message, whole")
        (is (empty? (fs/glob (fs/path (:home mother) "phonehome" "inbox") ".*.tmp"))
            "no writer's temp file is left")))))

(deftest a-send-never-waits-on-the-destination
  (with-homes
    (fn [as mother other]
      (is (not (fs/exists? (:home mother))) "no service, not even a home, at the destination")
      (as other #(phonehome/send! {:kind :defect :body "b"}))
      (is (= 1 (count (as mother phonehome/pending)))))))

(deftest a-kind-it-does-not-carry-is-refused
  (with-homes
    (fn [as _ other]
      (is (= :kind-refused
             (try (as other #(phonehome/send! {:kind :chat :body "hi"})) nil
                  (catch clojure.lang.ExceptionInfo e (:refused (ex-data e)))))))))

(deftest a-daily-report-an-older-release-phones-home-is-dropped
  ;; The improvement sweep a daily report fed is retired; a clutch still on an older release may
  ;; send one. It is acknowledged and never answered: no trigger takes it, and nothing crashes.
  (with-homes
    (fn [as mother other]
      (is (= :kind-refused
             (try (as other #(phonehome/send! {:kind :daily-report :body "[]"})) nil
                  (catch clojure.lang.ExceptionInfo e (:refused (ex-data e)))))
          "this release sends none")
      (let [inbox (fs/path (:home mother) "phonehome" "inbox")]
        (fs/create-dirs inbox)
        (spit (str (fs/path inbox "r-old.edn"))
              (pr-str {:id "r-old" :kind :daily-report :body "[]" :origin "brian" :sent-at "t"}))
        (as other #(phonehome/send! {:kind :defect :body "b" :id "d-new"}))
        (is (= ["d-new"] (map :id (as mother phonehome/pending))) "the report is not answered")
        (is (fs/exists? (fs/path (:home mother) "phonehome" "received" "r-old.edn"))
            "it is acknowledged, not set aside as malformed")
        (is (not (fs/exists? (fs/path inbox "r-old.edn"))))))))

(deftest before-adoption-the-legacy-home-receives
  (let [h (str (fs/create-temp-dir {:prefix "legacy-"}))]
    (try (with-redefs [clutch/current (constantly [:legacy h])]
           (phonehome/send! {:kind :defect :body "x"})
           (is (= "legacy" (:origin (first (phonehome/pending))))))
         (finally (fs/delete-tree h)))))

(deftest a-file-that-is-not-a-message-is-moved-aside-never-answered
  (let [h (str (fs/create-temp-dir {:prefix "legacy-"}))]
    (try (with-redefs [clutch/current (constantly [:legacy h])]
           (fs/create-dirs (fs/path h "phonehome" "inbox"))
           (spit (str (fs/path h "phonehome" "inbox" "junk.edn")) "{:kind :chat}")
           (spit (str (fs/path h "phonehome" "inbox" "renamed.edn"))
                 (pr-str {:id "other" :kind :defect :body "x" :origin "brian"}))
           (is (= [] (phonehome/pending)))
           (is (= 2 (count (fs/list-dir (fs/path h "phonehome" "rejected"))))
               "a message ack! could not find by its id is moved aside, not re-emitted forever")
           (is (not (fs/exists? (fs/path h "phonehome" "received")))
               "…and never taken for acknowledged")
           (phonehome/send! {:kind :defect :body "whole" :id "renamed"})
           (is (= ["whole"] (map :body (phonehome/pending)))
               "so a hand-off under the id of one moved aside is made again"))
         (finally (fs/delete-tree h)))))

(defn- local-sh
  "phonehome's ssh seam run here: the command line in a login shell as the host's may be — zsh,
   whose nomatch makes an unmatched glob an error, where this machine has it."
  [_host command]
  (babashka.process/shell {:continue true :out :string :err :string :in ""}
                          (if (fs/which "zsh") "zsh" "bash") "-c" command))

(deftest a-message-to-a-mothership-on-another-machine-waits-in-the-outbox-until-fetched
  (let [far  (str (fs/create-temp-dir {:prefix "ph-far-"}))
        near (str (fs/create-temp-dir {:prefix "ph-near-"}))
        up?    (atom true)
        brian  {:name "brian" :home (str far "/homes/brian") :machine far}
        mother {:name "mothership" :home (str near "/homes/mothership") :machine near :mothership? true}
        as-brian  (fn [g] (with-redefs [clutch/current    (constantly [:clutch brian])
                                        clutch/mothership (constantly [:remote {:host "laptop" :home (:home mother)}])]
                            (g)))
        as-mother (fn [g] (with-redefs [clutch/current    (constantly [:clutch mother])
                                        clutch/mothership (constantly [:here mother])
                                        clutch/remotes    (constantly [{:host "devbox" :machine far}])
                                        phonehome/ssh! (fn [h sc] (if @up? (local-sh h sc)
                                                                          {:exit 255 :out "" :err "no route"}))]
                            (g)))]
    (try
      (let [{:keys [id]} (as-brian #(phonehome/send! {:kind :defect :body "line one\nline\ttwo" :id "d-1"}))
            outbox (fs/path (:home brian) "phonehome" "outbox")]
        (is (fs/exists? (fs/path outbox "d-1.edn")) "a send is a local write into the sender's own outbox")
        (is (not (fs/exists? (fs/path (:home mother) "phonehome"))) "nothing reaches the mothership by itself")
        (spit (str (fs/path outbox "junk.edn")) "not a message")
        (let [got (as-mother phonehome/pending)]
          (is (= [{:id id :kind :defect :body "line one\nline\ttwo" :origin "brian"}]
                 (map #(dissoc % :sent-at) got)) "fetched whole, newlines and tabs kept")
          (is (not (fs/exists? (fs/path outbox "d-1.edn"))) "deleted from the outbox once held here")
          (is (= 1 (count (fs/glob (fs/path (:home brian) "phonehome" "rejected") "junk.edn.*")))
              "what is no message is moved aside, never fetched")
          (as-mother #(phonehome/ack! id))
          (testing "sent again under its id after it was received, it is fetched and skipped"
            (as-brian #(phonehome/send! {:kind :defect :body "again" :id "d-1"}))
            (is (= [] (as-mother phonehome/pending)))
            (is (not (fs/exists? (fs/path outbox "d-1.edn")))))
          (testing "an unreachable machine leaves its outbox for the next pass"
            (as-brian #(phonehome/send! {:kind :defect :body "r" :id "r-1"}))
            (reset! up? false)
            (is (= [] (as-mother phonehome/pending)))
            (reset! up? true)
            (is (fs/exists? (fs/path outbox "r-1.edn")))
            (is (= ["r-1"] (map :id (as-mother phonehome/pending)))))
          (testing "with every outbox empty a pass fetches nothing and warns of nothing"
            (as-mother #(phonehome/ack! "r-1"))
            (let [err (java.io.StringWriter.)]
              (binding [*err* err]
                (is (= [] (as-mother phonehome/pending))))
              (is (= "" (str err)) "an outbox glob matching nothing is no failure to read")))))
      (finally (fs/delete-tree far) (fs/delete-tree near)))))

(deftest a-remote-in-nido-s-runtime-is-read-through-its-machine-volume
  (testing "a plain remote's script runs under sh on the host"
    (is (= "sh -c 'ls /m'" (phonehome/remote-command {:host "d" :machine "/m"} "ls /m"))))
  (testing "a runtime remote's machine directory is a volume: the script runs in a container holding it"
    (let [c (phonehome/remote-command {:host "d" :machine "/nido/machine" :volume "nido-machine"} "ls /nido/machine")]
      ;; run under a stand-in docker that says the core's image and otherwise prints what it was run with
      (let [dir  (str (fs/create-temp-dir))
            shim (str (fs/path dir "docker"))
            run  #(launch/sh! {:timeout-ms 10000 :env {"PATH" (str dir ":" (System/getenv "PATH")) "CORE" %}} "sh" "-c" c)]
        (try
          (spit shim "#!/bin/sh\ncase $1 in ps) printf '%s' \"$CORE\" ;; inspect) echo sha256:abc ;; *) printf '%s\\n' \"$@\" ;; esac\n")
          (fs/set-posix-file-permissions shim "rwxr-xr-x")
          (let [argv (str/split-lines (:out (run "c1")))]
            (is (= ["sha256:abc" "-c" "ls /nido/machine"] (take-last 3 argv)) "on the image that core runs, never a tag")
            (is (some #{"type=volume,src=nido-machine,dst=/nido/machine"} argv)))
          (let [r (run "")]
            (is (= 1 (:exit r)))
            (is (str/includes? (:err r) "no nido core here keeps its home on volume nido-machine")))
          (finally (fs/delete-tree dir))))))
  (testing "with an identity it runs in an agent that reads the key from stdin; none is named but its public half"
    (let [argv (phonehome/agent-argv "/d/key.pub" (phonehome/ssh-argv "devbox" "true" {:pub "/d/key.pub" :known ["/ctl/known" "/d/known"]}))]
      (is (= ["ssh-agent" "sh" "-c"] (take 3 argv)))
      (is (= ["-i" "/d/key.pub"] (take 2 (drop (.indexOf ^java.util.List argv "-i") argv))))
      (is (some #{"IdentitiesOnly=yes"} argv))
      (is (some #{"UserKnownHostsFile=/ctl/known /d/known"} argv))
      (is (= ["devbox" "true"] (take-last 2 argv)))
      (is (not-any? #{"-F"} argv) "no ssh config kept: ssh's own default applies")))
  (testing "where the clutch keeps an ssh config it is the only config read, so a host alias resolves"
    (let [argv (phonehome/ssh-argv "devbox" "true" {:config "/d/config"})]
      (is (= ["ssh" "-F" "/d/config"] (take 3 argv)) "the config named; options given on the command line still win over it")
      (is (some #{"BatchMode=yes"} argv) "never prompting, whatever the config says")))
  (testing "the key goes by stdin, and what lay in files for the command is gone after it"
    (let [seen (atom nil)]
      (with-redefs-fn {#'nido.platform.secrets/read-secret {"nido-ssh-key" "KEY" "nido-ssh-config" "Host devbox" "nido-ssh-known-hosts" "h k"}
                       #'phonehome/known-hosts-file (constantly "/nido/ctl/ssh-known-hosts")
                       #'nido.platform.launch/sh! (fn [opts argv]
                                                    (let [config (second (drop-while (complement #{"-F"}) argv))]
                                                      (reset! seen {:in (:in opts) :argv argv :config config :text (slurp config)}))
                                                    {:exit 0 :out "" :err ""})}
        #(#'phonehome/ssh! "devbox" "true"))
      (is (= "KEY\n" (:in @seen)))
      (is (= "Host devbox\n" (:text @seen)))
      (is (not-any? (fn [a] (str/includes? a "KEY")) (:argv @seen)))
      (is (some (fn [a] (str/starts-with? a "UserKnownHostsFile=/nido/ctl/ssh-known-hosts /")) (:argv @seen)))
      (is (not (fs/exists? (fs/parent (:config @seen))))))))
