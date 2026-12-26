(ns nido.session.briefed-commands-test
  "Every command a session's briefing, a project's briefing or a skill or agent of nido's tells an
   agent to run is one the runtime's image holds: a turn runs in a container of that image, whose
   PATH is all it has."
  (:require
   [babashka.fs :as fs]
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.session.launcher :as launcher]
   [nido.session.links :as links]
   [nido.session.state :as state]))

(def ^:private installed-by
  "Each command agents are told to run, and what in the toolchain image's Dockerfile puts it on PATH;
   :base for one of the base image's own (Ubuntu's essential packages, and mawk) or the shell's."
  {"bb"              #"tar xzf /tmp/bb\.tgz -C /usr/local/bin"
   "claude"          #"(?s)for b in claude [^;]*; do .{0,300}> /opt/nido/bin/\$b"
   "clj-nrepl-eval"  #"> /opt/nido/bin/clj-nrepl-eval"
   "clojure"         #"/opt/nido/tools/clojure/bin/clojure \S+ /opt/nido/bin/"
   "gh"              #"mv \S+/bin/gh /usr/local/bin/gh"
   "git"             #"install -y --no-install-recommends git="
   "jj"              #"tar xzf /tmp/jj\.tgz -C /usr/local/bin"
   "jq"              #"(?m)^\s+curl [^\n]* jq "
   "nido"            #"COPY nido /usr/local/bin/nido"
   "notion"          #"tar xzf /tmp/notion\.tgz -C /usr/local/bin notion"
   "awk"             :base
   "cat"             :base
   "cd"              :base
   "diff"            :base
   "echo"            :base
   "exit"            :base
   "grep"            :base
   "mkdir"           :base
   "sed"             :base
   "sort"            :base})

(def ^:private shell-words
  "The words of the shell's own grammar a command may stand after."
  #{"do" "done" "elif" "else" "fi" "if" "then"})

(defn- commands-of-script
  "The word at each command's place of shell text `s`. What it quotes, comments, or feeds a command by
   a here-document is no command."
  [s]
  (let [bare (-> s
                 (str/replace #"\\\n" " ")
                 (str/replace #"(?s)(<<-?\s*['\"]?(\w+)['\"]?[^\n]*)\n.*?\n\s*\2(?=\s|$)" "$1")
                 ;; a comment or a string is no command, but what a double-quoted one substitutes is
                 (str/replace #"(?s)\"(?:\$\([^()]*\)|[^\"\\]|\\.)*\"|'[^']*'|(?<!\S)#[^\n]*"
                              (fn [q] (str (when-not (str/starts-with? q "#") "Q") (when (str/starts-with? q "\"")
                                                 (apply str (map #(str "\n" (second %) "\n") (re-seq #"\$\(([^()]*)\)" q))))))))]
    (for [seg   (str/split bare #"\n|&&|\|\||[|;(]|\$\(")
          :let  [w (first (drop-while #(or (re-matches #"[A-Za-z_]+=.*|!|\{" %) (shell-words %))
                                      (remove str/blank? (str/split seg #"\s+"))))]
          :when (and w (re-matches #"[a-z][a-z0-9-]*" w))]
      w)))

(defn- commands-told
  "The commands markdown `text` tells its reader to run: each command of its fenced shell blocks, and
   each code span that is a word and then an option."
  [text]
  (let [fence #"(?ms)^[ \t]*```([a-z]*)[^\n]*\n(.*?)^[ \t]*```"
        prose (str/replace text fence "")]
    (set (concat (mapcat (fn [[_ lang body]] (when (#{"bash" "sh" "zsh" "shell"} lang) (commands-of-script body)))
                         (re-seq fence text))
                 (keep (fn [[_ word]] word)
                       (re-seq #"`([a-z][a-z0-9-]*)[ \n]--?[a-zA-Z][^`]*`" prose))))))

(defn- native
  "nido's own markdown under .claude/`sub`, never what it links of a project's."
  [sub]
  (->> (fs/list-dir (fs/path ".claude" sub))
       (remove fs/sym-link?)
       (mapcat #(if (fs/directory? %) (fs/glob % "**.md") [%]))
       (map str)))

(defn- session-briefing []
  (let [tmp (str (fs/create-temp-dir))]
    (try
      (spit (str (fs/path tmp "services.edn"))
            (pr-str {:container "nido-m-p-s" :repl {:host "s.p" :port 7888} :exports {}}))
      (with-redefs [state/instance-state-dir (constantly tmp)
                    state/read-registry      (constantly {"/wt" {:project-name "p" :session-name "s"}})
                    links/read-links         (constantly [])]
        (launcher/session-briefing "p" "s" "p--s"))
      (finally (fs/delete-tree tmp)))))

(deftest every-command-an-agent-is-told-to-run-is-in-the-image
  (let [told (into {"a session's briefing" (commands-told (session-briefing))}
                   (map (juxt identity (comp commands-told slurp)))
                   (concat (map str (fs/glob "resources/project-briefings" "*.md")) (native "skills") (native "agents")))]
    (is (contains? (told "a session's briefing") "clj-nrepl-eval"))
    (is (contains? (told "resources/project-briefings/brian.md") "clj-nrepl-eval"))
    (doseq [[where commands] told]
      (is (= #{} (set/difference commands (set (keys installed-by)))) where))
    (testing "each command listed is one some text still tells"
      (is (= #{} (set/difference (set (keys installed-by)) (reduce into #{} (vals told))))))))

(deftest the-image-installs-each-of-them
  (let [dockerfile (slurp "resources/runtime/Dockerfile")]
    (doseq [[command how] installed-by :when (not= :base how)]
      (is (re-find how dockerfile) command))))

(deftest a-projects-briefing-names-lines-and-files-its-reader-has
  (let [brian (slurp "resources/project-briefings/brian.md")]
    (is (str/includes? brian "`- nrepl: <host>:<port>`"))
    (is (re-find #"(?m)^- nrepl: s\.p:7888$" (session-briefing)) "the line it names is one the session's briefing has")
    (is (not (re-find #"clj-nrepl-eval(?! --host)" brian)) "the host is given wherever the command is")
    (is (not (str/includes? brian "~/Code/")) "no container has a person's checkouts")
    (doseq [[_ f] (re-seq #"/opt/nido/src/([^`\s]+)" brian)]
      (is (fs/exists? f) f))))
