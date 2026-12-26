(ns nido.ui.server-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [clojure.string :as str]
            [hiccup2.core]
            [nido.session.chat]
            [nido.ui.server :as server]
            [org.httpkit.server]
            [nido.ui.views :as views]
            [nido.coordinator.control]
            [nido.ui.dev :as dev]
            [nido.session.engine]
            [nido.session.lifecycle :as lifecycle]
            [nido.session.state]
            [nido.platform.process :as proc]
            [nido.coordinator.work]
            [nido.platform.project :as project]))

;; A gate resolve runs on a future of its own, as it does in the dashboard; each one a test starts
;; is kept, so the test waits for the resolves themselves rather than for a guessed while.
(def ^:private resolving (atom []))

(use-fixtures :each
  (fn [t]
    (reset! resolving [])
    (binding [server/*run-resolve* (fn [f] (let [fu (future (f))] (swap! resolving conj fu) fu))]
      (t))))

(defn- settled!
  "Wait for every gate resolve this test has started to finish."
  []
  (doseq [f @resolving] (deref f 10000 nil)))

(deftest slow-request-log-logs-only-what-crosses-the-threshold
  ;; The handler is timed, not stubbed with a fake clock: the threshold is read
  ;; from the environment at load, so the only way to assert on it in-process is
  ;; to be genuinely slower than it. Kept at 30ms and one call each way.
  (let [slow (server/wrap-slow-request-log (fn [_] (Thread/sleep 60) {:status 200}))
        fast (server/wrap-slow-request-log (fn [_] {:status 200}))
        line #(with-out-str (%))]
    (with-redefs [server/slow-request-ms 30]
      (let [quiet (line #(fast {:request-method :get :uri "/fast"}))
            loud  (line #(slow {:request-method :get :uri "/workstreams"
                                :query-string "sel=brian:ws-1"}))]
        (is (= "" quiet) "a request under the threshold leaves no line")
        (is (str/includes? loud "/workstreams?sel=brian:ws-1")
            "the line names the path AND the query, which is what identifies the screen")
        (is (str/includes? loud "load=")
            "the line carries the load average — the fact that tells a slow render apart
             from a busy machine")))))

(deftest slow-request-log-survives-an-unreadable-load-average
  ;; Regression: load-average shelled out to a bare `sysctl`, which resolves in a
  ;; shell but not under launchd, where /usr/sbin is off PATH. The throw escaped
  ;; the logger and turned every slow request into a failed one. A reading that
  ;; cannot be taken must degrade to "?" and leave the response alone.
  (with-redefs [server/slow-request-ms 30
                proc/load-average (fn [] (throw (ex-info "no sysctl here" {})))]
    (let [h (server/wrap-slow-request-log (fn [_] (Thread/sleep 60) {:status 200 :body "ok"}))
          out (java.io.StringWriter.)
          resp (binding [*out* out] (h {:request-method :get :uri "/workstreams"}))]
      (is (= {:status 200 :body "ok"} resp)
          "the response is untouched by a logger that cannot read the load"))))

(deftest slow-request-log-still-rethrows
  ;; A handler that throws after a long stall is exactly the event worth a line;
  ;; logging must not turn it into a 200 or swallow the cause.
  (let [boom (server/wrap-slow-request-log
              (fn [_] (Thread/sleep 60) (throw (ex-info "kaboom" {}))))]
    (with-redefs [server/slow-request-ms 30]
      (let [out (java.io.StringWriter.)]
        (binding [*out* out]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"kaboom"
                                (boom {:request-method :post :uri "/gate/x"}))))
        (is (str/includes? (str out) "/gate/x") "the failing request is logged too")))))

(deftest system-redirects-to-workstreams
  (let [resp (server/handle-request {:request-method :get :uri "/system"})]
    (is (= 302 (:status resp)))
    (is (= "/workstreams" (get-in resp [:headers "Location"])))))

(deftest home-route-renders-needs-page
  (with-redefs [nido.coordinator.work/read-gates (fn [] {:gates [] :unavailable {}})
                nido.coordinator.work/all-grouped (fn [] [])
                nido.ui.dev/pending-resolve-keys (fn [] #{})
                project/list-projects (fn [] {"brian" {:directory "/x"}})
                nido.ui.server/read-rail-daemon (fn [] {:state :up})]
    (let [resp (server/handle-request {:request-method :get :uri "/"})]
      (is (= 200 (:status resp)))
      (is (str/includes? (:body resp) "Needs you")))))

(deftest needs-you-renders-from-the-core-without-the-board
  ;; Needs you and its badge read the gates the core answers; they never wait on held rows being
  ;; built, which a landing makes every dashboard do.
  (with-redefs [nido.coordinator.work/read-gates (fn [] {:gates [] :unavailable {"brian" "down"}})
                nido.coordinator.work/all-grouped (fn [] (throw (ex-info "the board was read" {})))
                nido.coordinator.work/refresh-list! (fn [& _] (throw (ex-info "rows were refreshed" {})))
                nido.ui.dev/pending-resolve-keys (fn [] #{})
                project/list-projects (fn [] {"brian" {:directory "/x"}})
                nido.ui.server/read-rail-daemon (fn [] {:state :up})]
    (let [resp (server/handle-request {:request-method :get :uri "/"})]
      (is (= 200 (:status resp)))
      (is (str/includes? (:body resp) "brian: not loaded")))
    (with-redefs [nido.coordinator.work/read-gates (fn [] {:gates [] :unavailable {} :red-unknown {"brian" "not recorded yet"}})]
      (doseq [uri ["/" "/_fragment/needs"]
              :let [body (:body (server/handle-request {:request-method :get :uri uri}))]]
        (is (not (str/includes? (str body) "not loaded")))
        (is (str/includes? (str body) "whether a scheduled trigger failed is not known"))))))

(deftest needs-fragment-route-is-sse-and-patches-rail
  (with-redefs [nido.coordinator.work/read-gates (fn [] {:gates [] :unavailable {}})
                nido.coordinator.work/all-grouped (fn [] [])
                nido.ui.dev/pending-resolve-keys (fn [] #{})
                project/list-projects (fn [] {"brian" {:directory "/x"}})
                nido.ui.server/read-rail-daemon (fn [] {:state :up})]
    (let [resp (server/handle-request {:request-method :get :uri "/_fragment/needs"})]
      (is (str/includes? (get-in resp [:headers "Content-Type"]) "text/event-stream"))
      (is (str/includes? (:body resp) "rail-needs-ask")))))   ; rail patched too

(deftest a-gate-link-opens-its-workstream
  (let [resp (server/handle-request {:request-method :get :uri "/gate/brian/ws-1"})]
    (is (= 302 (:status resp)))
    (is (= "/workstreams/brian/ws-1" (get-in resp [:headers "Location"])))))

(deftest home-with-a-selection-opens-its-pane-in-place
  ;; Needs you keeps the list in view: ?sel= draws the selected workstream's pane beside it,
  ;; whichever separator names it.
  (with-redefs [nido.coordinator.work/read-gates (fn [] {:gates [] :unavailable {}})
                nido.coordinator.work/all-grouped (fn [] [])
                nido.coordinator.work/refresh-list! (fn [] nil)
                nido.coordinator.work/workstream (fn [p id & _] {:project p :ws-id id :label "Pane of ws-1"
                                                                 :stage :triage :entries [] :sessions []})
                nido.coordinator.work/machine-facts (fn [& _] {})
                nido.ui.dev/ws-session-dev-states (fn [& _] {})
                nido.ui.dev/pending-resolve-keys (fn [] #{})
                project/list-projects (fn [] {"brian" {:directory "/x"}})
                nido.ui.server/read-rail-daemon (fn [] {:state :up})]
    (doseq [q ["sel=brian:ws-1" "sel=brian/ws-1" "sel=brian%2Fws-1"]]
      (let [resp (server/handle-request {:request-method :get :uri "/" :query-string q})]
        (is (= 200 (:status resp)) q)
        (is (str/includes? (:body resp) "Pane of ws-1") q)
        (is (str/includes? (:body resp) "Needs you") q)))))

(deftest there-is-no-home-gate-route-to-post-to
  (with-redefs [nido.coordinator.work/resolve-gate! (fn [& _] (throw (ex-info "must not resolve" {})))]
    (is (= 404 (:status (server/handle-request {:request-method :post :uri "/gate/brian/ws-1/apply"}))))))

(deftest post-gate-mutation-calls-resolve-and-returns-sse
  (let [calls (atom [])]
    (with-redefs [nido.coordinator.work/resolve-gate! (fn [p w a & [in]] (swap! calls conj [p w a in]) {:decision :dropped})
                  nido.coordinator.work/read-gates    (fn [] {:gates [] :unavailable {}})]
      (let [resp (server/handle-request {:request-method :post :uri "/workstreams/brian/ws-1/gate/skip"})]
        (settled!)
        (is (= [["brian" "ws-1" :skip nil]] @calls))
        (is (str/includes? (get-in resp [:headers "Content-Type"]) "text/event-stream"))))))

(deftest post-gate-apply-resolves-with-no-body
  (let [calls (atom [])]
    (with-redefs [nido.coordinator.work/resolve-gate! (fn [p w a & [in]] (swap! calls conj [p w a in]) {:resumed "auto"})
                  nido.coordinator.work/read-gates    (fn [] {:gates [] :unavailable {}})]
      (let [resp (server/handle-request {:request-method :post :uri "/workstreams/brian/ws-1/gate/apply"})]
        (settled!)
        (is (= 200 (:status resp)))
        (is (= [["brian" "ws-1" :apply nil]] @calls)
            "apply posts with no input — resolve-gate! supplies the canned verb")))))

(deftest post-gate-reply-passes-input-from-body
  (let [calls (atom [])]
    (with-redefs [nido.coordinator.work/resolve-gate! (fn [p w a & [in]] (swap! calls conj [p w a in]) {:resumed "auto"})
                  nido.coordinator.work/read-gates    (fn [] {:gates [] :unavailable {}})]
      (let [body (java.io.ByteArrayInputStream. (.getBytes "{\"ask_2dbar\":{\"ws_2d1\":{\"reply\":\"do the fix\"}}}"))]
        (server/handle-request {:request-method :post :uri "/workstreams/brian/ws-1/gate/reply" :body body})
        (settled!)
        (is (= [["brian" "ws-1" :reply "do the fix"]] @calls))))))

(deftest post-gate-option-passes-the-rendered-entry-position
  (let [calls (atom [])]
    (with-redefs [nido.coordinator.work/resolve-gate! (fn [p w a & [in]] (swap! calls conj [p w a in]) {:resumed "auto"})
                  nido.coordinator.work/read-gates    (fn [] {:gates [] :unavailable {}})]
      (server/handle-request {:request-method :post :uri "/workstreams/brian/ws-1/gate/option-a"
                              :query-string "entry=4"})
      ;; ws-2, not ws-1: gate-resolve!'s in-flight guard is keyed per workstream
      ;; and would drop a second click landing while the first is still resolving.
      (server/handle-request {:request-method :post
                              :uri "/workstreams/brian/ws-2/gate/option-b"
                              :query-string "entry=4"})
      ;; Each resolves on a future of its own, so they finish in either order: both are awaited.
      (settled!)
      (is (= #{["brian" "ws-1" :option-a 4] ["brian" "ws-2" :option-b 4]} (set @calls))
          "both gate routes forward the position the button was rendered at —
           resolve-gate! refuses a letter whose report the ledger has moved past"))))

(deftest post-gate-reply-returns-resuming-pane
  (with-redefs [nido.coordinator.work/resolve-gate! (fn [& _] {:resumed "auto"})]
    (let [body (java.io.ByteArrayInputStream. (.getBytes "{\"ask_2dbar\":{\"ws_2d1\":{\"reply\":\"apply\"}}}"))
          resp (server/handle-request {:request-method :post :uri "/workstreams/brian/ws-1/gate/reply" :body body})]
      (settled!)
      (is (str/includes? (:body resp) "Resuming"))
      (is (str/includes? (:body resp) "ws-pane")))))

(deftest workstreams-route-renders
  (with-redefs [nido.coordinator.work/grouped (fn [_] {:triage {:in-flight [] :queued []} :ready [] :in-progress [] :incoming []})
                project/list-projects (fn [] {"brian" {:directory "/x"}})
                nido.coordinator.work/read-gates (fn [] {:gates [] :unavailable {}})
                nido.ui.server/read-rail-daemon (fn [] {:state :up})]
    (let [resp (server/handle-request {:request-method :get :uri "/workstreams"})]
      (is (= 200 (:status resp)))
      (is (str/includes? (:body resp) "<title>Legacy — nido</title>")))))

(deftest workstreams-route-renders-the-driven-bands-end-to-end
  ;; parse → derive-screen → views. A legacy ?tab=intake bookmark opens the same
  ;; board, which never shows intake nido has not started.
  (with-redefs [nido.coordinator.work/all-grouped
                (fn [] [{:project "brian"
                         :grouped {:incoming []
                                   :triage {:in-flight [{:ws-id "t" :origin :notion :stage :triage
                                                         :label "Triage-row"}]
                                            :queued [{:ws-id "q" :origin :notion :stage :triage
                                                      :label "Queued-row"}]}
                                   :in-progress [{:ws-id "p" :origin :scratch :stage :in-progress
                                                  :label "Scratch-row"}]
                                   :shipping []}}])
                nido.coordinator.work/read-gates (fn [] {:gates [] :unavailable {}})
                project/list-projects (fn [] {"brian" {:directory "/x"}})
                nido.ui.server/read-rail-daemon (fn [] {:state :up})]
    (doseq [q [nil "tab=intake"]]
      (let [body (:body (server/handle-request {:request-method :get :uri "/workstreams"
                                                :query-string q}))]
        (is (str/includes? body "Scratch-row") "the scratch row is reachable — the bug this fixes")
        (is (str/includes? body "Triage-row") "a triage nido has a session on is on the board")
        (is (not (str/includes? body "Queued-row")) "queued intake is off the board")))))

(deftest workstream-pane-route-renders
  (with-redefs [nido.coordinator.work/grouped (fn [_] {:triage {:in-flight [] :queued []} :ready [] :in-progress [] :incoming []})
                project/list-projects (fn [] {"brian" {:directory "/x"}})
                nido.coordinator.work/read-gates (fn [] {:gates [] :unavailable {}})
                nido.coordinator.work/workstream (fn [_ _ & _] {:ws-id "ws-1" :project "brian" :origin :notion
                                                  :stage :triage :label "BR-7" :ledger nil
                                                  :report {:markdown "# V\n\nbody"} :sessions []})
                nido.ui.server/read-rail-daemon (fn [] {:state :up})]
    (let [resp (server/handle-request {:request-method :get :uri "/workstreams/brian/ws-1"})]
      (is (= 200 (:status resp)))
      (is (str/includes? (:body resp) "BR-7")))))

(deftest dashboard-routes-smoke
  (with-redefs [nido.coordinator.work/read-gates (fn [] {:gates [] :unavailable {}})
                nido.coordinator.work/all-grouped (fn [] [])
                project/list-projects (fn [] {"brian" {:directory "/x"}})
                nido.ui.server/read-rail-daemon (fn [] {:state :up})]
    (doseq [uri ["/" "/workstreams"]]
      (is (= 200 (:status (server/handle-request {:request-method :get :uri uri})))
          (str uri " serves 200")))))

(deftest post-gate-mutation-returns-confirm-pane-with-follow-links
  (with-redefs [nido.coordinator.work/resolve-gate! (fn [& _] {:decision :promote})]
    (let [resp (server/handle-request {:request-method :post :uri "/workstreams/brian/ws-1/gate/promote"})]
      (settled!)
      (is (str/includes? (:body resp) "ws-pane"))
      (is (str/includes? (:body resp) "Promoting"))
      (is (str/includes? (:body resp) "/workstreams/brian/ws-1"))
      (is (str/includes? (:body resp) "/workstreams")))))

(deftest gate-resolve-surfaces-a-notion-failed-decision
  ;; resolve-gate! signals failure by RETURNING a decision, not by throwing —
  ;; gate-resolve! must route that value-level failure to :failed so the board
  ;; doesn't silently clear the working state on a lost Notion write.
  (with-redefs [nido.coordinator.work/resolve-gate! (fn [& _] {:decision :notion-failed :error :server})]
    (try
      (#'server/gate-resolve! "brian" "ws-notion-fail" :apply nil)
      (settled!)
      (is (= {:state :failed :error-msg "Apply failed: server"}
             (dev/current-app-state "brian/ws-notion-fail")))
      (finally (dev/clear-app-state! "brian/ws-notion-fail")))))

(deftest gate-resolve-includes-the-http-status-in-the-failure-message
  ;; ":error :http" alone is unactionable — a 400 is a payload we built wrong,
  ;; a 404 is a sharing problem. The status has to reach the user.
  (with-redefs [nido.coordinator.work/resolve-gate! (fn [& _] {:decision :error :error :http :status 400})]
    (try
      (#'server/gate-resolve! "brian" "ws-http-fail" :apply nil)
      (settled!)
      (is (= {:state :failed :error-msg "Apply failed: http 400"}
             (dev/current-app-state "brian/ws-http-fail")))
      (finally (dev/clear-app-state! "brian/ws-http-fail")))))

(deftest gate-resolve-surfaces-a-no-workstream-decision
  ;; :no-workstream means the click landed on a row with nothing behind it — the
  ;; resolver did nothing at all. Clearing the state on that leaves the optimistic
  ;; "✓ Restored — back in the triage queue." toast as the last word the user ever
  ;; sees, which is the band lying about its one guarantee.
  (with-redefs [nido.coordinator.work/resolve-gate! (fn [& _] {:decision :no-workstream})]
    (try
      (#'server/gate-resolve! "brian" "pg-orphan" :restore nil)
      (settled!)
      (is (= {:state :failed
              :error-msg "Nothing happened — no workstream behind this row."}
             (dev/current-app-state "brian/pg-orphan")))
      (finally (dev/clear-app-state! "brian/pg-orphan")))))

(deftest derive-screen-attaches-a-failed-resolve-to-its-gate
  ;; The regression this guards: a failed Apply was written to the app-states atom
  ;; and read by nothing, so the click looked like a no-op. pending-resolve-keys
  ;; drops :failed (to keep the action retryable), so the gate must carry the
  ;; reason instead.
  (with-redefs [nido.coordinator.work/read-gates (fn [] {:gates [{:ws-id "ws-1" :project "brian" :origin :slack
                                             :stage :triage :label "L" :report nil
                                             :actions [] :session nil}] :unavailable {}})
                nido.coordinator.work/all-grouped (fn [] [])
                nido.ui.dev/pending-resolve-keys (fn [] #{})
                nido.ui.dev/failed-ws-errors (fn [] {"brian/ws-1" "Apply failed: http 400"})]
    (let [gate (first (:gates (server/derive-screen {:scope "all" :surface :needs})))]
      (is (= "Apply failed: http 400" (:error-msg gate)))
      (is (str/includes? (views/workstream-pane
                          {:project "brian" :ws-id "ws-1" :label "L" :stage :triage
                           :error-msg (:error-msg gate)
                           :gate {:ask {:kind :generic :question "Q?" :questions [{:question "Q?" :context [] :options []}]
                                        :answer-does []}
                                  :actions [{:id :apply :label "Apply" :kind :mutation}]}}
                          {})
                         "Apply failed: http 400")
          "the pane's card renders it, and keeps the Apply button clickable to retry"))))

(deftest derive-screen-hides-a-stale-error-on-a-gate-that-is-working-again
  (with-redefs [nido.coordinator.work/read-gates (fn [] {:gates [{:ws-id "ws-1" :project "brian" :origin :slack
                                             :stage :triage :label "L" :report nil
                                             :actions [] :session nil}] :unavailable {}})
                nido.coordinator.work/all-grouped (fn [] [])
                nido.ui.dev/pending-resolve-keys (fn [] #{"brian/ws-1"})
                nido.ui.dev/failed-ws-errors (fn [] {"brian/ws-1" "Apply failed: http 400"})]
    (is (nil? (:error-msg (first (:gates (server/derive-screen {:scope "all" :surface :needs})))))
        "a retry in flight supersedes the previous failure")))

(deftest gate-resolve-clears-on-success-decision
  (with-redefs [nido.coordinator.work/resolve-gate! (fn [& _] {:decision :applied})]
    (try
      (#'server/gate-resolve! "brian" "ws-notion-ok" :apply nil)
      (settled!)
      (is (nil? (dev/current-app-state "brian/ws-notion-ok")))
      (finally (dev/clear-app-state! "brian/ws-notion-ok")))))

(deftest one-tally-counts-lists-and-marks-every-kind
  ;; An unread chat is side-chat's unseen anchor, counted under its workstream's project; the
  ;; top bar's counts, the home sections and the drop-down's marks all come from one tally.
  (with-redefs [nido.coordinator.work/read-gates (fn [] {:gates [{:ws-id "a" :project "brian" :needs :ask :origin :notion
                                                                  :stage :triage :label "BR-1" :report nil :actions [] :session nil}
                                                                 {:ws-id "b" :project "foo" :needs :landing :origin :notion
                                                                  :stage :triage :label "FOO-1" :report nil :actions [] :session nil}]
                                                         :unavailable {}})
                nido.ui.side-chat/unseen (fn [] #{{:project "brian" :ws-id "c"}})
                nido.coordinator.work/list-workstreams (fn [_] [{:ws-id "c" :project "brian" :label "Chatty one"}])
                nido.coordinator.work/all-grouped (fn [] [])
                nido.ui.dev/pending-resolve-keys (fn [] #{})
                nido.ui.server/read-rail-daemon (fn [] {:state :up})
                project/list-projects (fn [] {"brian" {:directory "/x"} "foo" {:directory "/y"}})]
    (let [body (:body (server/handle-request {:request-method :get :uri "/" :query-string "scope=brian"}))]
      (is (str/includes? body "id=\"rail-needs-ask\">1<"))
      (is (str/includes? body "id=\"rail-needs-chat\">1<") "the unread chat is counted under brian")
      (is (str/includes? body "id=\"rail-needs-landing\">0<") "foo's landing is not brian's")
      (is (str/includes? body "Chatty one") "the chat is listed as its workstream's row")
      (is (re-find #"id=\"switcher-needs-brian\".*?>2<" body) "brian's entry sums its kinds")
      (is (re-find #"id=\"switcher-needs-foo\".*?>1<" body) "foo's entry carries its landing"))
    (let [body (:body (server/handle-request {:request-method :get :uri "/_fragment/rail" :query-string "scope=foo"}))]
      (is (str/includes? body "id=\"rail-needs-landing\">1<") "the rail's own poll counts the focus")
      (is (str/includes? body "id=\"rail-needs-chat\">0<")))))

(deftest needs-lists-only-the-focused-project
  (with-redefs [nido.coordinator.work/read-gates (fn [] {:gates [{:ws-id "a" :project "brian" :origin :notion :stage :triage
                                             :label "BR-1" :report nil :actions [] :session nil}
                                            {:ws-id "b" :project "foo" :origin :notion :stage :triage
                                             :label "FOO-1" :report nil :actions [] :session nil}] :unavailable {}})
                nido.coordinator.work/all-grouped (fn [] [])
                nido.ui.dev/pending-resolve-keys (fn [] #{})
                nido.ui.server/read-rail-daemon (fn [] {:state :up})
                project/list-projects (fn [] {"brian" {:directory "/x"} "foo" {:directory "/y"}})]
    (let [resp (server/handle-request {:request-method :get :uri "/" :query-string "scope=brian"})]
      (is (str/includes? (:body resp) "BR-1"))
      (is (not (str/includes? (:body resp) "FOO-1")) "another project's gate is not listed"))))

(deftest a-page-remembers-its-focus
  (with-redefs [nido.coordinator.work/read-gates (fn [] {:gates [] :unavailable {}})
                nido.coordinator.work/all-grouped (fn [] [])
                nido.ui.dev/pending-resolve-keys (fn [] #{})
                nido.ui.server/read-rail-daemon (fn [] {:state :up})
                project/list-projects (fn [] {"brian" {:directory "/x"} "nido" {:directory "/y"}})]
    (let [focused (server/handle-request {:request-method :get :uri "/structure" :query-string "scope=nido"})
          bare    (server/handle-request {:request-method :get :uri "/structure"
                                          :headers {"cookie" "nido-focus=nido"}})
          gone    (server/handle-request {:request-method :get :uri "/structure"
                                          :headers {"cookie" "nido-focus=removed"}})]
      (is (str/starts-with? (get-in focused [:headers "Set-Cookie"]) "nido-focus=nido;"))
      (is (str/includes? (:body bare) "href=\"/domain?scope=nido\"") "a bare URL opens on the remembered project")
      (is (str/includes? (:body gone) "href=\"/domain?scope=brian\"") "a project since removed falls back to the first"))))

(deftest a-workstream-link-focuses-its-project
  (with-redefs [nido.coordinator.work/read-gates (fn [] {:gates [] :unavailable {}})
                nido.coordinator.work/all-grouped (fn [] [])
                nido.coordinator.work/workstream (fn [& _] nil)
                nido.ui.dev/pending-resolve-keys (fn [] #{})
                nido.ui.server/read-rail-daemon (fn [] {:state :up})
                project/list-projects (fn [] {"brian" {:directory "/x"} "nido" {:directory "/y"}})]
    (let [resp (server/handle-request {:request-method :get :uri "/workstreams/nido/ws-1"
                                       :headers {"cookie" "nido-focus=brian"}})]
      (is (str/includes? (:body resp) "href=\"/domain?scope=nido\"")))))

(deftest a-deep-link-page-and-its-chat-read-the-same-workstream
  ;; A ?sel= beside a deep-link path names another workstream; the page drawn and the
  ;; chat chosen beside it must both be the path's.
  (let [asked (atom #{})]
    (with-redefs [nido.coordinator.work/read-gates (fn [] {:gates [] :unavailable {}})
                  nido.coordinator.work/all-grouped (fn [] [])
                  nido.coordinator.work/refresh-selected! (fn [& _] nil)
                  nido.coordinator.work/workstream
                  (fn [project ws-id & _]
                    (swap! asked conj [project ws-id])
                    {:ws-id ws-id :project project :origin :notion :stage :triage
                     :label (str "label-" ws-id) :ledger nil :sessions []})
                  nido.ui.dev/pending-resolve-keys (fn [] #{})
                  nido.ui.server/read-rail-daemon (fn [] {:state :up})
                  project/list-projects (fn [] {"brian" {:directory "/x"}})]
      (let [resp (server/handle-request {:request-method :get :uri "/workstreams/brian/ws-1"
                                         :query-string "sel=brian%3Aws-2"})]
        (is (= 200 (:status resp)))
        (is (= #{["brian" "ws-1"]} @asked)
            "the page and the chat's place both read the path's workstream")))))

;; (view-state parsing — scope/tab/selection/entry — is tested in
;;  nido.ui.view-state-test. nido.coordinator.work/screen does no row filtering at all —
;;  see nido.coordinator.work-test's screen-does-not-filter-rows.)

(deftest removed-routes-404
  (with-redefs [nido.coordinator.work/read-gates (fn [] {:gates [] :unavailable {}})
                nido.coordinator.work/all-grouped (fn [] [])
                project/list-projects (fn [] {"brian" {:directory "/x"}})
                nido.ui.server/read-rail-daemon (fn [] {:state :up})]
    (doseq [uri ["/projects" "/board" "/ws/brian/ws-1"
                 "/brian/sessions" "/brian/vsdd" "/_fragment/board" "/_fragment/live"]]
      (is (= 404 (:status (server/handle-request {:request-method :get :uri uri})))
          (str uri " is gone")))))

(deftest live-routes-still-200
  (with-redefs [nido.coordinator.work/read-gates (fn [] {:gates [] :unavailable {}})
                nido.coordinator.work/all-grouped (fn [] [])
                project/list-projects (fn [] {"brian" {:directory "/x"}})
                nido.ui.server/read-rail-daemon (fn [] {:state :up})]
    (doseq [uri ["/" "/workstreams"]]
      (is (= 200 (:status (server/handle-request {:request-method :get :uri uri})))))))

(deftest workstreams-overview-and-detail-render-same-list
  ;; Selecting a workstream must NOT change the rendered list — the overview and
  ;; the detail (with ?sel=) render the same rows. This is the overview≡detail
  ;; invariant (the "list jumps" bug). screen no longer filters rows by origin,
  ;; so both BR-1 (notion) and BR-2 (github) render in both overview and detail.
  ;; r1 and p1 both sit under :in-progress — the point is the overview≡detail
  ;; invariant across origins within a band, not a specific stage.
  (let [grouped {:in-progress [{:ws-id "r1" :origin :notion :facets {} :stage :in-progress :label "BR-1" :needs-you false}
                               {:ws-id "p1" :origin :github :facets {} :stage :in-progress :label "BR-2" :needs-you false}]
                 :triage {:in-flight [] :queued []}
                 :incoming []
                 :shipping []}]
    (with-redefs [nido.coordinator.work/all-grouped (fn [] [{:project "brian" :grouped grouped}])
                  nido.coordinator.work/read-gates   (fn [] {:gates [] :unavailable {}})
                  nido.coordinator.work/workstream  (fn [_ _ _] {:project "brian" :ws-id "r1" :origin :notion
                                                     :stage :ready :label "BR-1" :sessions []})
                  nido.ui.dev/pending-resolve-keys (fn [] #{})
                  nido.ui.dev/ws-session-dev-states (fn [_ _] {})
                  project/list-projects (fn [] {"brian" {:directory "/x"}})
                  nido.ui.server/read-rail-daemon (fn [] {:state :up})]
      (let [over (:body (server/handle-request {:request-method :get :uri "/workstreams"
                                                :query-string "source=notion"}))
            det  (:body (server/handle-request {:request-method :get :uri "/workstreams"
                                                :query-string "source=notion&sel=brian:r1"}))]
        (is (str/includes? over "BR-1"))
        (is (str/includes? det "BR-1"))
        (is (str/includes? over "BR-2") "github row survives in overview — screen does not filter")
        (is (str/includes? det "BR-2")  "github row survives in detail too")))))

(deftest dev-state-for-derives-from-registry-probe-and-pending
  (let [reg {"/wt" {:app-port 3142 :url "http://x.localhost:3142"}}]
    ;; running: live port wins
    (is (= {:state :running :url "http://x.localhost:3142"}
           (dev/dev-state-for "/wt" "brian--x" reg (fn [_] true) (fn [_] false) (fn [_] nil))))
    ;; down: port closed, no pending
    (is (= {:state :down}
           (dev/dev-state-for "/wt" "brian--x" reg (fn [_] false) (fn [_] false) (fn [_] nil))))
    ;; down: no registry entry at all
    (is (= {:state :down}
           (dev/dev-state-for "/missing" "brian--x" reg (fn [_] true) (fn [_] false) (fn [_] nil))))
    ;; starting: pending keyword shows when not live
    (is (= {:state :starting :error-msg nil}
           (dev/dev-state-for "/wt" "brian--x" reg (fn [_] false) (fn [_] false) (fn [_] :starting))))
    ;; failed: pending map carries the error message
    (is (= {:state :failed :error-msg "boom"}
           (dev/dev-state-for "/wt" "brian--x" reg (fn [_] false) (fn [_] false)
                              (fn [_] {:state :failed :error-msg "boom"}))))))

(deftest session-dev-state-wires-coords-registry-and-probe
  (with-redefs [nido.session.lifecycle/session-coords
                (fn [_ _] {:wt-path "/wt" :instance-id "brian--x"})
                nido.session.state/read-registry
                (fn [] {"/wt" {:app-port 3142 :url "http://x.localhost:3142"}})
                nido.platform.process/tcp-open? (fn [_] true)]
    (is (= {:state :running :url "http://x.localhost:3142"}
           (dev/session-dev-state "brian" nil "feat/x")))))

(deftest session-dev-state-3-arity-uses-passed-registry
  (with-redefs [nido.session.lifecycle/session-coords
                (fn [_ _] {:wt-path "/wt" :instance-id "brian--x"})
                nido.session.state/read-registry
                (fn [] (throw (ex-info "should not read registry in 3-arity" {})))
                nido.platform.process/tcp-open? (fn [_] true)]
    (is (= {:state :running :url "http://x.localhost:3142"}
           (dev/session-dev-state "brian" nil "feat/x"
                                  {"/wt" {:app-port 3142 :url "http://x.localhost:3142"}})))))

(deftest fragment-workstream-route-is-sse-and-renders-environment
  (with-redefs [nido.coordinator.work/workstream
                (fn [_ _ & _] {:project "brian" :ws-id "ws-1" :origin :notion
                               :stage :triage :label "BR-7 · t" :ledger nil :report nil
                               :environment {:name "me" :weight :heavy}
                               :sessions [{:name "me" :autonomy-level :interactive
                                           :parked? false :status :up :brakes nil}]})
                nido.session.state/read-registry (fn [] {})
                nido.ui.dev/session-dev-state
                (fn [_ _ & _] {:state :running :url "http://me.brian.localhost:3142"})]
    (let [resp (server/handle-request {:request-method :get :uri "/_fragment/workstream/brian/ws-1"})]
      (is (= 200 (:status resp)))
      (is (str/includes? (get-in resp [:headers "Content-Type"]) "text/event-stream"))
      (is (str/includes? (:body resp) "ws-pane"))
      (is (str/includes? (:body resp) "Open app"))
      (is (str/includes? (:body resp) "/sessions/me/dev/stop")))))

(deftest post-session-dev-start-dispatches-and-returns-pane-sse
  (let [calls (atom [])]
    (with-redefs [nido.session.lifecycle/session-coords
                  (fn [s _] {:wt-path (str "/wt/" s) :instance-id (str "brian--" s)})
                  nido.session.engine/read-profile-for-session (fn [_ _] {:services []})
                  nido.session.lifecycle/up! (fn [s opts] (swap! calls conj [:up s (:profile opts)]))
                  nido.platform.process/tcp-open? (fn [_] true)
                  nido.ui.dev/app-port-for-instance (fn [_] 4096)
                  nido.coordinator.work/workstream
                  (fn [_ _ & _] {:project "brian" :ws-id "ws-1" :origin :notion
                                 :stage :triage :label "BR-7 · t" :ledger nil :report nil :sessions []})]
      (let [resp (server/handle-request
                  {:request-method :post :uri "/workstreams/brian/ws-1/sessions/feat%2Fx/dev/start"})]
        (Thread/sleep 50)
        (is (= 200 (:status resp)))
        (is (str/includes? (get-in resp [:headers "Content-Type"]) "text/event-stream"))
        (is (str/includes? (:body resp) "ws-pane"))
        ;; decoded session name + reused persisted profile threaded into up!
        (is (= [[:up "feat/x" {:services []}]] @calls))))))

(deftest post-session-dev-stop-calls-down
  (let [calls (atom [])]
    (with-redefs [nido.session.lifecycle/session-coords
                  (fn [s _] {:wt-path (str "/wt/" s) :instance-id (str "brian--" s)})
                  nido.session.engine/read-profile-for-session (fn [_ _] nil)
                  nido.session.lifecycle/down! (fn [s _] (swap! calls conj [:down s]))
                  nido.coordinator.work/workstream
                  (fn [_ _ & _] {:project "brian" :ws-id "ws-1" :origin :notion
                                 :stage :triage :label "BR-7 · t" :ledger nil :report nil :sessions []})]
      (let [resp (server/handle-request
                  {:request-method :post :uri "/workstreams/brian/ws-1/sessions/me/dev/stop"})]
        (Thread/sleep 50)
        (is (= 200 (:status resp)))
        (is (= [[:down "me"]] @calls))))))

(deftest workstream-route-honours-entry-param
  (with-redefs [nido.coordinator.work/grouped (fn [_] {:triage {:in-flight [] :queued []}
                                           :ready [] :in-progress [] :incoming []})
                project/list-projects (fn [] {"brian" {:directory "/x"}})
                nido.coordinator.work/read-gates (fn [] {:gates [] :unavailable {}})
                nido.coordinator.work/workstream
                (fn [_ _ sel] {:ws-id "ws-1" :project "brian" :origin :notion
                               :stage :triage :label "BR-7" :ledger nil
                               :selected-seq sel :entries nil
                               :report {:markdown (str "# V\n\nsel=" (pr-str sel))} :sessions []})
                nido.ui.server/read-rail-daemon (fn [] {:state :up})]
    (let [resp (server/handle-request {:request-method :get
                                       :uri "/workstreams/brian/ws-1"
                                       :query-string "entry=2"})]
      (is (= 200 (:status resp)))
      (is (str/includes? (:body resp) "sel=2") "entry param threaded to work/workstream"))
    (let [resp (server/handle-request {:request-method :get
                                       :uri "/_fragment/workstream/brian/ws-1"
                                       :query-string "entry=5"})]
      (is (str/includes? (:body resp) "sel=5") "fragment route honours entry too"))
    (let [resp (server/handle-request {:request-method :get
                                       :uri "/workstreams/brian/ws-1"})]
      (is (str/includes? (:body resp) "sel=nil") "absent entry → nil → nothing open"))))

(deftest workstream-route-threads-the-unfolded-rounds-to-the-pane
  ;; ?rounds= is the other half of the reader's position. work/workstream never
  ;; sees it (it changes no data — only how the open report renders), so the route
  ;; has to hand it to the view itself, on BOTH render paths.
  (with-redefs [nido.coordinator.work/grouped (fn [_] {:triage {:in-flight [] :queued []}
                                           :ready [] :in-progress [] :incoming []})
                project/list-projects (fn [] {"brian" {:directory "/x"}})
                nido.coordinator.work/read-gates (fn [] {:gates [] :unavailable {}})
                nido.coordinator.work/workstream
                (fn [_ _ sel] {:ws-id "ws-1" :project "brian" :origin :notion
                               :stage :triage :label "BR-7" :ledger nil
                               :selected-seq sel :entries nil :sessions []})
                nido.ui.server/read-rail-daemon (fn [] {:state :up})]
    ;; the pane's self-poll URL is where the position surfaces verbatim
    ;; — the page's pane names the page's fragment, the board's pane its own
    (doseq [[uri frag] [["/workstreams/brian/ws-1" "/_fragment/workstream-page/brian/ws-1"]
                        ["/_fragment/workstream-page/brian/ws-1" "/_fragment/workstream-page/brian/ws-1"]
                        ["/_fragment/workstream/brian/ws-1" "/_fragment/workstream/brian/ws-1"]]]
      (let [resp (server/handle-request {:request-method :get :uri uri
                                         :query-string "entry=2&rounds=3,1"})]
        (is (str/includes? (:body resp) (str frag "?entry=2&amp;rounds=1,3"))
            (str uri " carries the whole reading position into the pane"))))))

;; ---------------------------------------------------------------------------
;; POST /workstreams/:project/:ws-id/gate/:action — pane-scoped resolve route
;; ---------------------------------------------------------------------------

(deftest post-pane-gate-promote-resolves-and-targets-ws-pane
  (let [calls (atom [])]
    (with-redefs [nido.coordinator.work/resolve-gate! (fn [p w a & [in]] (swap! calls conj [p w a in]) {:decision :triaging})
                  nido.coordinator.work/read-gates    (fn [] {:gates [] :unavailable {}})]
      (let [resp (server/handle-request
                  {:request-method :post :uri "/workstreams/brian/ws-1/gate/promote"})]
        (settled!)
        (is (= 200 (:status resp)))
        (is (= [["brian" "ws-1" :promote nil]] @calls))
        (is (str/includes? (:body resp) "ws-pane") "confirmation patches the overview pane")
        (is (str/includes? (:body resp) "Promoting"))))))

(deftest post-pane-gate-dismiss-resolves
  (let [calls (atom [])]
    (with-redefs [nido.coordinator.work/resolve-gate! (fn [p w a & [in]] (swap! calls conj [p w a in]) {:decision :dismissed})
                  nido.coordinator.work/read-gates    (fn [] {:gates [] :unavailable {}})]
      (server/handle-request {:request-method :post :uri "/workstreams/brian/ws-1/gate/drop"})
      (settled!)
      (is (= [["brian" "ws-1" :drop nil]] @calls)))))

(deftest pending-resolve-keys-returns-slash-keys
  (nido.ui.dev/set-app-state! "brian/ws-9" :resuming)
  (try
    (is (contains? (nido.ui.dev/pending-resolve-keys) "brian/ws-9"))
    (finally (nido.ui.dev/clear-app-state! "brian/ws-9"))))

(deftest pending-resolve-keys-excludes-failed-and-instance-ids
  ;; a :failed resolve is not mid-flight — it must drop out so the gate stays
  ;; retryable; a slashed-session instance-id key must never count as pending.
  (nido.ui.dev/set-app-state! "brian/ws-failed" :failed "boom")
  (nido.ui.dev/set-app-state! "brian--fix/foo" :starting)
  (try
    (let [ks (nido.ui.dev/pending-resolve-keys)]
      (is (not (contains? ks "brian/ws-failed")) ":failed is not mid-flight")
      (is (not (contains? ks "brian--fix/foo")) "an instance-id key is never pending"))
    (finally
      (nido.ui.dev/clear-app-state! "brian/ws-failed")
      (nido.ui.dev/clear-app-state! "brian--fix/foo"))))

;; ---------------------------------------------------------------------------
;; POST /workstreams/:project/:ws-id/winddown — bring a closed workstream's
;; leftover sessions down
;; ---------------------------------------------------------------------------

(deftest post-winddown-sets-stopping-and-responds-with-fragment
  (let [called (atom nil)]
    (with-redefs [nido.coordinator.work/bring-down! (fn [p w] (reset! called [p w]) {:downed []})
                  nido.coordinator.work/all-grouped (fn [] [])
                  nido.coordinator.work/read-gates (fn [] {:gates [] :unavailable {}})
                  server/read-rail-daemon (fn [] {:state :up})]
      (let [resp (server/handle-request {:request-method :post
                                         :uri "/workstreams/p/w1/winddown"})]
        (is (= 200 (:status resp)))
        (is (str/includes? (get-in resp [:headers "Content-Type"]) "text/event-stream"))
        ;; the future runs async — poll until the pending key CLEARS (asserting
        ;; on @called alone races the clear-app-state! that follows it)
        (loop [n 40]
          (when (and (seq (dev/pending-winddown-keys)) (pos? n))
            (Thread/sleep 50) (recur (dec n))))
        (is (= ["p" "w1"] @called))
        (is (empty? (dev/pending-winddown-keys)) "cleared after bring-down returns")))))

;; ---------------------------------------------------------------------------
;; Ops panel — ambient chrome behind the rail health dot
;; ---------------------------------------------------------------------------

(deftest post-ops-halt-writes-halt-and-responds-with-ops-fragment
  (let [halted (atom false)]
    (with-redefs [nido.coordinator.control/halt! (fn [_] (reset! halted true))
                  nido.coordinator.control/halt-info (fn [] nil)
                  nido.coordinator.control/tripped-triggers (fn [] [])
                  nido.coordinator.control/triggers-for (fn [_] [])
                  server/read-rail-daemon (fn [] {:state :up})
                  nido.coordinator.work/read-gates (fn [] {:gates [] :unavailable {}})]
      (let [resp (server/handle-request {:request-method :post :uri "/ops/halt"})]
        (is @halted)
        (is (str/includes? (:body resp) "ops-panel"))))))

(deftest ops-fragment-badge-counts-the-focused-project
  ;; The top bar's counts are the focused project's.
  (with-redefs [nido.coordinator.work/read-gates (fn [] {:gates [{:project "brian" :ws-id "w1"}
                                            {:project "brian" :ws-id "w2"}
                                            {:project "fukan" :ws-id "w3"}] :unavailable {}})
                nido.coordinator.control/halt-info (fn [] nil)
                nido.coordinator.control/tripped-triggers (fn [] [])
                nido.coordinator.control/triggers-for (fn [_] [])
                project/list-projects (fn [] {"brian" {:directory "/x"} "fukan" {:directory "/y"}})
                server/read-rail-daemon (fn [] {:state :up})]
    (let [scoped   (server/handle-request {:request-method :get :uri "/_fragment/ops"
                                           :query-string "scope=brian"})
          unscoped (server/handle-request {:request-method :get :uri "/_fragment/ops"})]
      (is (str/includes? (:body scoped) "id=\"rail-needs-ask\">2<") "brian's two gates")
      (is (str/includes? (:body (server/handle-request {:request-method :get :uri "/_fragment/ops"
                                                        :query-string "scope=fukan"}))
                         "id=\"rail-needs-ask\">1<")
          "fukan's one")
      (is (str/includes? (:body unscoped) "rail-needs-ask") "with no focus named, the first project's"))))

(deftest post-pane-gate-reply-passes-input-from-body
  (let [calls (atom [])]
    (with-redefs [nido.coordinator.work/resolve-gate! (fn [p w a & [in]] (swap! calls conj [p w a in]) {:resumed "auto"})
                  nido.coordinator.work/read-gates    (fn [] {:gates [] :unavailable {}})]
      (let [body (java.io.ByteArrayInputStream. (.getBytes "{\"ask_2dbar\":{\"ws_2d1\":{\"reply\":\"do the fix\"}}}"))]
        (server/handle-request {:request-method :post :uri "/workstreams/brian/ws-1/gate/reply" :body body})
        (settled!)
        (is (= [["brian" "ws-1" :reply "do the fix"]] @calls)
            "pane Reply resumes the parked agent with the textarea input")))))


(deftest gate-resolve-drops-a-key-already-in-flight
  ;; [acting-post-refreshes] A second click while an act on the workstream runs, a wind-down
  ;; included, resolves nothing and leaves the running act its mark.
  (doseq [state [:resolving :resuming :stopping]]
    (testing state
      (let [calls (atom 0)]
        (with-redefs [nido.coordinator.work/resolve-gate! (fn [& _] (swap! calls inc) {:decision :dismissed})]
          (dev/set-app-state! "brian/ws-1" state)
          (try
            (let [resp (server/handle-request
                        {:request-method :post
                         :uri "/workstreams/brian/ws-1/gate/dismiss"})]
              (settled!)
              (is (= 200 (:status resp)) "still answers the POST")
              (is (zero? @calls) "but does not resolve a second time while one is in flight")
              (is (= {:state state} (dev/current-app-state "brian/ws-1")) "the running act keeps its mark"))
            (finally (dev/clear-app-state! "brian/ws-1"))))))))

(deftest winddown-leaves-a-running-act-its-mark
  ;; [acting-post-refreshes] [a-dropped-bring-down-says-so]
  (doseq [state [:resolving :resuming :stopping]]
    (testing state
      (let [calls (atom 0)]
        (with-redefs [nido.coordinator.work/bring-down! (fn [& _] (swap! calls inc) {:downed []})
                      nido.coordinator.work/all-grouped (fn [] [])
                      nido.coordinator.work/read-gates (fn [] {:gates [] :unavailable {}})
                      server/read-rail-daemon (fn [] {:state :up})]
          (dev/set-app-state! "p/w-busy" state)
          (try
            (let [{:keys [status body]} (server/handle-request {:request-method :post :uri "/workstreams/p/w-busy/winddown"})]
              (is (= 200 status))
              (is (= (not= :stopping state) (str/includes? (str body) "Skipped — "))
                  "a click dropped for another act says so; one on its own wind-down reads 'stopping…'"))
            (Thread/sleep 50)
            (is (zero? @calls))
            (is (= {:state state} (dev/current-app-state "p/w-busy")))
            (finally (dev/clear-app-state! "p/w-busy"))))))))

(deftest a-gate-click-during-a-winddown-says-it-was-skipped
  ;; [a-dropped-bring-down-says-so] the other way round
  (let [calls (atom 0)]
    (with-redefs [nido.coordinator.work/resolve-gate! (fn [& _] (swap! calls inc) {:decision :dismissed})]
      (dev/set-app-state! "brian/ws-1" :stopping)
      (try
        (let [resp (server/handle-request {:request-method :post :uri "/workstreams/brian/ws-1/gate/dismiss"})]
          (is (str/includes? (str (:body resp)) "Skipped — "))
          (is (zero? @calls))
          (is (= {:state :stopping} (dev/current-app-state "brian/ws-1")) "the wind-down keeps its mark"))
        (finally (dev/clear-app-state! "brian/ws-1"))))))

(deftest of-acts-begun-at-once-one-runs
  (try
    (let [go    (promise)
          tries (doall (for [_ (range 16)] (future @go (dev/begin-act! "p/w-race" :resolving))))]
      (deliver go true)
      (is (= 1 (count (filter true? (map deref tries))))))
    (dev/set-app-state! "p/w-race" :failed "http 400")
    (is (true? (dev/begin-act! "p/w-race" :stopping)) "a failed act is tried again")
    (finally (dev/clear-app-state! "p/w-race"))))

(deftest gate-resolve-runs-when-no-key-is-in-flight
  ;; The guard must not deadlock the normal path.
  (let [calls (atom 0)]
    (with-redefs [nido.ui.dev/pending-resolve-keys (fn [] #{})
                  nido.coordinator.work/resolve-gate! (fn [& _] (swap! calls inc) {:decision :dismissed})]
      (server/handle-request {:request-method :post
                              :uri "/workstreams/brian/ws-1/gate/dismiss"})
      (settled!)
      (is (= 1 @calls)))))

;; Fix 3: the in-flight guard is keyed per WORKSTREAM, not per action, so a
;; second click for a DIFFERENT action while one is in flight must not resolve
;; again — but handle-post used to render the success toast unconditionally
;; regardless of whether gate-resolve! actually started anything, so the click
;; looked like it worked when it did nothing at all.
(deftest post-gate-action-while-another-is-in-flight-shows-skip-not-success
  (with-redefs [nido.ui.dev/begin-act! (fn [& _] false)
                nido.coordinator.work/resolve-gate! (fn [& _] {:decision :dismissed})]
    (let [resp (server/handle-request
                {:request-method :post
                 :uri "/workstreams/brian/ws-1/gate/dismiss"})]
      (is (= 200 (:status resp)))
      (is (str/includes? (:body resp) "already in flight")
          "the honest already-in-flight copy, not the per-action success toast")
      (is (not (str/includes? (:body resp) "Dismissed — off your radar"))
          "must not claim the dismiss succeeded when it never ran"))))

(deftest post-gate-action-with-nothing-in-flight-still-shows-success
  (with-redefs [nido.ui.dev/pending-resolve-keys (fn [] #{})
                nido.coordinator.work/resolve-gate! (fn [& _] {:decision :dismissed})]
    (let [resp (server/handle-request
                {:request-method :post
                 :uri "/workstreams/brian/ws-1/gate/dismiss"})]
      (settled!)
      (is (= 200 (:status resp)))
      (is (str/includes? (:body resp) "Dismissed — off your radar")
          "the normal path still shows the success confirmation"))))

(deftest resolve-failure-msg-covers-a-skipped-and-an-unresolved-action
  (is (str/includes? (server/resolve-failure-msg {:decision :already-in-flight})
                     "already"))
  (is (str/includes? (server/resolve-failure-msg {:decision :unresolved :error :no-token})
                     "no-token")))

(deftest a-refused-gate-says-why-and-a-restore-between-phases-says-what-to-do
  (is (str/includes? (server/resolve-failure-msg {:decision :phase-refused
                                                  :because "phase 1 has no landing recorded since it opened"})
                     "no landing recorded"))
  (is (str/includes? (server/resolve-failure-msg {:decision :between-phases}) "Assert its gate"))
  (is (nil? (server/resolve-failure-msg {:decision :phase-opened}))))

(deftest post-accept-folds-the-card-answers-in-question-order
  (let [calls (atom [])]
    (with-redefs [nido.coordinator.work/resolve-gate! (fn [p w a & [in]] (swap! calls conj [p w a in]) {:resumed "auto"})
                  nido.coordinator.work/read-gates    (fn [] {:gates [] :unavailable {}})]
      (server/handle-request {:request-method :post :uri "/workstreams/brian/ws-qc/gate/apply"
                              :query-string "entry=6"
                              :body (java.io.ByteArrayInputStream.
                                     (.getBytes "{\"ask\":{\"ws_2dqc\":{\"step\":1,\"answers\":{\"q0\":\"B\",\"q1\":\"\",\"q2\":\"A\"}}}}"))})
      (settled!)
      (is (= [["brian" "ws-qc" :apply {:seq 6 :answers ["B" nil "A"]}]] @calls)
          "the card's answers arrive one per question, in order, a blank kept as nil —
           and the body is read once, so the position and the answers both survive"))))

(deftest post-answer-questions-sends-each-question-its-letter-or-note
  (let [calls (atom [])]
    (with-redefs [nido.coordinator.work/resolve-gate! (fn [p w a & [in]] (swap! calls conj [p w a in]) {:resumed "auto"})
                  nido.coordinator.work/read-gates    (fn [] {:gates [] :unavailable {}})]
      (server/handle-request {:request-method :post :uri "/workstreams/brian/ws-qc/gate/answer-questions"
                              :query-string "entry=8"
                              :body (java.io.ByteArrayInputStream.
                                     (.getBytes (str "{\"ask\":{\"ws_2dqc\":{\"step\":2,"
                                                     "\"answers\":{\"q0\":\"A\",\"q1\":\"\",\"q2\":\"\"},"
                                                     "\"words\":{\"q0\":\"\",\"q1\":\"Yes, for now\",\"q2\":\"\"}}}}")))})
      (settled!)
      (is (= [["brian" "ws-qc" :answer-questions {:seq 8 :answers [{:letter "A"} {:note "Yes, for now"} {}]}]]
             @calls)
          "one pick per question, in order: the letter chosen, the words written as its note, or left open"))))

(deftest post-answer-questions-keeps-a-note-beside-its-letter
  (let [calls (atom [])]
    (with-redefs [nido.coordinator.work/resolve-gate! (fn [p w a & [in]] (swap! calls conj [p w a in]) {:resumed "auto"})
                  nido.coordinator.work/read-gates    (fn [] {:gates [] :unavailable {}})]
      (server/handle-request {:request-method :post :uri "/workstreams/brian/ws-qc/gate/answer-questions"
                              :query-string "entry=8"
                              :body (java.io.ByteArrayInputStream.
                                     (.getBytes (str "{\"ask\":{\"ws_2dqc\":{\"step\":0,"
                                                     "\"answers\":{\"q0\":\"B\",\"q1\":\"\",\"q2\":\"A\",\"q3\":\"\"},"
                                                     "\"notes\":{\"q0\":\"  only after the demo \",\"q1\":\"the question misses the point\",\"q2\":\"   \",\"q3\":\"\"}}}}")))})
      (settled!)
      (is (= [["brian" "ws-qc" :answer-questions
               {:seq 8 :answers [{:letter "B" :note "only after the demo"}
                                 {:note "the question misses the point"}
                                 {:letter "A"}
                                 {}]}]]
             @calls)
          "a letter and a note both kept, a note alone kept, blank words are no note"))))

(deftest post-accept-without-a-card-carries-only-the-position
  (let [calls (atom [])]
    (with-redefs [nido.coordinator.work/resolve-gate! (fn [p w a & [in]] (swap! calls conj [p w a in]) {:resumed "auto"})
                  nido.coordinator.work/read-gates    (fn [] {:gates [] :unavailable {}})]
      (server/handle-request {:request-method :post :uri "/workstreams/brian/ws-old/gate/apply"
                              :query-string "entry=3"})
      (settled!)
      (is (= [["brian" "ws-old" :apply 3]] @calls)))))

(deftest every-page-carries-the-side-chats-of-its-place
  ;; A page draws the side panel for its own location — the chats visible there — and the panel
  ;; follows the location from then on.
  (with-redefs [nido.coordinator.work/workstream (fn [p w _] {:project p :ws-id w :label w :stage :design})
                nido.session.chat/transcript     (fn [_] {:items [] :busy? false})]
    (doseq [req [{:uri "/" :headers {}}
                 {:uri "/workstreams" :query-string "sel=brian:ws-drawn" :headers {}}
                 {:uri "/workstreams/brian/ws-drawn" :headers {}}]]
      (let [html (str (hiccup2.core/html (:side-chat (#'server/rail-ctx req :workstreams "brian" {:needs-count 0}))))]
        (is (str/includes? html "id=\"chat:nido-chat:toggle\"") (:uri req))
        (is (str/includes? html "/_chat/here") (:uri req))))))

(deftest workstream-page-is-the-pane-alone
  ;; A workstream's own path draws its pane with no board beside it, from the same screen
  ;; selection the board's pane is drawn from, and its side chat is the workstream's.
  (with-redefs [nido.coordinator.work/all-grouped (fn [] [{:project "brian"
                                                           :grouped {:in-progress [{:ws-id "other" :origin :scratch
                                                                                    :stage :in-progress :label "Other-row"}]}}])
                project/list-projects (fn [] {"brian" {:directory "/x"}})
                nido.coordinator.work/read-gates (fn [] {:gates [] :unavailable {}})
                nido.coordinator.work/refresh-selected! (fn [& _] nil)
                nido.coordinator.work/workstream (fn [_ _ & _] {:ws-id "ws-1" :project "brian" :origin :scratch
                                                                :stage :in-progress :label "Page-label" :ledger nil
                                                                :sessions []})
                nido.coordinator.work.core/held-ws (fn [_ _] {:state {} :awaiting []})
                nido.session.chat/transcript (fn [_] {:items [] :busy? false})
                nido.ui.server/read-rail-daemon (fn [] {:state :up})]
    (let [body (:body (server/handle-request {:request-method :get :uri "/workstreams/brian/ws-1"}))]
      (is (str/includes? body "Page-label"))
      (is (str/includes? body "id=\"ws-pane\""))
      (is (str/includes? body "class=\"ws-page ws-dock\""))
      (is (not (str/includes? body "Other-row")) "no board on the workstream's page")
      (is (str/includes? body "id=\"chat:nido-chat:toggle\"") "the page carries the side chat"))
    (let [body (:body (server/handle-request {:request-method :get :uri "/workstreams"
                                              :query-string "sel=brian:ws-1"}))]
      (is (str/includes? body "Other-row") "the board keeps its pane beside the list")
      (is (str/includes? body "Page-label")))))

(deftest a-gate-click-carries-the-source-its-card-was-built-from
  (let [payload #(#'server/click-payload {:uri "/workstreams/brian/ws-1/gate/x" :query-string %1} %2 %3)]
    (is (= {:ask "conductor stopped 7"} (payload "ask=conductor+stopped+7" :wake {}))
        "a core ask's card names the ask")
    (is (= {:ask "a1"} (payload "ask=a1" :option-a {})))
    (is (= {:ask "a1" :text "yes"} (payload "ask=a1" :reply {:text "yes"})))
    (is (= 7 (payload "entry=7" :option-a {})) "a ledger card names the record it answers")
    (is (= {:seq 7 :text "left"} (payload "entry=7" :reply {:text "left"})))))

(deftest a-qa-screenshot-is-served-through-the-work-plane-in-its-kept-media-type
  (with-redefs [nido.coordinator.work/qa-screenshot
                (fn [d] (when (= d (apply str (repeat 64 "c")))
                          {:digest d :mime "image/webp"
                           :data (.encodeToString (java.util.Base64/getEncoder) (.getBytes "bytes"))}))]
    (let [resp (server/handle-request {:request-method :get :uri (str "/qa/screenshot/" (apply str (repeat 64 "c")))})]
      (is (= 200 (:status resp)))
      (is (= "image/webp" (get-in resp [:headers "Content-Type"])))
      (is (= "bytes" (slurp (:body resp)))))
    (is (= 404 (:status (server/handle-request {:request-method :get :uri "/qa/screenshot/nope"}))))))

(deftest the-server-dispatches-through-the-vars
  ;; A REPL redefines handle-request; the handler start! hands http-kit must find the new one on
  ;; the next request rather than the value it was started with.
  (let [handler (atom nil)]
    (with-redefs [org.httpkit.server/run-server (fn [h _] (reset! handler h) (fn [] nil))
                  nido.coordinator.work/hold! (fn [] nil)]
      (with-out-str (server/start! {:port 0}))
      (with-redefs [server/handle-request (fn [_] {:status 299 :body "redefined"})]
        (is (= 299 (:status (@handler {:request-method :get :uri "/"})))
            "a request after the redefinition is answered by the new definition"))
      (server/stop!))))
