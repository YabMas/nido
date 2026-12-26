(ns nido.ui.live
  "Push the fragments a page shows when what they read changes, over one stream per tab.

   A page names the fragments it keeps current with `site`: each element carries its fragment's
   URL and a backstop period. The page opens one stream, `/_live`, naming every such fragment it
   holds now, and opens it again when that set changes (a pane that follows the reading position
   names another URL). The stream renders each fragment as its poll would — the same request,
   through the same handler — inside a traced read of the core, sends it, and from then on renders
   it again when a commit the feed delivers touches what that render read, or when its backstop
   period has passed. A render equal to the last one sent is not sent.

   The backstop stands for what a fragment reads outside the core's streams (run history, session
   ports, files): those move without a commit, so until each is announced the fragment is rendered
   on the period it was polled at. A heartbeat every few seconds says the stream is alive; while it
   is silent the page polls each fragment itself, so a stream that cannot be opened costs nothing
   but the push.

   Every stream is served by one thread: commits are coalesced for `coalesce-ms` and each fragment
   is rendered at most once a pass."
  (:require [clojure.string :as str]
            [nido.coordinator.work :as work]
            [nido.libraries.ui.action :as action]
            [nido.libraries.ui.wire :as wire]
            [org.httpkit.server :as http]))

(def ^:private beat-ms
  "How often a stream says it is alive. The page polls by itself once it has not heard one for
   `silent-ms`."
  5000)

(def ^:private silent-ms 15000)

(def ^:private coalesce-ms
  "How long a pass waits after a commit for the commits landing with it."
  50)

;; ── the page side ────────────────────────────────────────────────────────────

(def ^{:malli/schema :string} signal-init
  "The signals the stream and the polls standing in for it share, as entries of the page's signal
   object: which fragments the open stream names (`_liveKey`, `_liveNext` the set as it is now),
   the last heartbeat and when it was heard. Underscored, so no request sends them."
  "_liveKey: '', _liveNext: '', _liveBeat: 0, _liveSeen: 0")

(defn ^{:malli/schema [:=> [:cat :int :string] :map]}
  site
  "Attributes keeping an element current from fragment `url` (a `/_fragment/` path with its query):
   named to the tab's stream, which pushes it, and polled every `period-s` seconds while that
   stream is silent or the tab has none. A hidden tab polls nothing."
  [period-s url]
  {:data-live (str period-s ":" url)
   (keyword (str "data-on-interval__duration." period-s "s"))
   (str "!document.hidden && Date.now() - $_liveSeen > " silent-ms " && " (action/request :get url))})

(def ^{:malli/schema :map} opener
  "Attributes of the one element per page that opens the tab's stream, naming every `site` the page
   holds, and opens it again — the runtime cancels the stream it replaces — whenever that set
   changes. Looked at five times a second: until the stream naming a pane's new position replaces
   the old one, a render the old one pushes puts the pane back where it was. It reconnects whatever ended it; a hidden tab closes it and opens it again when shown.
   Each heartbeat it receives is noted as the time the stream was last heard."
  {:data-on-interval__duration.200ms
   (str "!document.hidden && ($_liveNext = [...document.querySelectorAll('[data-live]')]"
        ".map(e => 'f=' + encodeURIComponent(e.dataset.live)).sort().join('&'))"
        " !== $_liveKey && ($_liveKey = $_liveNext,"
        " @get('/_live?' + $_liveKey,"
        " {retry: 'always', retryMaxCount: 1000000000, filterSignals: {include: /^$/}}))")
   :data-effect "$_liveBeat && ($_liveSeen = Date.now())"})

;; ── streams ──────────────────────────────────────────────────────────────────

(defonce ^{:private true
           :doc "Each open stream, by its channel: {:req :frags {url {:period-ms :due :reads :sent}}
  :beat}. :due is when its backstop next renders it; :sent the last render sent."}
  streams
  (atom {}))

