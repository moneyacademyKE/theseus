(ns bb-agent.v135-check-first-compaction-test
  "Red/Green TDD tests for v1.35.0 (ADR 0051):
   1. Check-first pre-write/edit syntax guard for .json and .edn files
   2. Offload-path & exit-hint preservation across context compaction breadcrumbs"
  (:require [babashka.fs :as fs]
            [bb-agent.compression :as compression]
            [bb-agent.config :as config]
            [bb-agent.tool :as tool]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- tmp-dir [tag]
  (let [d (str (fs/temp-dir) "/theseus-v135-" tag "-" (random-uuid))]
    (fs/create-dirs d)
    d))

(deftest check-first-json-and-edn-syntax-guard
  (let [home (tmp-dir "syn")
        json-path (str (fs/path home "cfg.json"))
        edn-path (str (fs/path home "cfg.edn"))]
    (with-redefs [config/home (constantly home)]
      (testing "write_file refuses malformed JSON before touching disk"
        (let [res (tool/handle-tool-request
                   {:tool/name "write_file" :approval/policy :auto-all
                    :tool/args {:path json-path :content "{\"a\": 1,}"}}
                   {:session/id "s-syn" :cwd home :repl/enforce false})]
          (is (= :error (:status res)))
          (is (false? (:executed? res)))
          (is (str/includes? (str/lower-case (str (:error/message res))) "json"))
          (is (not (fs/exists? json-path)))))
      (testing "write_file accepts valid JSON and edit_file refuses corrupting it"
        (let [ok-w (tool/handle-tool-request
                    {:tool/name "write_file" :approval/policy :auto-all
                     :tool/args {:path json-path :content "{\"ok\": true}\n"}}
                    {:session/id "s-syn" :cwd home :repl/enforce false})
              bad-e (tool/handle-tool-request
                     {:tool/name "edit_file" :approval/policy :auto-all
                      :tool/args {:path json-path :old_text "true" :new_text "true,"}}
                     {:session/id "s-syn" :cwd home :repl/enforce false})]
          (is (= :ok (:status ok-w)))
          (is (= :error (:status bad-e)))
          (is (false? (:executed? bad-e)))
          (is (= "{\"ok\": true}\n" (slurp json-path)))))
      (testing "write_file refuses malformed EDN and accepts valid EDN with #inst tags"
        (let [bad-edn (tool/handle-tool-request
                       {:tool/name "write_file" :approval/policy :auto-all
                        :tool/args {:path edn-path :content "{:a [1 2"}}
                       {:session/id "s-syn" :cwd home :repl/enforce false})
              ok-edn (tool/handle-tool-request
                      {:tool/name "write_file" :approval/policy :auto-all
                       :tool/args {:path edn-path :content "{:ts #inst \"2026-12-04T00:00:00Z\" :ok true}\n"}}
                      {:session/id "s-syn" :cwd home :repl/enforce false})]
          (is (= :error (:status bad-edn)))
          (is (false? (:executed? bad-edn)))
          (is (str/includes? (str/lower-case (str (:error/message bad-edn))) "edn"))
          (is (= :ok (:status ok-edn))))))))

(deftest compaction-breadcrumbs-preserve-offload-path-and-exit-hint
  (testing "prune-old-tool-results preserves :aci/offload-path and :aci/exit-hint in 1-line breadcrumbs"
    (let [offload "/tmp/theseus/state/tool-outputs/s1-shell-123.txt"
          msgs [{:role :user :content "run tests"}
                {:role :tool
                 :tool/results [{:tool/name "shell"
                                 :status :error
                                 :stdout (apply str (repeat 500 "log "))
                                 :aci/offload-path offload
                                 :aci/exit-hint "Exit 127: command not found — verify PATH"}]}
                {:role :tool
                 :tool/results [{:tool/name "read_file" :status :ok :content "recent-1"}]}
                {:role :tool
                 :tool/results [{:tool/name "read_file" :status :ok :content "recent-2"}]}]
          pruned (compression/prune-old-tool-results msgs 2)
          old-crumb (:content (nth pruned 1))]
      (is (string? old-crumb))
      (is (str/includes? old-crumb offload))
      (is (str/includes? old-crumb "Exit 127"))
      (is (= "recent-2" (get-in (nth pruned 3) [:tool/results 0 :content]))))))
