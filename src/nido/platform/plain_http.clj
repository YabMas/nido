(ns nido.platform.plain-http
  "HTTP/1.1 as nido's Docker gates read it: a request that can be read one way only, or a refusal.
   Two readers of one request — a gate and the server behind it — may disagree wherever the text
   leaves room, and what the second reads was then never judged by the first. So nothing is
   tolerated, corrected or guessed here, and what is passed on is written anew from what was read.

   A request is accepted where all of this holds (`read-head`, `parse-head`):
   - its head is printable ASCII, ended by CRLF CRLF within `head-limit` bytes; no CR or LF stands
     alone, and there is no tab;
   - its first line is METHOD SP TARGET SP HTTP/1.1, the method in capitals, one space between;
   - its target begins with one slash and is a path of letters, digits and . _ ~ : @ / - with no
     empty, `.` or `..` segment and nothing escaped, then at most one query;
   - its query is key=value pairs joined by &, none empty, no key twice, each escape %XX, the
     decoded text UTF-8 with no control character; no `;` and no `#`;
   - each header is a name, a colon straight after it, and a value; none is folded and none is
     repeated but `repeatable`; spaces round a value are dropped, and no other character is; one Host,
     which names a host or nothing;
   - its body is framed by one Content-Length (digits alone) or by Transfer-Encoding: chunked, not
     both; a chunk's size is hex digits alone, and no trailer follows the last;
   - it expects nothing but 100-continue.

   HIDES the text of a head, the framing of a body, and how each is refused."
  (:require [clojure.string :as str])
  (:import [java.io ByteArrayOutputStream InputStream]
           [java.net URLEncoder]
           [java.nio.charset StandardCharsets]))

(def ^{:malli/schema :int} head-limit
  "The most bytes a request's head may hold: a registry's credentials in one header fit well inside."
  65536)