(defonce ^{:private true
           :doc "The stream keys committed since the last pass, or ::all once a catch-up ended."}
  touched
  (atom #{}))

(defonce ^:private wake (Object.))

(defn- ring! []
  (locking wake (.notifyAll wake)))

(defn- pending?
  "Whether a commit or a catch-up waits for a pass."
  []
  (let [t @touched] (or (= ::all t) (boolean (seq t)))))

(defn- note-commit! [k]
  (swap! touched #(cond (= ::all %) % (nil? k) ::all :else (conj % k)))
  (ring!))

(defn- parse-frags
  "The fragments a stream request names, {url period-ms}: each `f` parameter `<seconds>:<url>`
   whose URL is a fragment path. Anything else is ignored."
  [query-string]
  (into {}
        (keep (fn [pair]
                (let [[k v] (str/split pair #"=" 2)]
                  (when (and (= "f" k) v)
                    (let [s (java.net.URLDecoder/decode ^String v "UTF-8")
                          [_ secs url] (re-matches #"(\d+):(/_fragment/.*)" s)]
                      (when url [url (* 1000 (parse-long secs))]))))))
        (some-> query-string (str/split #"&"))))

(defn- body-text [body]
  (cond (string? body) body
        (sequential? body) (apply str body)
        :else nil))

(defn- render
  "The fragment at `url` as its poll answers it on `req`'s connection, and what that read:
   [text reads], text nil when the answer is not a stream body."
  [handler req url]
  (let [[path q] (str/split url #"\?" 2)
        [resp reads] (work/traced-render
                      #(handler (assoc req :request-method :get :uri path :query-string q)))]
    [(when (= 200 (:status resp)) (body-text (:body resp))) reads]))

(defn- due?
  [{:keys [due reads]} now ks]
  (or (>= now due)
      (= ::all ks)
      (and (seq ks) (work/touches? reads ks))))

(def ^:private slow-render-ms
  "A render slower than this is said: every stream waits on it."
  2000)

(defn- render-once
  "`render`, answered once per pass for each fragment and connection it is asked on — the
   fragments read nothing of a request but its path, query and focus cookie, so two tabs on one
   page share one render — and said when it fails or is slow."
  [rendered handler req url]
  (let [k [url (get-in req [:headers "cookie"])]]
    (if-let [r (get @rendered k)]
      r
      (let [t0 (System/currentTimeMillis)
            r  (try (render handler req url)
                    (catch Throwable t
                      (println "[nido] live render of" url "failed:" (.getMessage t))
                      [nil {}]))
            ms (- (System/currentTimeMillis) t0)]
        (when (> ms slow-render-ms) (println "[nido] live render of" url "took" ms "ms"))
        (vswap! rendered assoc k r)
        r))))

(defn- pass!
  "Render every fragment a commit since the last pass touched or whose backstop is due, send what
   differs from what its stream was last sent, and beat each stream due one. Drops a stream whose
   channel no longer takes a send."
  [handler]
  (let [ks       (first (reset-vals! touched #{}))
        now      (System/currentTimeMillis)
        rendered (volatile! {})]
    (doseq [[ch {:keys [req frags beat]}] @streams]
      (let [alive (volatile! true)
            send! #(when-not (http/send! ch % false) (vreset! alive false))]
        ;; the heartbeat first: a page polls until it has heard one
        (when (>= (- now beat) beat-ms)
          (send! (wire/patch-signals-event (str "{\"_liveBeat\":" now "}")))
          (swap! streams #(cond-> % (contains? % ch) (assoc-in [ch :beat] now))))
        (doseq [[url f] frags :when (and @alive (due? f now ks))]
          (let [[text reads] (render-once rendered handler req url)]
            (when (and text (not= text (:sent f))) (send! text))
            ;; the backstop counts from when the render ended, so a slow pass never leaves
            ;; every backstop already due
            (swap! streams #(cond-> %
                              (contains? % ch)
                              (update-in [ch :frags url] assoc
                                         :reads reads
                                         :due (+ (System/currentTimeMillis) (:period-ms f))
                                         :sent (or text (:sent f)))))))
        (when-not @alive (swap! streams dissoc ch))))))

(defn- next-wait
  "Milliseconds until the soonest backstop or heartbeat, at least 1, at most a beat."
  []
  (let [now (System/currentTimeMillis)
        dues (for [[_ s] @streams
                   t (cons (+ (:beat s) beat-ms) (map :due (vals (:frags s))))]
               t)]
    (max 1 (min beat-ms (- (reduce min (+ now beat-ms) dues) now)))))

(defonce ^:private runner (atom nil))

(defn- start-runner!
  "Start the thread serving every stream, once: it waits for a commit or the soonest due render,
   lets the commits landing together arrive, and makes a pass."
  [handler]
  (when (compare-and-set! runner nil :starting)
    (work/on-commit! ::live #'note-commit!)
    (reset! runner
            (doto (Thread.
                   (fn []
                     ;; until interrupted: nothing but a test stops it
                     (loop []
                       (when (try
                               (locking wake
                                 (when-not (pending?)
                                   (.wait wake (long (if (seq @streams) (next-wait) beat-ms)))))
                               (when (pending?) (Thread/sleep (long coalesce-ms)))
                               (pass! @handler)
                               true
                               (catch InterruptedException _ false)
                               (catch Throwable t (println "[nido] live pass failed:" (.getMessage t)) true))
                         (recur)))))
              (.setDaemon true)
              (.setName "nido-live")
              (.start)))))

(defonce ^:private handler-ref (atom nil))

(defn ^{:malli/schema [:=> [:cat :map fn?] :any]}
  stream
  "The response to `/_live`: a stream of the fragments `req` names, each rendered by `handler` as
   its poll would be, sent now and again whenever it changes."
  [req handler]
  (reset! handler-ref handler)
  (start-runner! handler-ref)
  (let [frags (parse-frags (:query-string req))]
    (http/as-channel
     req
     {:on-open  (fn [ch]
                  (http/send! ch {:status 200 :headers {"Content-Type"  "text/event-stream"
                                                        "X-Content-Type-Options" "nosniff"
                                                        "Cache-Control" "no-cache"}} false)
                  (swap! streams assoc ch
                         {:req   (dissoc req :async-channel :body)
                          :frags (into {} (map (fn [[u p]] [u {:period-ms p :due 0 :reads {} :sent nil}])) frags)
                          :beat  0})
                  (ring!))
      :on-close (fn [ch _] (swap! streams dissoc ch))})))
