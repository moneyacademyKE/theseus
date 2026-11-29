(ns bb-agent.web-deck-test
  "The deck's HTTP surface end to end, in-process: the SSE push channel
  (unauthorized close, first snapshot, change-triggered push) plus
  regression on the JSON routes the push composes over.

  The home dir is redef'd to a temp dir for the whole suite; the SSE
  broadcaster thread is created via bound-fn inside that scope, so the
  push reads the sandbox too. The JSON routes are exercised through
  web/app directly — it is one pure function request->response — while
  the stream goes over a real socket, so the frames are the wire format
  EventSource actually consumes."
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [bb-agent.approval :as approval]
            [bb-agent.config :as config]
            [bb-agent.web :as web]
            [bb-agent.web-auth :as auth]
            [bb-agent.web-turn :as turn])
  (:import (java.io BufferedReader InputStreamReader)
           (java.net Socket)))

;; ---------- a minimal SSE client over a raw socket ----------

(defn- open-stream!
  "GET /api/events on a raw socket. Consumes the HTTP head and returns
  a BufferedReader positioned at the first SSE frame. 8s so-timeout so
  a missing push fails the test instead of hanging it."
  [port query]
  (let [sock (Socket. "127.0.0.1" (int port))]
    (.setSoTimeout sock 8000)
    (let [os (.getOutputStream sock)]
      (.write os (.getBytes (str "GET /api/events" query " HTTP/1.1\r\n"
                                 "Host: localhost\r\n"
                                 "Accept: text/event-stream\r\n\r\n")
                            "UTF-8"))
      (.flush os))
    (let [rdr (BufferedReader. (InputStreamReader. (.getInputStream sock) "UTF-8"))]
      (loop []
        (when-not (str/blank? (try (.readLine rdr) (catch Exception _ "")))
          (recur)))
      rdr)))

(defn- read-event!
  "The next data-carrying SSE frame; ping heartbeats are skipped.
  {:event name :data string}, or nil at EOF/timeout."
  [rdr]
  (loop [event nil data nil]
    (let [line (try (.readLine rdr) (catch Exception _ ::eof))]
      (cond
        (or (nil? line) (= ::eof line)) nil
        (str/starts-with? line "event:") (recur (str/trim (subs line 6)) data)
        (str/starts-with? line "data:")  (recur event (str/trim (subs line 5)))
        (str/blank? line) (if (and event data)
                            (if (= event "ping")
                              (recur nil nil)
                              {:event event :data data})
                            (recur nil nil))
        :else (recur event data)))))

;; ---------- fixture: sandboxed home, live token, booted deck ----------

(def ^:private token (atom nil))
(def ^:private deck-port (atom nil))
(def ^:private deck-stop (atom nil))

(use-fixtures :once
  (fn [f]
    (let [dir (fs/create-temp-dir {:prefix "theseus-web-test"})]
      (fs/create-dirs (fs/path (str dir) "state" "rsi"))
      (spit (str (fs/path (str dir) "state" "rsi" "digest.md")) "initial digest\n")
      ;; a running synthetic job so the jobs map is non-empty in pushes
      (swap! turn/jobs assoc "job-test-1"
             {:job/id "job-test-1" :session/id "s" :status :running
              :events [] :submitted-at (System/currentTimeMillis)})
      (with-redefs [config/home (constantly (str dir))]
        (auth/reset-sessions!)
        (auth/reset-login-failures!)
        (auth/set-password! "deck-pass")
        (reset! token (:token (auth/login! "deck-pass")))
        (reset! deck-port (+ 21000 (rand-int 30000)))
        (reset! deck-stop (web/start-deck! @deck-port))
        (try
          (f)
          (finally
            (@deck-stop)
            (swap! turn/jobs dissoc "job-test-1")
            (fs/delete-tree dir)))))))

;; ---------- the stream ----------

(deftest unauthorized-stream-gets-event-and-close
  (testing "a dead token is told why, then the pipe closes"
    (let [rdr (open-stream! @deck-port "?token=not-a-token")]
      (let [ev (read-event! rdr)]
        (is (= "unauthorized" (:event ev)))
        (is (map? (json/parse-string (:data ev) false))))
      (is (nil? (read-event! rdr)) "server should close after the verdict"))))

