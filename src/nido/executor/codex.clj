(ns nido.executor.codex
  "The codex adapter, for `nido.coordinator.agent/launch!`'s one-shot call only: codex runs no Turn.

   A call given as nido's data — prompt, answer schema, a read-only tools profile — becomes one
   `codex exec` command line, held to reading by the call's container or, where there is none, by
   codex's own sandbox, and the log it streams is read back as the call's report: its answer,
   why it could not run (quota, rate limit, credential, capacity, in the vendor's words), whether a
   command it ran failed, its token usage, and the conversation codex started, by the id its
   stream's `session id:` line prints. A run whose stream degenerates — a whitespace run or a line past any answer's size — is stopped by launch!'s watch
   on its output, which asks `degenerate` here.

   Everything codex-specific stays here: its flags and sandbox, its output-schema and last-message
   files, its log format — the `session id:` line among it — and the signatures of its vendor's refusals."
  (:require [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [nido.platform.sealed :as sealed]))

(defn- answer-file
  "Where codex writes a call's last message — its answer — beside the log at `log-path`."
  [log-path]
  (str log-path ".answer"))

(defn- schema-file
  "Where a call's answer schema is written for codex, beside the log at `log-path`."
  [log-path]
  (str log-path ".schema.json"))

(defn- stamp-line
  "`line` as the log keeps it: codex's `exec` header stamped with the time it was read, since
   codex's log carries no clock of its own and the command a judge sat in is otherwise found only
   by its place in the stream."
  [line]
  (if (= "exec" line)
    (str "exec " (.truncatedTo (java.time.Instant/now) java.time.temporal.ChronoUnit/SECONDS))
    line))

(defn ^{:malli/schema [:=> [:cat :map] :map]} call-argv
  "What runs one one-shot call: {:argv :stdin :files :clears :line}, or {:refused <why>} for a call codex
   cannot make. The prompt goes in on stdin, with `-` as the positional prompt. Its commands run in
   codex's own read-only sandbox — but where the call's container holds it to reading (:contained?),
   in none: codex's makes a namespace, which a container of the runtime may not, so every command
   would fail. There :reads-only says what the call writes all the same: its answer, and codex's own
   home. Either way it reads the whole disk, so :readable needs no granting; a call that needs to
   write, one with no tools at all (its sandbox still runs commands), or a resume handle, is one
   it cannot make. Its last message goes to a file beside the
   log, the schema (when the call has one) to another, and both are cleared before it starts so
   an earlier attempt's answer is never read as this one's. :line is how each line of its stream
   is kept in the log (`stamp-line`)."
  [{:keys [first-message system-prompt schema tools log-path session-id model bin contained?]}]
  (cond
    (not= :read-only tools)
    {:refused (str "codex runs read-only calls only, not " (pr-str (or tools :full)))}

    session-id
    {:refused "codex calls cannot be resumed"}

    :else
    (cond->
      {:argv   (cond-> [(or bin "codex") "exec" "--skip-git-repo-check"
                        "-s" (if contained? "danger-full-access" "read-only")]
                 schema                (into ["--output-schema" (schema-file log-path)])
                 (string? model)       (into ["-m" model])
                 true                  (into ["-o" (answer-file log-path) "-"]))
       ;; codex exec takes no system prompt of its own; one a call carries goes ahead of its prompt.
       :stdin  (str (when system-prompt (str system-prompt "\n\n")) first-message)
       :files  (cond-> {} schema (assoc (schema-file log-path) schema))
       :clears [(answer-file log-path)]
       :line   stamp-line}
      ;; an empty answer file is none (`read-call`); it is there because a container is given only
      ;; what exists to write
      contained? (-> (assoc-in [:files (answer-file log-path)] "")
                     (assoc :reads-only {:agent-home "codex" :writes [(answer-file log-path)]})))))

(def ^:private degenerate-whitespace-run
  "How many whitespace characters in a row end a reading as degenerate. A judge's answer is a few
   kilobytes of JSON and a command's output is source text; neither holds a blank run this long.
   A runaway answer does: 15.8 million spaces after 14 KB of valid JSON, generated for thirty
   minutes until codex's own next request was refused for its size."
  65536)

(def ^:private degenerate-line-chars
  "How long one line of the stream may grow before the reading is degenerate, whatever it holds —
   well under the 10 MiB a codex request may carry, which a final message past it can only fail."
  (* 4 1024 1024))

(def ^:private whitespace-run
  (re-pattern (str "\\s{" (inc degenerate-whitespace-run) "}")))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :keyword]]} degenerate
  "Why `line` of a running call's stream — a line as far as it has been written, run on over the
   blank lines before it — shows it degenerate: :line-cap or :whitespace-run; nil when it does
   not."
  [line]
  (cond (> (count line) degenerate-line-chars) :line-cap
        (re-find whitespace-run line)          :whitespace-run))