(def ^:private repeatable
  "The headers one request may carry more than once, each value passed on, in order: BuildKit's
   session names each gRPC method it answers in one of its own, and a Docker client that follows the
   runtime's events (every `docker compose up`) says each answer type it takes in an Accept of its
   own. No rule reads either."
  #{"x-docker-expose-session-grpc-method" "accept"})

(defn ^{:malli/schema [:=> [:cat :string] :any]}
  refuse!
  "Throw the refusal of a request, `why`: an ex-info whose data is {:refused why}."
  [why]
  (throw (ex-info why {:refused why})))

(defn ^{:malli/schema [:=> [:cat :any] [:maybe :map]]}
  read-head
  "The head of the request on stream `in`, through its blank line, as {:head text}, or
   {:refused why}; nil where the stream ends before its first byte. It stops at the first byte no
   head may hold."
  [^InputStream in]
  (let [buf (ByteArrayOutputStream.)]
    ;; `n` counts the head's last bytes that spell CR LF CR LF
    (loop [n 0]
      (let [b (.read in)]
        (cond
          (neg? b) (when (pos? (.size buf)) {:refused "the request's head is cut off"})
          (>= (.size buf) head-limit) {:refused (str "the request's head is longer than " head-limit " bytes")}
          (and (odd? n) (not= b 10)) {:refused "a carriage return stands alone in the request's head"}
          (and (= b 10) (even? n)) {:refused "a line of the request's head ends in a bare line feed"}
          (not (or (= b 13) (= b 10) (<= 0x20 b 0x7E))) {:refused "the request's head holds a character other than printable ASCII"}
          :else (do (.write buf b)
                    (let [n (if (or (= b 13) (= b 10)) (inc n) 0)]
                      (if (= n 4) {:head (.toString buf "ISO-8859-1")} (recur n)))))))))

(defn- decoded
  "Query text `s` with its escapes and + read, or nil where one is malformed, or the text is not
   UTF-8 or holds a control character."
  [^String s]
  (let [out (ByteArrayOutputStream.) n (count s)]
    (loop [i 0]
      (if (< i n)
        (let [c (.charAt s i)]
          (cond
            (= c \%) (let [h (when (<= (+ i 3) n) (subs s (inc i) (+ i 3)))]
                       (when (and h (re-matches #"[0-9A-Fa-f]{2}" h))
                         (.write out (Integer/parseInt h 16))
                         (recur (+ i 3))))
            (= c \+) (do (.write out 32) (recur (inc i)))
            :else (do (.write out (int c)) (recur (inc i)))))
        (let [b (.toByteArray out) t (String. b StandardCharsets/UTF_8)]
          (when (and (java.util.Arrays/equals b (.getBytes t StandardCharsets/UTF_8))
                     (not (re-find #"[\x00-\x1f\x7f]" t)))
            t))))))

(defn ^{:malli/schema [:=> [:cat [:maybe :string]] :map]}
  parse-query
  "Raw query `q` as {:params {key value}}, or {:refused why} where it can be read two ways. Pure."
  [q]
  (if (or (nil? q) (= "" q))
    {:params {}}
    (if-not (re-matches #"[A-Za-z0-9._~:/@!$'()*,+=&%?\[\]{}\"-]+" q)
      {:refused "the request's query holds a character that must be escaped"}
      (let [pairs (for [kv (str/split q #"&" -1) :let [[k v] (str/split kv #"=" 2)]]
                    [(decoded k) (some-> v decoded) v])
            twice (keep (fn [[k n]] (when (< 1 n) k)) (frequencies (map first pairs)))]
        (cond
          ;; a server reads `?flag` as an empty value, as true, or as none given
          (some #(nil? (peek %)) pairs) {:refused "the request's query holds a parameter with no ="}
          (some #(or (nil? (first %)) (nil? (second %))) pairs)
          {:refused "the request's query holds an escape that cannot be read"}
          (some #(not (re-matches #"[A-Za-z][A-Za-z0-9_-]*" (first %))) pairs)
          {:refused "the request's query holds a parameter with no plain name"}
          (seq twice) {:refused (str "a request repeats its parameter " (str/join "," (sort twice)))}
          :else {:params (into {} (map pop) pairs)})))))

(defn ^{:malli/schema [:=> [:cat :map] :string]}
  query-string
  "Parameters `params` as a query, every character outside letters, digits and . _ * - escaped. Pure."
  [params]
  (str/join "&" (for [[k v] params]
                  (str (URLEncoder/encode (str k) "UTF-8") "=" (URLEncoder/encode (str v) "UTF-8")))))

(defn ^{:malli/schema [:=> [:cat :map :string] [:maybe :string]]}
  header
  "The value of header `k` (lower case) of a parsed request or answer, or nil. Pure."
  [m k]
  (some (fn [[hk v]] (when (= k (str/lower-case hk)) v)) (:headers m)))

(defn- framing-of
  "How a request with `headers` frames its body: {:framing nil | {:length n} | {:chunked true}},
   or {:refused why}."
  [headers]
  (let [of (fn [n] (header {:headers headers} n))
        cl (of "content-length") te (of "transfer-encoding")]
    (cond
      (and cl te) {:refused "a request gives both a Content-Length and a Transfer-Encoding"}
      (of "trailer") {:refused "a request announces a trailer"}
      (and te (not= "chunked" te)) {:refused "a request's Transfer-Encoding is not chunked, exactly"}
      (and cl (not (re-matches #"0|[1-9][0-9]{0,14}" cl))) {:refused "a request's Content-Length is not a plain number"}
      te {:framing {:chunked true}}
      cl {:framing {:length (parse-long cl)}}
      :else {:framing nil})))

(def ^:private plain-host
  "What a Host names: a name or an IPv4 address, or an IPv6 one in brackets, each with a port or none; or
   nothing, as a client that dials no name says it (buildx)."
  #"|([A-Za-z0-9._~%-]+|\[[0-9A-Fa-f:.]+\])(:[0-9]{1,5})?")

(defn ^{:malli/schema [:=> [:cat :string] :map]}
  parse-head
  "Request head `head` (`read-head`'s) as {:method :path :params :headers [[name value] …]
   :framing}, or {:refused why} where it is not plain — the namespace states what is. Pure."
  [head]
  (let [[line & lines] (str/split (subs head 0 (max 0 (- (count head) 4))) #"\r\n" -1)
        [_ method path q] (re-matches #"([A-Z]{1,16}) (/[A-Za-z0-9._~:@/-]*)(?:\?([^ #;]*))? HTTP/1\.1" line)
        headers (map #(re-matches #"([!#$%&'*+.^_`|~0-9A-Za-z-]+):(.*)" %) lines)]
    (cond
      (nil? method) {:refused "the request's first line is not a method in capitals, a plain path (nothing escaped) and HTTP/1.1"}
      (re-find #"//|/\.\.?(/|$)" path) {:refused "the request's path holds an empty or a dot segment"}
      (some nil? headers) {:refused "a line of the request's head is no plain header"}
      :else
      (let [headers (mapv (fn [[_ k v]] [k (str/replace v #"^ +| +$" "")]) headers)
            twice (->> headers (map (comp str/lower-case first)) (remove repeatable) frequencies
                       (keep (fn [[k n]] (when (< 1 n) k))) sort)
            {:keys [params] qwhy :refused} (parse-query q)
            {:keys [framing] fwhy :refused} (framing-of headers)
            host   (header {:headers headers} "host")
            expect (header {:headers headers} "expect")]
        (cond
          (seq twice) {:refused (str "a request repeats its header " (str/join "," twice))}
          qwhy {:refused qwhy}
          fwhy {:refused fwhy}
          (nil? host) {:refused "a request names no Host"}
          (not (re-matches plain-host host)) {:refused "a request's Host is not a plain name or address"}
          (and expect (not= "100-continue" expect)) {:refused "a request expects something other than 100-continue"}
          :else {:method method :path path :params params :headers headers :framing framing})))))

;; ── bodies ───────────────────────────────────────────────────────────────────

(defn- cut! [] (throw (ex-info "the body is cut off" {:cut true})))

(defn- pass-n!
  "Hand the next `n` bytes of `in` to `f` (a byte array and how many of it) as they arrive."
  [^InputStream in n f]
  (let [buf (byte-array (int (min 65536 (max 1 n))))]
    (loop [left n]
      (when (pos? left)
        (let [r (.read in buf 0 (int (min left (alength buf))))]
          (when (neg? r) (cut!))
          (f buf r)
          (recur (- left r)))))))

(defn- crlf! [^InputStream in]
  (let [a (.read in) b (.read in)]
    (when (or (neg? a) (neg? b)) (cut!))
    (when-not (and (= 13 a) (= 10 b)) (refuse! "a chunk of the request's body does not end where its size says"))))

(defn- chunk-size
  "The size line of the next chunk on `in`: one to eight hex digits, then CRLF, and nothing else."
  [^InputStream in]
  (loop [s ""]
    (let [b (.read in)]
      (cond
        (neg? b) (cut!)
        (and (= 13 b) (seq s)) (if (= 10 (.read in)) (Long/parseLong s 16) (refuse! "a chunk's size is not plain"))
        (and (< (count s) 8) (re-matches #"[0-9A-Fa-f]" (str (char b)))) (recur (str s (char b)))
        :else (refuse! "a chunk's size is not plain")))))

(defn ^{:malli/schema [:=> [:cat :any [:maybe :map] :any] :nil]}
  each-part!
  "Hand every part of the body `framing` declares on `in` to `f` (a byte array and how many of it),
   as it arrives, reading nothing after it. Throws {:refused why} at framing that is not plain and
   {:cut true} at a stream that ends inside the body."
  [in framing f]
  (cond
    (:chunked framing) (loop []
                         (let [n (chunk-size in)]
                           (if (zero? n)
                             ;; a trailer would stand here, and is not plain
                             (crlf! in)
                             (do (pass-n! in n f) (crlf! in) (recur)))))
    (:length framing) (pass-n! in (:length framing) f))
  nil)

(defn ^{:malli/schema [:=> [:cat :any [:maybe :map] :int] :any]}
  read-body
  "The body `framing` declares on `in`, whole, as a byte array of at most `limit` bytes; a larger
   one is refused ({:refused why}) before room is made for it."
  [in framing limit]
  (let [out (ByteArrayOutputStream.)
        over! #(refuse! (str "the request's body is larger than " limit " bytes"))]
    (when (< limit (or (:length framing) 0)) (over!))
    (each-part! in framing (fn [^bytes b n]
                             (when (< limit (+ (.size out) (long n))) (over!))
                             (.write out b 0 (int n))))
    (.toByteArray out)))

(defn ^{:malli/schema [:=> [:cat [:maybe :map] :any] :map]}
  body-writer
  "How to write a body under `framing` to `write!` (a function of a byte array): {:part f, a
   function of a byte array and how many of it, as `each-part!` calls; :end g, called once the body
   is whole}. Chunks are written anew."
  [framing write!]
  (let [ascii #(.getBytes ^String % StandardCharsets/US_ASCII)
        cut   (fn [^bytes b n] (java.util.Arrays/copyOf b (int n)))]
    (if (:chunked framing)
      ;; a chunk is one write: in three, each would wait for the last one's acknowledgement
      {:part (fn [^bytes b n]
               (let [o (ByteArrayOutputStream.)]
                 (.write o ^bytes (ascii (str (Long/toHexString n) "\r\n")))
                 (.write o b 0 (int n))
                 (.write o ^bytes (ascii "\r\n"))
                 (write! (.toByteArray o))))
       :end  #(write! (ascii "0\r\n\r\n"))}
      {:part (fn [b n] (write! (cut b n))) :end (constantly nil)})))

;; ── answers ──────────────────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :any :string] [:maybe :map]]}
  read-answer
  "The head of the server's answer to a request of `method` on `in`, as {:status code :reason text
   :headers :framing}, :framing {:length n}, {:chunked true}, {:to-end true} or, where the answer
   has no body, nil; a passing 1xx answer is skipped. nil where the server closed without one. The
   server is trusted: only what a client sends is held to being plain."
  [^InputStream in method]
  (loop []
    (let [buf (ByteArrayOutputStream.)
          head (loop [last4 0]
                 (let [b (.read in)]
                   (when-not (or (neg? b) (< (* 4 head-limit) (.size buf)))
                     (.write buf b)
                     (let [l (bit-and (bit-or (bit-shift-left last4 8) b) 0xFFFFFFFF)]
                       (if (= l 0x0D0A0D0A) (.toString buf "ISO-8859-1") (recur l))))))]
      (when head
        (let [[line & lines] (str/split-lines (str/trim head))
              [_ status reason] (str/split line #" " 3)
              headers (vec (for [h lines :let [[k v] (str/split h #":" 2)] :when v] [(str/trim k) (str/trim v)]))
              m {:status status :reason (or reason "") :headers headers}]
          (if (and (re-matches #"1\d\d" (str status)) (not= "101" status))
            (recur)
            (assoc m :framing
                   (cond
                     (or (= "HEAD" method) (#{"204" "304"} status)) nil
                     (some-> (header m "transfer-encoding") str/lower-case (str/includes? "chunked")) {:chunked true}
                     (header m "content-length") {:length (parse-long (header m "content-length"))}
                     :else {:to-end true}))))))))
