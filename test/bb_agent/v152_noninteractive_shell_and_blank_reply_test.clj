(ns bb-agent.v152-noninteractive-shell-and-blank-reply-test
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.core :as core]
            [bb-agent.provider :as prov]
            [bb-agent.tool :as tool]
            [bb-agent.tool.process :as tproc]
            [clojure.test :refer [deftest is testing]]))

(defn- with-temp-home [f]
  (let [tmp (fs/create-temp-dir {:prefix "theseus-v152-"})]
    (try
      (with-redefs [config/home (fn [] tmp)]
        (f tmp))
      (finally
        (fs/delete-tree tmp)))))

(deftest shell-env-injects-noninteractive-guards-and-strips-secrets-test
  (testing "sanitized-shell-env enforces CI/GIT_TERMINAL_PROMPT/PAGER/GIT_PAGER/DEBIAN_FRONTEND while stripping secrets"
    (let [clean (tproc/sanitized-shell-env {"PATH" "/usr/bin:/bin"
                                            "PAGER" "less"
                                            "GIT_PAGER" "more"
                                            "OPENAI_API_KEY" "sk-secret"})]
      (is (= "/usr/bin:/bin" (get clean "PATH")))
      (is (not (contains? clean "OPENAI_API_KEY")))
      (is (= "true" (get clean "CI")))
      (is (= "0" (get clean "GIT_TERMINAL_PROMPT")))
      (is (= "cat" (get clean "PAGER")))
      (is (= "cat" (get clean "GIT_PAGER")))
      (is (= "noninteractive" (get clean "DEBIAN_FRONTEND"))))))

(deftest shell-closes-stdin-immediately-without-hanging-test
  (testing "cat / read return immediately with EOF instead of hanging until timeout, while internal pipes still work"
    (with-temp-home
      (fn [tmp]
        (let [cfg {:session/id "v152-stdin" :cwd (str tmp) :approval/mode :auto-all :hooks/enabled? false}
              t0 (System/currentTimeMillis)
              r-cat (tool/handle-tool-request
                     {:tool/name "shell" :tool/args {:cmd "cat" :cwd (str tmp) :timeout-ms 1500}}
                     cfg)
              elapsed (- (System/currentTimeMillis) t0)
              r-pipe (tool/handle-tool-request
                      {:tool/name "shell" :tool/args {:cmd "printf 'hello-pipe' | cat" :cwd (str tmp) :timeout-ms 1500}}
                      cfg)]
          (is (= :ok (:status r-cat)))
          (is (nil? (:timed-out? r-cat)))
          (is (< elapsed 1000) "cat must exit on immediate stdin EOF rather than waiting for timeout")
          (is (= :ok (:status r-pipe)))
          (is (= "hello-pipe" (:stdout r-pipe))))))))

(deftest core-recovers-from-empty-or-whitespace-assistant-reply-test
  (testing "core/run-turn! nudges and recovers when provider emits empty string or whitespace content with no tools"
    (with-temp-home
      (fn [tmp]
        (let [calls (atom 0)]
          (with-redefs [prov/complete (fn [_ _req]
                                        (let [n (swap! calls inc)]
                                          (case n
                                            1 {:role :assistant :content "" :tool/requests []}
                                            2 {:role :assistant :content "   \n\t  " :tool/requests []}
                                            {:role :assistant :content "Recovered final answer." :tool/requests []})))]
            (let [turn (core/run-turn!
                        {:provider :fake
                         :model "m"
                         :session/id "v152-blank-reply"
                         :cwd (str tmp)
                         :approval/mode :auto-all
                         :max-rounds 5
                         :reasoning-nudge-threshold 4}
                        "Summarize status")]
              (is (= 3 @calls))
              (is (= "Recovered final answer." (:assistant/final turn))))))))))
