(ns bb-agent.v198-lossless-truncation-offload-test
  "Red/green TDD suite for v1.98.0 (ADR 0114):
   Verifies `aci/bounded-with-offload!` and lossless disk spill + read_file
   recovery pointers across all 8 formerly lossy truncation sites."
  (:require [babashka.fs :as fs]
            [bb-agent.a2a-client :as a2a]
            [bb-agent.a2a-tool :as a2a-tool]
            [bb-agent.aci :as aci]
            [bb-agent.browser-tool :as browser-tool]
            [bb-agent.config :as config]
            [bb-agent.mcp-client :as mcp]
            [bb-agent.repl :as repl]
            [bb-agent.session :as session]
            [bb-agent.telegram-extract :as tg-extract]
            [bb-agent.telegram-voice :as tg-voice]
            [bb-agent.tool :as tool]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- extract-saved-path [s]
  (second (re-find #"saved: (\S+)" (str s))))

(deftest aci-bounded-with-offload-spills-full-text-and-skips-io-when-under-cap
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-v198-aci-"}))]
    (try
      (with-redefs [config/home (constantly tmp)]
        (testing "under cap performs zero disk I/O"
          (let [res (aci/bounded-with-offload! "short text" 500 {:tag "demo"})]
            (is (false? (:truncated? res)))
            (is (= "short text" (:text res)))
            (is (nil? (:offload-path res)))
            (is (not (fs/exists? (fs/path tmp "state" "tool-outputs"))))))
        (testing "over cap spills full text to 0600 file and honors strict-cap?"
          (let [raw (str "HEAD-" (apply str (repeat 200 "abcdefghij")) "-TAIL-END")
                res (aci/bounded-with-offload! raw 400 {:session-id "s1" :tag "demo" :strict-cap? true})]
            (is (true? (:truncated? res)))
            (is (<= (count (:text res)) 400))
            (is (string? (:offload-path res)))
            (is (fs/exists? (:offload-path res)))
            (is (= raw (slurp (:offload-path res)))))))
      (finally (fs/delete-tree tmp)))))

(deftest lossy-tools-and-extractors-spill-full-output-losslessly
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-v198-sites-"}))
        huge-25k (str "START-" (apply str (repeat 2500 "0123456789")) "-END-MARKER")]
    (try
      (with-redefs [config/home (constantly tmp)]
        (testing "a2a_task spills full output > 20KB"
          (with-redefs [a2a/run-task (constantly {:ok? true :task-id "t1" :text huge-25k})]
            (let [r (a2a-tool/a2a-task {:url "http://127.0.0.1:18790" :text "go"})
                  p (extract-saved-path (:output r))]
              (is (= :ok (:status r)))
              (is (<= (count (:output r)) a2a-tool/max-output-chars))
              (is (some? p))
              (is (str/ends-with? (slurp p) "-END-MARKER")))))

        (testing "browser_read spills full page > 20KB"
          (with-redefs [mcp/connect (constantly {:ok? true})
                        mcp/call-tool (fn [_ tool-name _]
                                        (case tool-name
                                          "tabs" {:ok? true :result {:content [{:type "text" :text "opened page 7"}]}}
                                          "read" {:ok? true :result {:content [{:type "text" :text huge-25k}]}}))]
            (let [r (browser-tool/read-page {:url "https://example.com"})
                  p (extract-saved-path (:output r))]
              (is (= :ok (:status r)))
              (is (<= (count (:output r)) browser-tool/max-output-chars))
              (is (some? p))
              (is (str/ends-with? (slurp p) "-END-MARKER")))))

        (testing "mcp_client spills oversized tool result"
          (let [resp {:ok? true :result {:content [{:type "text" :text huge-25k}]}}
                bounded (#'mcp/bound-tool-result resp 500)
                txt (get-in bounded [:result :content 0 :text])
                p (extract-saved-path txt)]
            (is (true? (:truncated? bounded)))
            (is (some? p))
            (is (= huge-25k (slurp p)))))

        (testing "telegram_extract spills oversized text attachment"
          (let [doc-f (str (fs/path tmp "big.txt"))]
            (spit doc-f huge-25k)
            (let [out (tg-extract/extract-text {:path doc-f :mime "text/plain"} {:max-chars 500})
                  p (extract-saved-path out)]
              (is (<= (count out) 500))
              (is (some? p))
              (is (= huge-25k (slurp p))))))

        (testing "telegram_voice spills oversized transcript"
          (let [res (tg-voice/transcribe {:path "/tmp/v.ogg"}
                                         {:resolve-bin (constantly "/usr/bin/true")
                                          :exec (fn [_ _] {:exit 0 :out huge-25k :err ""})
                                          :max-chars 500})
                p (:offload/path res)]
            (is (true? (:transcribed? res)))
            (is (<= (count (:text res)) 500))
            (is (some? p))
            (is (= huge-25k (slurp p)))))

        (testing "read_session_turns spills oversized turn slice"
          (session/append-turn! "s-big" {:user/input huge-25k :assistant/final "ok"})
          (let [r (tool/execute-tool-request {:tool/name "read_session_turns"
                                              :tool/args {:from 0 :to 0 :session/id "s-big"}})
                p (:offload/path r)]
            (is (= :ok (:status r)))
            (is (true? (:truncated? r)))
            (is (some? p))
            (is (str/includes? (slurp p) "-END-MARKER"))))

        (testing "repl_eval spills oversized output > 16KB"
          (let [out (#'repl/bound-str huge-25k)
                p (extract-saved-path out)]
            (is (<= (count out) 16000))
            (is (some? p))
            (is (= huge-25k (slurp p))))))
      (finally (fs/delete-tree tmp)))))
