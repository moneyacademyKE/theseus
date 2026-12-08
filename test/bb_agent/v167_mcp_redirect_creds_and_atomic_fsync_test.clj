(ns bb-agent.v167-mcp-redirect-creds-and-atomic-fsync-test
  "Red/Green tests for v1.67.0 (ADR 0083):
   1. MCP client never follows HTTP 3xx redirects (no-redirect SSRF & header-leak guard).
   2. Cloud/CLI credential store protection (~/.kube/config, ~/.docker/config.json,
      ~/.npmrc, ~/.pypirc, ~/.config/gh/hosts.yml, ~/.config/gcloud/*) including symlinks.
   3. atomic-io/write-atomic-file! fsync durability and roundtrip integrity."
  (:require [babashka.fs :as fs]
            [bb-agent.platform :as platform]
            [bb-agent.atomic-io :as aio]
            [bb-agent.mcp-client :as mcp]
            [bb-agent.tool.path :as tpath]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [org.httpkit.server :as hk]))

(deftest mcp-client-refuses-http-redirects-without-following-test
  (testing "real HTTP 302 redirect on MCP endpoint is refused and redirect target is never hit"
    (let [target-hits (atom 0)
          port-p (promise)
          stop-fn (hk/run-server
                   (fn [{:keys [uri]}]
                     (if (= "/mcp" uri)
                       {:status 302
                        :headers {"Location" (str "http://127.0.0.1:" @port-p "/internal")}
                        :body ""}
                       (do
                         (swap! target-hits inc)
                         {:status 200
                          :headers {"Content-Type" "application/json"}
                          :body "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"protocolVersion\":\"2025-03-26\"}}"})))
                   {:ip "127.0.0.1" :port 0 :legacy-return-value? false})
          port (hk/server-port stop-fn)]
      (deliver port-p port)
      (try
        (let [res (mcp/connect {:url (str "http://127.0.0.1:" port "/mcp")
                                :timeout-ms 2000})]
          (is (false? (:ok? res)))
          (is (= 302 (:http/status res)))
          (is (str/includes? (str/lower-case (str (:error res))) "redirect"))
          (is (= 0 @target-hits) "redirect target must never be requested"))
        (finally
          (hk/server-stop! stop-fn))))))

(deftest protected-secret-path-blocks-cloud-and-cli-credential-stores-test
  (let [home (System/getProperty "user.home")
        tmp (fs/create-temp-dir {:prefix "theseus-v167-creds-"})]
    (try
      (testing "user-home cloud & registry credential files are protected for read and write"
        (doseq [rel [[".kube" "config"]
                     [".docker" "config.json"]
                     [".npmrc"]
                     [".pypirc"]
                     [".config" "gh" "hosts.yml"]
                     [".config" "gcloud" "credentials.db"]
                     [".config" "gcloud" "application_default_credentials.json"]]]
          (let [p (apply fs/path home rel)]
            (is (true? (tpath/protected-secret-path? p)) (str "Expected protected-secret-path? for " p))
            (is (true? (tpath/protected-write-path? p)) (str "Expected protected-write-path? for " p)))))

      (testing "symlink inside workspace pointing to ~/.kube/config is also blocked"
        (when (platform/symlinks-supported?)
          (let [link (fs/path tmp "kube-link")
                target (fs/path home ".kube" "config")]
            (fs/create-sym-link link target)
            (is (true? (tpath/protected-secret-path? link))))))

      (testing "project-local files with similar names outside user-home stay allowed"
        (doseq [name [".npmrc" "config.json" "hosts.yml"]]
          (let [p (fs/path tmp name)]
            (is (false? (tpath/protected-secret-path? p)) (str "Project-local file should stay allowed: " p)))))
      (finally
        (fs/delete-tree tmp)))))

(deftest write-atomic-file-fsync-roundtrip-test
  (let [tmp (fs/create-temp-dir {:prefix "theseus-v167-aio-"})
        f (fs/path tmp "sub" "data.txt")]
    (try
      (aio/write-atomic-file! f "v167-hello\n")
      (is (= "v167-hello\n" (slurp (str f))))
      (aio/write-atomic-file! f "v167-updated\n")
      (is (= "v167-updated\n" (slurp (str f))))
      (is (= 1 (count (fs/list-dir (fs/parent f)))) "no leftover .tmp files")
      (finally
        (fs/delete-tree tmp)))))