(deftest stream-delivers-the-whole-deck-on-change
  (let [rdr (open-stream! @deck-port (str "?token=" @token))
        ev1 (read-event! rdr)
        st1 (json/parse-string (:data ev1) false)]
    (testing "first frame: the full snapshot, jobs included"
      (is (= "state" (:event ev1)))
      (is (map? st1))
      (doseq [k ["status" "turns" "tools" "rsi" "sessions" "goals"
                 "schedules" "session-list" "jobs"]]
        (is (contains? st1 k) (str "missing " k)))
      (is (= "running" (get-in st1 ["jobs" "job-test-1" "status"])))
      (is (= "initial digest\n" (get-in st1 ["rsi" "md"]))))
    (testing "a state-file change pushes a new frame within seconds"
      (spit (str (fs/path (str (config/home)) "state" "rsi" "digest.md"))
            "changed digest\n")
      (let [ev2 (read-event! rdr)]
        (is (= "state" (:event ev2)))
        (is (= "changed digest\n"
               (get-in (json/parse-string (:data ev2) false) ["rsi" "md"])))))))

(deftest late-joining-client-gets-current-state
  (testing "a client connecting after the deck settled gets the current
             snapshot within one pulse — never a blank wait for change"
    (spit (str (fs/path (str (config/home)) "state" "rsi" "digest.md"))
          "late-join digest\n")
    ;; first client rides the change; the deck state is now settled
    (let [r1 (open-stream! @deck-port (str "?token=" @token))]
      (is (= "state" (:event (read-event! r1)))))
    ;; second client joins while nothing changes
    (let [r2 (open-stream! @deck-port (str "?token=" @token))
          ev (read-event! r2)]
      (is (= "state" (:event ev)))
      (is (= "late-join digest\n"
             (get-in (json/parse-string (:data ev) false) ["rsi" "md"]))))))

(deftest sse-head-carries-no-transform
  (testing "the push stream opts out of edge rewriting/compression (issue #36)
             — a Cloudflare edge left free to transform held the authed
             stream from its first byte while unauthorized frames passed"
    (let [sock (Socket. "127.0.0.1" (int @deck-port))]
      (.setSoTimeout sock 8000)
      (let [os (.getOutputStream sock)]
        (.write os (.getBytes (str "GET /api/events?token=" @token " HTTP/1.1\r\n"
                                   "Host: localhost\r\n"
                                   "Accept: text/event-stream\r\n\r\n")
                          "UTF-8"))
        (.flush os))
      (let [rdr (BufferedReader. (InputStreamReader. (.getInputStream sock) "UTF-8"))
            head (loop [acc []]
                   (let [line (try (.readLine rdr) (catch Exception _ ""))]
                     (if (or (nil? line) (str/blank? line))
                       (vec acc)
                       (recur (conj acc (str/lower-case line))))))]
        (.close sock)
        (is (some #(.contains ^String % "cache-control: no-cache, no-transform")
                  head)
            (str "sse head was: " (pr-str head)))))))

;; ---------- the routes the push composes over (regression) ----------

(deftest json-routes-keep-answering
  (testing "/api/status with a live Bearer token"
    (let [res (web/app {:request-method :get :uri "/api/status"
                        :headers {"authorization" (str "Bearer " @token)}})]
      (is (= 200 (:status res)))
      (is (contains? (json/parse-string (:body res) false) "now"))))
  (testing "without a token the JSON routes stay gated"
    (let [res (web/app {:request-method :get :uri "/api/status" :headers {}})]
      (is (= 401 (:status res)))
      (is (= "unauthorized" (get (json/parse-string (:body res) false) "error"))))))

(deftest state-route-serves-the-full-snapshot
  (testing "/api/state — the poll-fallback surface, token-gated"
    (let [res (web/app {:request-method :get :uri "/api/state"
                        :headers {"authorization" (str "Bearer " @token)}})
          st  (json/parse-string (:body res) false)]
      (is (= 200 (:status res)))
      (doseq [k ["status" "turns" "tools" "rsi" "sessions" "goals"
                 "schedules" "session-list" "jobs"]]
        (is (contains? st k) (str "missing " k)))))
  (testing "same gate as the rest of the API"
    (let [res (web/app {:request-method :get :uri "/api/state" :headers {}})]
      (is (= 401 (:status res))))))