(def ^:private unavailability-signatures
  "What codex prints when the agent could not be run, as against when it ran and the call failed.

   Each row is a phrase codex emits for a condition outside the call — a billing quota, a rate
   limit, a credential, the model being at capacity — or for an answer too large to send back,
   which is the model sampling a degenerate reply. What they share is that the run says nothing
   about what it was asked.

   Literal vendor phrasing, and deliberately narrow. A looser pattern that also matched an ordinary
   failure would report a working agent as an absent one. A phrase codex re-words falls back to the
   unclassified reading, which costs a classification and nothing else — the cheap direction.

   Rows are matched against a line with its typographic punctuation made ASCII, so a row is written
   with a plain apostrophe and survives codex switching between ' and ’. Order decides ties."
  [{:signal :usage-limit  :re #"(?i)hit your usage limit"}
   {:signal :usage-limit  :re #"(?i)usage limit reached"}
   {:signal :rate-limited :re #"(?i)429 too many requests"}
   {:signal :capacity     :re #"(?i)selected model is at capacity"}
   {:signal :degenerate-output :re #"(?i)string too long.*maximum length"}
   {:signal :unauthorized :re #"(?i)401 unauthorized"}
   {:signal :unauthorized :re #"(?i)\bnot logged in\b"}])

(def ^:private tail-chars
  "How much of the END of a log to classify against. The line saying how the run stopped is the
   last thing in it; reading the body would match an agent DISCUSSING a rate limit in what it was
   reading."
  8192)

(defn- log-text
  "The log at `log-path` from byte `from` on, as text; nil when it cannot be read."
  [log-path from]
  (try
    (sealed/read-text log-path from)
    (catch Throwable _ nil)))

(defn- log-tail [s n]
  (when s
    (cond-> s (> (count s) n) (subs (- (count s) n)))))

(defn- ascii-punctuation [line]
  (str/replace line #"[\x{2018}\x{2019}\x{201C}\x{201D}]"
               {"‘" "'" "’" "'" "“" "\"" "”" "\""}))

(defn- unavailability
  "Why the agent could not be run, read out of `tail` — {:signal :message :retry-at} with the line
   VERBATIM, the only place the remedy and the reset hour exist — or nil. The LAST matching line,
   because codex retries internally and narrates each attempt."
  [tail]
  (when tail
    (let [lines (str/split-lines tail)]
      (some (fn [{:keys [signal re]}]
              (when-let [line (some-> (last (filter #(re-find re (ascii-punctuation %)) lines)) str/trim)]
                (let [when-back (second (re-find #"(?i)try again at (.+?)\.?\s*$" line))]
                  (cond-> {:signal signal :message line}
                    when-back (assoc :retry-at when-back)))))
            unavailability-signatures))))

(defn- usage-footer?
  "Whether `line` is part of the token count codex prints after a run ends, even a failed one."
  [line]
  (boolean (re-matches #"(?i)tokens used|[\d,]+" line)))

(defn- last-line
  "The line of the log most likely to say why codex stopped: the last line beginning `ERROR`, else
   the last non-blank line before its token-count footer."
  [tail]
  (when-let [lines (some->> tail str/split-lines (map str/trim) (remove str/blank?) reverse
                            (drop-while usage-footer?) seq)]
    (or (first (filter #(str/starts-with? % "ERROR") lines)) (first lines))))

(def ^:private failed-command
  "How codex's stream ends an `exec` block whose command did not succeed: ` exited <n> in <t>`."
  #"(?m)^\s*exited -?\d+ in \d")

(def ^:private exec-header
  "Where codex's stream opens an `exec` block: the bare header (stamped by `stamp-line`) with the
   command on the lines after it, or, in older streams, the command on the header line itself."
  #"(?m)^exec(?:[ ]\d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ)?(?:\n|[ ])")

(def ^:private completed-command
  "An `exec` block's command, over as many lines as it runs to, ended by ` in <dir>` and the line
   saying whether it ` succeeded` or ` exited <n>`."
  #"(?s)\A(.+?) in [^\n]+\n[ \t]*(?:succeeded|exited (-?\d+)) in ")

(def ^:private started-command
  "An `exec` block's command with no completion line after it — the call ended while it ran —
   ended by ` in <dir>` at the end of a line."
  #"(?s)\A(.+?) in /[^\n]*(?:\n|\z)")

(defn- exec-blocks
  "The text of each `exec` block in `log`, from after its header to the next header."
  [log]
  (let [m (re-matcher exec-header log)]
    (loop [ends []]
      (if (.find m)
        (recur (conj ends [(.start m) (.end m)]))
        (mapv (fn [[[_ from] [to _]]] (subs log from to))
              (partition 2 1 (conj ends [(count log) nil])))))))

(defn- tool-calls
  "Every command codex ran in `log`, in order, as the report's tool calls: {:op :shell :command
   :error?}, :error? when it did not succeed. A command still running when the call ended is
   kept, not an error."
  [log]
  (vec (keep (fn [block]
               (if-let [[_ command exit] (re-find completed-command block)]
                 {:op :shell :command command :error? (some? exit)}
                 (when-let [[_ command] (re-find started-command block)]
                   {:op :shell :command command :error? false})))
             (exec-blocks (str log)))))

(defn- tokens-used
  "The rounded total codex prints after `tokens used`, or nil."
  [log]
  (some->> (re-seq #"(?m)^tokens used\s*\n([\d,]+)" (str log)) last second
           (#(str/replace % "," "")) parse-long))

(defn- conversation
  "The conversation codex started, by the id its stream's `session id:` line prints, or nil."
  [log]
  (some->> (re-find #"(?m)^session id:\s*(\S+)" (str log)) second))

(def ^:private block-header
  "A line by which codex's stream opens one of its blocks: its own message (`codex`), a command
   (`exec`, stamped or not), the prompt (`user`), its reasoning (`thinking`) or the token footer."
  #"(?m)^(codex|exec(?: \S+)?|user|thinking|tokens used)$")

(def ^:private concluded-window
  "How much of the end of a log `concluded?` reads for the last block header: well past any prose
   message codex closes a reading with, which runs to a paragraph."
  65536)

(defn ^{:malli/schema [:=> [:cat :string] :boolean]} concluded?
  "Whether the stream at `log-path` ends in codex's own message — it has finished reading and
   said what it found — rather than in a command or nothing at all. A codex that has said so and
   then writes nothing is generating its structured answer, which it does not stream: a long
   schema's answer takes longer than any silence a hung stream is told apart by."
  [log-path]
  (let [size              (.length (io/file (str log-path)))
        tail              (or (log-text log-path (max 0 (- size concluded-window))) "")
        m                 (re-matcher block-header tail)
        [header body-from] (loop [found nil] (if (.find m) (recur [(.group m 1) (.end m)]) found))]
    (boolean (and (= "codex" header)
                  (not (str/blank? (subs tail body-from)))))))

(defn ^{:malli/schema [:function [:=> [:cat :string] :map] [:=> [:cat :string :int] :map]]} read-call
  "The log a call left at `log-path`, with the answer file beside it, read as the call's
   provider-neutral report — what the log alone says; launch! adds the process's exit and budget:
     :status        :answered when codex left an answer — an empty answer file is none —, else
                    :unavailable when its log says it could not be run, else :failed
     :answer        the answer: its JSON parsed when it parses, else its text
     :result-text   the answer's text
     :unavailable   {:signal :message :retry-at}
     :tool-calls    every command it ran (`tool-calls`)
     :tool-failed?  whether a command it ran exited non-zero
     :refused-reads none — it reads the whole disk
     :usage         {:total n :estimate? true} from its rounded footer
     :tokens        that total under the model `codex` and the kind :estimate — all the footer
                    says, by no model or kind of its own
     :session-id    the conversation codex started, as its `session id:` line names it — the id
                    its rollout is named by; absent when the log read holds no such line
     :last-line     the line most likely to say why it stopped

   With `from`, only what the log holds from that byte on is read: the output of the one call
   that started writing there, in a log earlier calls appended to."
  ([log-path] (read-call log-path 0))
  ([log-path from]
  (let [log    (log-text log-path from)
        tail   (log-tail log tail-chars)
        ;; codex leaves the file empty when it is refused before it answers: that is no answer
        ans    (let [s (try (sealed/read-text (answer-file log-path)) (catch Throwable _ nil))]
                 (when-not (str/blank? s) s))
        u      (when-not ans (unavailability tail))
        total  (tokens-used log)
        sid    (conversation log)]
    (cond-> {:status        (cond ans :answered u :unavailable :else :failed)
             :tool-calls    (tool-calls log)
             :tool-failed?  (boolean (some->> log (re-find failed-command)))
             :refused-reads []}
      ans   (assoc :answer (or (try (json/parse-string ans true) (catch Exception _ nil)) ans)
                   :result-text ans)
      u     (assoc :unavailable u)
      total (assoc :usage {:total total :estimate? true} :tokens {"codex" {:estimate total}})
      sid   (assoc :session-id sid)
      (last-line tail) (assoc :last-line (last-line tail))))))
