(ns nido.platform.desk-test
  (:require
   [babashka.fs :as fs]
   [babashka.process :as p]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.platform.clutch :as clutch]
   [nido.platform.core :as core]
   [nido.platform.desk :as desk]
   [nido.platform.desktop :as desktop]))

(defmacro with-home [& body]
  `(let [home# (str (fs/create-temp-dir))]
     (try
       (with-redefs [core/nido-root (constantly home#)]
         ~@body)
       (finally (fs/delete-tree home#)))))

(defn- sh-eval
  "What `script` prints when a POSIX shell runs it."
  [script]
  (:out (p/shell {:out :string} "sh" "-c" script)))

(defn- performed
  "Run `f` with the desktop stubbed, returning what reached it."
  [f]
  (let [calls (atom [])]
    (with-redefs [desktop/open-terminal! (fn [e] (swap! calls conj [:terminal e]) true)
                  desktop/open-url!      (fn [u] (swap! calls conj [:url u]) true)
                  desktop/notify!        (fn [n] (swap! calls conj [:notify n]) true)]
      (f))
    @calls))

(deftest only-a-closed-effect-of-a-known-kind-parses
  (is (desk/parse {:kind :terminal :dir "/w" :command "ls"}))
  (is (desk/parse {:kind :terminal :dir "/w"}))
  (is (desk/parse {:kind :url :url "http://localhost:8800/x"}))
  (is (desk/parse {:kind :notify :message "m" :title "t" :subtitle nil :sound "Glass"}))
  (testing "rejected"
    (is (nil? (desk/parse {:kind :terminal :dir "relative"})))
    (is (nil? (desk/parse {:kind :terminal :dir "/w" :extra 1})))
    (is (nil? (desk/parse {:kind :url :url "file:///etc/passwd"})))
    (is (nil? (desk/parse {:kind :url :url "javascript:alert(1)"})))
    (is (nil? (desk/parse {:kind :shell :command "rm -rf /"})))
    (is (nil? (desk/parse "not a map")))))

(deftest with-the-person-here-an-effect-is-performed-in-place
  (with-home
    (is (= [[:url "https://example.com"]]
           (performed #(desk/request! {:kind :url :url "https://example.com"}))))
    (is (= [[:notify {:message "m" :title "t"}]]
           (performed #(desk/request! {:kind :notify :message "m" :title "t"}))))
    (testing "nothing is recorded"
      (is (= {:effects [] :cursor 0} (desk/requests-since 0))))))

(deftest with-the-person-elsewhere-an-effect-is-recorded-not-performed
  (with-home
    (desk/set-person! :elsewhere)
    (let [start (:cursor (desk/requests-since nil))]
      (is (= [] (performed #(desk/request! {:kind :url :url "https://example.com"}))))
      (desk/request! {:kind :terminal :dir "/w" :command "claude"})
      (let [{:keys [effects cursor]} (desk/requests-since start)]
        (is (= [{:kind :url :url "https://example.com"}
                {:kind :terminal :dir "/w" :command "claude"}]
               (map :effect effects)))
        (testing "reading from the returned cursor answers only what came after"
          (desk/request! {:kind :notify :message "later"})
          (is (= [{:kind :notify :message "later"}]
                 (map :effect (:effects (desk/requests-since cursor))))))))))

(deftest a-request-that-is-not-an-effect-is-dropped
  (with-home
    (desk/set-person! :elsewhere)
    (is (nil? (desk/request! {:kind :url :url "file:///etc/passwd"})))
    (is (= [] (:effects (desk/requests-since 0)))))
  (with-home
    (is (= [] (performed #(desk/request! {:kind :shell :command "x"}))))))

(deftest a-desk-that-connects-reads-nothing-asked-before-it
  (with-home
    (desk/set-person! :elsewhere)
    (desk/request! {:kind :url :url "https://old.example"})
    (let [{:keys [effects cursor]} (desk/requests-since nil)]
      (is (= [] effects))
      (is (= [] (:effects (desk/requests-since cursor)))))))

(deftest the-log-keeps-a-bounded-tail
  (with-home
    (desk/set-person! :elsewhere)
    (dotimes [i 250] (desk/request! {:kind :notify :message (str i)}))
    (let [{:keys [effects cursor]} (desk/requests-since 0)]
      (is (= 250 cursor))
      (is (= 200 (count effects)))
      (is (= "249" (-> effects last :effect :message))))))

(def ^:private fake-ssh
  "A shell function standing in for ssh: prints the one remote-command argument it got."
  "ssh() { shift 2; printf %s \"$1\"; }; ")

(deftest a-remote-terminal-effect-runs-its-command-on-nidos-host
  (let [e     (desk/localize "devbox" "nidos-own-name" {:kind :terminal :dir "/home/me/w it's" :command "claude --resume x"})
        ;; Unwrap it as the two shells would: the local one hands ssh one argument, and the
        ;; remote login shell gets the command inside `exec $SHELL -lc`.
        sent  (sh-eval (str fake-ssh (:command e)))
        inner (sh-eval (str/replace-first sent "exec $SHELL -lc " "printf %s "))
        cd    (first (str/split inner #" && "))]
    (is (= :terminal (:kind e)))
    (is (= (str (fs/home)) (:dir e)))
    (is (str/includes? (:command e) "else ssh -t 'devbox' "))
    (is (str/starts-with? sent "exec $SHELL -lc "))
    (is (= "cd '/home/me/w it'\\''s' && claude --resume x" inner))
    (testing "the directory is one word to the remote cd"
      (is (= "/home/me/w it's" (sh-eval (str/replace-first cd "cd " "printf %s "))))))
  (testing "without a command the remote side gets a login shell"
    (let [cmd (:command (desk/localize "devbox" "nidos-own-name" {:kind :terminal :dir "/w"}))]
      (is (= "exec $SHELL -lc 'cd '\\''/w'\\'' && exec $SHELL -l'"
             (sh-eval (str fake-ssh cmd))))))
  (testing "a directory of the same path on a machine that is not nido's host never takes the command"
    (let [d (str (fs/create-temp-dir))]
      (try
        (doseq [host-name ["nidos-own-name" nil]]
          (is (str/starts-with?
               (sh-eval (str fake-ssh (:command (desk/localize "devbox" host-name {:kind :terminal :dir d :command "pwd"}))))
               "exec $SHELL -lc ")
              "it goes through ssh"))
        (finally (fs/delete-tree d)))))
  (testing "a tab that opens on nido's host itself stays there instead of ssh'ing to it"
    (let [d (str (fs/create-temp-dir))
          here (str/trim (sh-eval "hostname"))]
      (try
        (is (= (str d "\n")
               (sh-eval (str fake-ssh (:command (desk/localize "devbox" here {:kind :terminal :dir d :command "pwd"}))))))
        (is (= "" (sh-eval (str fake-ssh (:command (desk/localize "devbox" here {:kind :terminal :dir d}))))))
        (finally (fs/delete-tree d)))))
  (testing "the host's end says its name on a line the desk reads"
    (is (= (str/trim (sh-eval "hostname"))
           (#'desk/read-host-line (str/trim (sh-eval @#'desk/name-host)))))
    (is (nil? (#'desk/read-host-line ";; beat")))
    (is (nil? (#'desk/read-host-line ";; host "))))
  (testing "other kinds pass through"
    (is (= {:kind :url :url "http://localhost:8800"}
           (desk/localize "devbox" "nidos-own-name" {:kind :url :url "http://localhost:8800"})))))

(deftest the-desk-performs-only-lines-that-parse
  (let [read-line-effect @#'desk/read-line-effect]
    (is (= {:kind :url :url "https://a.example"} (read-line-effect "{:kind :url :url \"https://a.example\"}")))
    (is (nil? (read-line-effect ";; beat")))
    (is (nil? (read-line-effect "")))
    (is (nil? (read-line-effect "#=(eval (System/exit 1))")))
    (is (nil? (read-line-effect "{:kind :shell :command \"rm -rf ~\"}")))
    (is (nil? (read-line-effect "not edn {")))))

(deftest a-forward-announcement-round-trips
  (let [forward-line      @#'desk/forward-line
        read-forward-line @#'desk/read-forward-line]
    (is (= #{4866 3234} (read-forward-line (forward-line #{3234 4866}))))
    (is (= #{} (read-forward-line (forward-line #{})))
        "an empty set is an announcement too: forward nothing")
    (is (nil? (read-forward-line ";; beat")))
    (is (nil? (read-forward-line ";; forward 12a")))
    (is (nil? (@#'desk/read-line-effect (forward-line #{4866})))
        "a desk that predates forwards skips the line as the stream's own")))

(deftest the-desk-forwards-exactly-the-announced-ports
  (let [calls (atom [])
        taken #{3471}]
    (with-redefs [desk/forward! (fn [_ _ op port]
                                  (swap! calls conj [op port])
                                  (not (and (= op "forward") (taken port))))]
      (let [apply-forwards! @#'desk/apply-forwards!]
        (is (= #{4866 3234} (apply-forwards! "ctl" "h" #{} #{4866 3234 3471 8800} #{8800}))
            "a port taken here is left out, and the connection's own port is never asked for")
        (reset! calls [])
        (is (= #{3234 4242} (apply-forwards! "ctl" "h" #{4866 3234} #{3234 4242} #{8800})))
        (is (= #{["cancel" 4866] ["forward" 4242]} (set @calls))
            "a gone port is cancelled, a new one added, a kept one left alone")))))

(deftest the-remote-stream-is-given-its-clutchs-home-with-the-machine-directory-registering-it
  (let [env (#'desk/remote-env "w" "/srv/m")]
    (is (= "/srv/m /srv/m/homes/w\n"
           (sh-eval (str env "sh -c 'echo \"$NIDO_MACHINE $NIDO_HOME\"'")))))
  (testing "by default the host's own ~/.nido, expanded there"
    (is (= (str (System/getenv "HOME") "/.nido " (System/getenv "HOME") "/.nido/homes/w\n")
           (sh-eval (str (#'desk/remote-env "w" nil) "sh -c 'echo \"$NIDO_MACHINE $NIDO_HOME\"'"))))))

(deftest a-stream-acting-for-no-clutch-fails-loudly
  (let [why "no clutch resolved: NIDO_HOME is unset and / is in no clutch's home"]
    (with-redefs [nido.platform.clutch/current (constantly [:refused {:why why :clutches []}])]
      (is (= :no-clutch (try (desk/requests-since nil) nil
                             (catch clojure.lang.ExceptionInfo e (:refused (ex-data e)))))
          "an unnamed home is never read as an empty log"))
    (let [m (str (fs/create-temp-dir {:prefix "desk-m-"}))]
      (try
        (spit (str m "/clutches.edn") (pr-str {:mothership "a" :clutches [{:name "a" :band [9000 9099]}]}))
        (let [r (p/shell {:continue true :out :string :err :string :dir "/" :in ""
                          :extra-env {"NIDO_MACHINE" m "NIDO_HOME" ""}}
                         "bb" "--config" (str (fs/path (core/nido-source-dir) "bb.edn")) "nido:desk:stream")]
          (is (= 1 (:exit r)) "the stream exits instead of serving nothing")
          (is (str/includes? (:err r) "desk stream REFUSED")))
        (finally (fs/delete-tree m))))))

(deftest a-desk-of-a-remote-runtime-reads-its-stream-and-opens-its-sessions-over-ssh
  (testing "the stream is the cli container's, over ssh, with the dashboard forwarded"
    (is (= ["ssh" "-o" "BatchMode=yes" "-o" "ServerAliveInterval=15" "-o" "ServerAliveCountMax=2"
            "-o" "ExitOnForwardFailure=no" "-L" "127.0.0.1:12800:127.0.0.1:12800" "devbox"
            "'docker' 'exec' '-i' 'nido-brian-cli' 'bb' '--config' '/opt/nido/src/bb.edn' 'nido:desk:stream'"]
           (desk/container-stream-argv {:host "devbox" :container "nido-brian-cli" :dashboard-port 12800})))
    (is (= "docker" (first (desk/container-stream-argv {:container "nido-m-cli"}))) "a local runtime's needs no ssh"))
  (testing "a session's tab asks the remote cli where the session is, then execs into it there"
    ;; ssh and docker faked on PATH: ssh runs what it is sent in bash here; the cli answers a
    ;; session's container, directory and user; any other docker call prints its argv
    (let [bin (str (fs/create-temp-dir))
          cmd (:command (desk/localize-container "devbox" "nido-brian-cli"
                                                 {:kind :terminal :dir "/nido/code/w it's" :command "echo hi"
                                                  :session {:project "brian" :name "s1"}}))]
      (try
        (spit (str bin "/ssh") "#!/bin/bash\nshift; shift\nexec bash -c \"$*\"\n")
        (spit (str bin "/docker") (str "#!/bin/bash\nif [ \"$3\" = nido-brian-cli ]; then "
                                       "printf 'nido-b-brian-s1\\t/nido/code/w it'\"'\"'s\\tu1\\n'; "
                                       "else printf '[%s]' \"$@\"; fi\n"))
        (doseq [f ["ssh" "docker"]] (fs/set-posix-file-permissions (str bin "/" f) "rwxr-xr-x"))
        (is (= "[exec][-it][-u][u1][-w][/nido/code/w it's][-e][TERM=xterm-256color][nido-b-brian-s1][bash][-lc][cd '/nido/code/w it'\\''s' && echo hi]"
               (:out (p/shell {:out :string :extra-env {"TERM" "xterm-256color"
                                                        "PATH" (str bin ":" (System/getenv "PATH"))}}
                              "bash" "-c" cmd))))
        (finally (fs/delete-tree bin))))))

(deftest a-session-s-tab-with-no-command-is-a-shell-at-the-directory-asked-for
  ;; the shell opened at the session's worktree, whatever directory was asked
  (fs/with-temp-dir [d {}]
    (let [bin (str (fs/create-dirs (fs/path d "bin")))
          dir (str (fs/create-dirs (fs/path d "it's home")))
          put (fn [n text] (spit (str bin "/" n) text) (fs/set-posix-file-permissions (str bin "/" n) "rwxr-xr-x"))
          at  (fn [host dir]
                (str/trim (:out (p/shell {:out :string :err :string :in "pwd -P\n" :extra-env {"PATH" (str bin ":" (System/getenv "PATH"))}}
                                         "bash" "-c"
                                         (:command (desk/localize-container host "nido-b-cli" {:kind :terminal :dir dir :session {:project "p" :name "s"}}))))))]
      ;; ssh runs what it is sent here; `nido shell … -- <cmd>` and docker exec into the session run the
      ;; command at the worktree, which `/` stands in for
      (put "ssh" "#!/bin/bash\nshift; shift\nexec bash -c \"$*\"\n")
      (put "nido" "#!/bin/bash\nwhile [ $# -gt 0 ] && [ \"$1\" != -- ]; do shift; done; shift\ncd /; [ $# -gt 0 ] && exec \"$@\"; exec bash -l\n")
      (put "docker" (str "#!/bin/bash\nif [ \"$3\" = nido-b-cli ]; then printf 'box\\t/\\t\\n'; exit; fi\n"
                         "while [ \"$1\" != box ]; do shift; done; shift; cd /; exec \"$@\"\n"))
      (doseq [host [nil "devbox"]]
        (is (= (str (fs/canonicalize dir)) (last (str/split-lines (at host dir)))) (str "runtime of " (or host "this machine")))
        (is (= "/" (last (str/split-lines (at host (str dir "/gone"))))) "one that is not there leaves a shell where it stands")))))

(deftest a-session-s-tab-reaches-the-clutch-the-desk-reads-from-not-the-one-the-shell-names
  (fs/with-temp-dir [d {}]
    (spit (str (fs/path d "rc")) "nido() { printf '%s %s' \"nido-$NIDO_RUNTIME_CLUTCH-cli\" \"$1\"; }\n")
    (let [cmd (:command (desk/localize-container nil "nido-brian-cli" {:kind :terminal :dir "/w" :session {:project "p" :name "s"}}))]
      (doseq [shell ["bash" "zsh"] :when (fs/which shell)]
        (is (= "nido-brian-cli shell"
               (:out (p/shell {:out :string :extra-env {"NIDO_RUNTIME_CLUTCH" "mothership"}}
                              shell "-c" (str ". " (fs/path d "rc") "; " cmd))))
            shell)))))

(deftest a-host-s-name-tells-it-apart-only-from-a-machine-whose-own-is-known
  (is (= "devbox" (#'desk/told-apart "devbox" "mac")))
  (is (nil? (#'desk/told-apart "mac" "mac")))
  (is (nil? (#'desk/told-apart "devbox" nil)) "this machine may be called that too"))

(deftest a-desk-launch-agent-runs-the-runtime-form-and-replaces-nothing-silently
  (let [dir   (str (fs/create-temp-dir {:prefix "desk-la-"}))
        local {:clutch "mothership" :bb "/opt/homebrew/bin/bb" :checkout "/Users/p/nido-cutover"
               :path "/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin" :home "/Users/p"
               :log "/Users/p/Library/Logs/nido-desk-mothership.log"}
        args  (fn [text] (mapv second (re-seq #"<string>([^<]*)</string>"
                                              (second (re-find #"(?s)<array>(.*)</array>" text)))))]
    (try
      (testing "this machine's runtime: the desk reads the clutch's cli container over docker exec"
        (let [text (desk/launch-agent-plist local)]
          (is (str/includes? text "<string>dev.nido.desk.mothership</string>"))
          (is (= ["/opt/homebrew/bin/bb" "nido:desk" ":container" "nido-mothership-cli"] (args text)))
          (is (str/includes? text "<key>WorkingDirectory</key>\n  <string>/Users/p/nido-cutover</string>"))
          (is (str/includes? text "<key>KeepAlive</key>\n  <true/>"))))
      (testing "another machine's runtime: over ssh, its dashboard forwarded"
        (is (= ["/opt/homebrew/bin/bb" "nido:desk" ":container" "nido-brian-cli" ":host" "devbox" ":dashboard-port" "12800"]
               (args (desk/launch-agent-plist (assoc local :clutch "brian" :host "devbox" :dashboard-port 12800))))))
      (testing "text is escaped as XML"
        (is (str/includes? (desk/launch-agent-plist (assoc local :checkout "/a&b<c")) "<string>/a&amp;b&lt;c</string>")))
      (testing "written into the LaunchAgents dir; a plist it replaces is kept beside it, once"
        (let [old (str (fs/path dir "dev.nido.desk.brian.plist"))
              _   (spit old "<plist>host form</plist>")
              b   (assoc local :clutch "brian" :host "devbox" :dashboard-port 12800)
              r   (desk/write-launch-agent! dir b)]
          (is (= old (:plist r)))
          (is (= "dev.nido.desk.brian" (:label r)))
          (is (= (desk/launch-agent-plist b) (slurp old)))
          (is (= "<plist>host form</plist>" (slurp (:kept r))) "the desk it ran can be put back")
          (desk/write-launch-agent! dir (assoc b :dashboard-port 12801))
          (is (= "<plist>host form</plist>" (slurp (:kept r))) "an earlier one kept is never replaced")
          (is (empty? (fs/glob dir ".*.tmp")) "no temp file left")))
      (testing "a first install keeps nothing"
        (is (nil? (:kept (desk/write-launch-agent! dir local))))
        (is (fs/exists? (fs/path dir "dev.nido.desk.mothership.plist"))))
      (finally (fs/delete-tree dir)))))

(deftest on-the-persons-machine-a-clutch-its-old-home-resolves-is-not-one-the-desk-holds
  ;; the Mac keeps its host-era clutches.edn and homes after the cutover, so a clutch resolves
  ;; there; no driver encloses outside nido's runtime, so a desk that took it for one it holds
  ;; would ask for an operator Enclosure and never connect
  (when-not (= "1" (System/getenv "NIDO_RUNTIME"))
    (with-redefs [clutch/current (constantly [:clutch {:name "mothership" :home "/Users/p/.nido/homes/mothership"}])]
      (is (false? (#'desk/holds-clutch?))))
    (with-redefs [clutch/current (constantly [:legacy "/Users/p/.nido"])]
      (is (false? (#'desk/holds-clutch?))))))