(deftest usage-endpoint-buckets-the-ledger
  (testing "/api/usage — 30 zero-filled daily buckets, newest last"
    (let [today  (str (java.time.LocalDate/now))
          yday   (str (.minusDays (java.time.LocalDate/now) 1))
          ev     (fn [d tokens] {:usage/event :turn :created/at (str d "T12:00:00Z")
                                 :tokens/total tokens :cost/estimate-usd 0.0 :ok true})]
      (spit (str (fs/path (str (config/home)) "state" "usage.edn"))
            (pr-str [(ev yday 100) (ev yday 50) (ev today 42)]))
      (let [res (web/app {:request-method :get :uri "/api/usage"
                          :headers {"authorization" (str "Bearer " @token)}})
            rows (json/parse-string (:body res) false)]
        (is (= 200 (:status res)))
        (is (= 30 (count rows)))
        (is (= today (get (nth rows 29) "date")) "newest last — time flows right")
        (is (= 42 (get (nth rows 29) "tokens")))
        (is (= 1 (get (nth rows 29) "turns")))
        (is (= 150 (get (nth rows 28) "tokens")) "yesterday's two turns summed")
        (is (= 0 (get (nth rows 0) "tokens")) "ancient days zero-filled"))))
  (testing "same gate as the rest of the API"
    (let [res (web/app {:request-method :get :uri "/api/usage" :headers {}})]
      (is (= 401 (:status res))))))

(deftest search-endpoint-runs-fts-over-sessions
  (fs/create-dirs (fs/path (str (config/home)) "state" "sessions"))
  (spit (str (fs/path (str (config/home)) "state" "sessions" "search-fixture.edn"))
        (pr-str [{:user/input "route fixture query"
                  :assistant/final "the kanarphrase hides here"
                  :source :web :turn/ok true}]))
  (testing "auth'd query returns the hit with snippet markers"
    (let [res (web/app {:request-method :get
                        :uri "/api/search"
                        :query-string "q=kanarphrase"
                        :headers {"authorization" (str "Bearer " @token)}})
          body (json/parse-string (:body res) true)]
      (is (= 200 (:status res)))
      (is (= 1 (count body)))
      (is (= "search-fixture" (:id (first body))))
      (is (str/includes? (str (:snippet (first body))) "kanarphrase"))))
  (testing "same gate as the rest of the API"
    (let [res (web/app {:request-method :get
                        :uri "/api/search" :query-string "q=kanarphrase"
                        :headers {}})]
      (is (= 401 (:status res)))))
  (testing "missing query is a 400, not a crash"
    (let [res (web/app {:request-method :get :uri "/api/search"
                        :headers {"authorization" (str "Bearer " @token)}})]
      (is (= 400 (:status res)))))
  (testing "garbage queries reduce to nothing rather than FTS syntax errors"
    (let [res (web/app {:request-method :get
                        :uri "/api/search" :query-string "q=%22%28AND%29%22"
                        :headers {"authorization" (str "Bearer " @token)}})]
      (is (= 200 (:status res))))))

