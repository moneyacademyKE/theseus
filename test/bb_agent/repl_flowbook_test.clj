(ns bb-agent.repl-flowbook-test
  "Verification suite for v2.31.0 (ADR 0232):
   Interactive Flowbooks — datafy serialization, annotated chapters, standalone
   offline HTML notebooks with gotoLocation(idx), GFM Markdown, and secret redaction."
  (:require [babashka.fs :as fs]
            [bb-agent.repl :as repl]
            [bb-agent.repl-flowbook :as fb]
            [bb-agent.repl-session :as rs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(deftest repl-flowbook-exports-datafied-redacted-interactive-html-and-markdown
  (let [ws (str (fs/create-temp-dir {:prefix "theseus-v2310-flowbook-"}))
        html-p (str (fs/path ws "walkthrough.html"))
        md-p (str (fs/path ws "walkthrough.md"))
        gz-p (str (fs/path ws "walkthrough.edn.gz"))
        sid "v2310-fb-sess"]
    (try
      (fs/create-dirs (fs/path ws "src" "demo"))
      (spit (str (fs/path ws "bb.edn")) "{:paths [\"src\"]}\n")
      (spit (str (fs/path ws "src" "demo" "story.clj"))
            (str "(ns demo.story)\n"
                 "(defn make-err [m] (assoc m :ex (ex-info \"datafy-me\" {:code 42}) :tok \"sk-1234567890abcdefghij123456\"))\n"
                 "(defn entry [m] (make-err (assoc m :step 1)))\n"))
      (let [r (repl/run-repl-tool! {:action "trace" :op "run" :target "demo.story"
                                    :code "(demo.story/entry {:init true})"
                                    :cwd ws :session/id sid})
            notes [{:idx 0 :title "Entry <script>alert(1)</script>" :note "Starts pipeline"}
                   {:idx 1 :title "Datafied Ex" :note "Captures ex-info with datafy"}]
            exp-h (repl/run-repl-tool! {:action "trace" :op "flowbook" :file html-p
                                        :title "Bug <Story> Walkthrough" :notes notes
                                        :cwd ws :session/id sid})
            exp-m (repl/run-repl-tool! {:action "trace" :op "flowbook" :file md-p
                                        :title "Bug Story Walkthrough" :notes notes
                                        :cwd ws :session/id sid})
            md-no-notes (fb/render-markdown {:title "No Notes" :frames [{:idx 0 :fn "a/b" :ms 1.0 :ret :ok}]})
            saved (repl/run-repl-tool! {:action "trace" :op "save" :file gz-p
                                        :title "Saved Story" :notes notes
                                        :cwd ws :session/id sid})
            html (slurp html-p)
            md (slurp md-p)
            arch (fb/read-archive gz-p)]
        (is (= :ok (:status r)) (pr-str r))
        (is (= :ok (:status exp-h)) (pr-str exp-h))
        (is (= :html (:trace/format exp-h)))
        (is (= :ok (:status exp-m)) (pr-str exp-m))
        (is (= :md (:trace/format exp-m)))
        (is (= :ok (:status saved)) (pr-str saved))
        (is (str/includes? html "gotoLocation("))
        (is (str/includes? html "Bug &lt;Story&gt; Walkthrough"))
        (is (not (str/includes? html "<script>alert(1)</script>")))
        (is (not (str/includes? html "sk-1234567890")))
        (is (str/includes? html "datafy-me"))
        (is (str/includes? md "## Chapters & Bookmarks"))
        (is (str/includes? md "## Hotspot Stats"))
        (is (str/includes? md-no-notes "## Hotspot Stats"))
        (is (not (str/includes? md "sk-1234567890")))
        (is (true? (:ok? arch)))
        (is (= "Saved Story" (get-in arch [:flowbook :title])))
        (is (= 2 (count (get-in arch [:flowbook :notes]))))
        (let [ex-val (get-in (second (get-in arch [:flowbook :frames])) [:ret :ex])]
          (is (map? ex-val) "ex-info was serialized via clojure.datafy/datafy")
          (is (= {:code 42} (:data ex-val)))))
      (finally
        (rs/stop-server! ws)
        (fs/delete-tree ws)))))

(deftest repl-trace-graph-and-domain-io-lens-derive-mermaid-and-redacted-io
  (let [ws (str (fs/create-temp-dir {:prefix "theseus-v2320-gl-"}))
        sid "v2320-gl-sess"]
    (try
      (fs/create-dirs (fs/path ws "src" "demo"))
      (spit (str (fs/path ws "bb.edn")) "{:paths [\"src\"]}\n")
      (spit (str (fs/path ws "src" "demo" "io.clj"))
            (str "(ns demo.io)\n"
                 "(defn sqlite-query [sql] [{:ok 1 :sql sql}])\n"
                 "(defn http-get [req] (sqlite-query \"SELECT 1\") {:status 200 :url (:url req)})\n"
                 "(defn handle-tool-request [req] (http-get {:url \"https://api.example.com?token=sk-1234567890abcdefghij123456\"}) {:status :ok})\n"))
      (let [r (repl/run-repl-tool! {:action "trace" :op "run" :target "demo.io"
                                    :code "(demo.io/handle-tool-request {:tool/name \"fetch\"})"
                                    :cwd ws :session/id sid})
            g (repl/run-repl-tool! {:action "trace" :op "graph" :cwd ws :session/id sid})
            l-all (repl/run-repl-tool! {:action "trace" :op "lens" :cwd ws :session/id sid})
            l-http (repl/run-repl-tool! {:action "trace" :op "lens" :kind "http" :cwd ws :session/id sid})
            http-ev (first (:events l-http))]
        (is (= :ok (:status r)) (pr-str r))
        (is (= :ok (:status g)) (pr-str g))
        (is (= 3 (:node-count g)))
        (is (= 2 (:edge-count g)))
        (is (str/includes? (:mermaid g) "flowchart LR"))
        (is (str/includes? (:mermaid g) "-->|"))
        (is (= :ok (:status l-all)) (pr-str l-all))
        (is (= 3 (:event-count l-all)))
        (is (= {:tool 1 :http 1 :sql 1} (:counts l-all)))
        (is (= 1 (:event-count l-http)))
        (is (= 200 (:status http-ev)))
        (is (= "demo.io/handle-tool-request" (:root-fn http-ev)))
        (is (not (str/includes? (str (:url http-ev)) "sk-1234567890"))))
      (finally
        (rs/stop-server! ws)
        (fs/delete-tree ws)))))