(deftest static-shell-serves
  (let [res (web/app {:request-method :get :uri "/" :headers {}})]
    (is (= 200 (:status res)))
    (is (str/includes? (:body res) "THESEUS"))
    (is (re-find #"/css/pinball\.css\?v=\d+" (:body res))
        "index.html stamps dynamic per-boot ?v= onto stylesheets to prevent CDN/browser cache drift")
    (is (re-find #"/js/main\.js\?v=\d+" (:body res))
        "index.html stamps dynamic per-boot ?v= onto main.js")))

(deftest vendor-assets-serve
  (testing "vendored markdown libs serve through the whitelist, banners intact"
    (doseq [[uri banner] [["/vendor/marked.min.js" "marked v15"]
                          ["/vendor/purify.min.js" "DOMPurify"]
                          ["/vendor/uplot.min.js" "uPlot (v1.6.32)"]
                          ["/vendor/highlight.min.js" "Highlight.js v11.11.1"]
                          ["/vendor/highlight-clojure.min.js" "clojure` grammar"]]]
      (let [res (web/app {:request-method :get :uri uri :headers {}})]
        (is (= 200 (:status res)) uri)
        (is (str/includes? (:body res) banner) uri))))
  (testing "a path outside the whitelist still 404s"
    (let [res (web/app {:request-method :get :uri "/vendor/evil.js" :headers {}})]
      (is (= 404 (:status res)))))
  (testing "cache policy: vendors immutable for a year, our modules revalidate"
    (let [vendor (web/app {:request-method :get :uri "/vendor/marked.min.js" :headers {}})]
      (is (= "public, max-age=31536000, immutable"
             (get-in vendor [:headers "Cache-Control"])))
      (doseq [uri ["/js/main.js" "/js/time.js" "/js/command-palette.js" "/js/cockpit-jobs.js"
                   "/js/cockpit-ux.js" "/js/deck-drawers.js"
                   "/css/tokens.css" "/css/deck.css" "/css/content.css" "/css/cockpit.css"]]
        (let [own (web/app {:request-method :get :uri uri :headers {}})]
          (is (= 200 (:status own)) uri)
          (is (= "no-store, no-cache, must-revalidate, max-age=0"
                 (get-in own [:headers "Cache-Control"])) uri))))))

(deftest out-of-process-rotation-kills-sessions
  (testing "a password record rewritten by another process revokes this
             process's live sessions at the next check (issue #38)"
    (let [record (java.io.File. (str (auth/password-file)))]
      (is (true? (auth/session-live? @token)) "precondition: token live")
      (try
        ;; the other process: writes a fresh record and never touches
        ;; this process's session atom. Cheap iterations are fine —
        ;; login honors the record's own iteration count.
        (spit record (pr-str (auth/hash-password "rotated-x9" 1000)))
        (.setLastModified record (+ (.lastModified record) 5000))
        (is (false? (auth/session-live? @token))
            "the live token must die on the next session check")
        (is (= 401 (:status (web/app {:request-method :get :uri "/api/status"
                                      :headers {"authorization"
                                                (str "Bearer " @token)}}))))
        (let [fresh (auth/login! "rotated-x9")]
          (is (map? fresh) "login with the new secret works")
          (is (= 200 (:status (web/app {:request-method :get :uri "/api/status"
                                        :headers {"authorization"
                                                  (str "Bearer " (:token fresh))}}))))
          ;; the durable table must not resurrect the dead token
          (auth/load-sessions!)
          (is (false? (auth/session-live? @token)) "restart must not revive it")
          (is (true? (auth/session-live? (:token fresh)))
              "restart keeps the token minted under the live secret"))
        (finally
          ;; restore the shared fixture state for the rest of the suite
          (auth/reset-login-failures!)
          (auth/set-password! "deck-pass")
          (reset! token (:token (auth/login! "deck-pass"))))))))

(deftest open-sse-stream-closes-on-logout
  (testing "an already-open SSE client receives unauthorized and closes when its token is revoked"
    (let [session (auth/login! "deck-pass")
          tok (:token session)
          rdr (open-stream! @deck-port (str "?token=" tok))
          ev1 (read-event! rdr)]
      (is (= "state" (:event ev1)))
      (auth/logout! tok)
      (let [ev2 (read-event! rdr)]
        (is (= "unauthorized" (:event ev2)))
        (is (nil? (read-event! rdr)))))))

(deftest reconcile-orphaned-approvals-on-recover
  (testing "recover-lane! reconciles orphaned :web approvals without touching :telegram"
    (let [web-p (approval/create-pending! "s-web" :web {:tool/name "shell" :tool/args {:cmd "ls"}})
          tg-p  (approval/create-pending! "s-tg" :telegram {:tool/name "shell" :tool/args {:cmd "pwd"}})
          report (turn/recover-lane!)
          after (:pending (approval/load-state))]
      (is (contains? (set (:reconciled-approvals report)) (:approval/id web-p)))
      (is (not (contains? after (:approval/id web-p))) "orphaned :web pending removed")
      (is (contains? after (:approval/id tg-p)) ":telegram pending untouched")
      (approval/reconcile-channel! :telegram)
      (is (not (contains? (:pending (approval/load-state)) (:approval/id tg-p)))))))
