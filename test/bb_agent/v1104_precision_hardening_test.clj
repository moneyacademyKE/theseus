(ns bb-agent.v1104-precision-hardening-test
  (:require [babashka.fs :as fs]
            [bb-agent.a2a-client :as a2a-client]
            [bb-agent.a2a-tool :as a2a-tool]
            [bb-agent.approval :as approval]
            [bb-agent.browser-tool :as browser-tool]
            [bb-agent.policy :as policy]
            [bb-agent.security :as security]
            [bb-agent.shell-lexer :as shell-lexer]
            [clojure.test :refer [deftest is testing]]))

;; ---------------------------------------------------------------------------
;; 1. Multi-record DNS SSRF guard (security + browser_tool + a2a_tool)
;; ---------------------------------------------------------------------------

(deftest check-url-ssrf-resolved-blocks-split-record-and-internal-hosts
  (testing "Blocks when ANY resolved DNS record is private/metadata/loopback (split-record bypass)"
    (let [res (security/check-url-ssrf-resolved
               "https://dual-homed.example.com/hook"
               {:resolve-fn (fn [_] ["93.184.216.34" "169.254.169.254"])})]
      (is (false? (:allowed? res)))
      (is (= :resolved-metadata-or-link-local (:reason res))))
    (let [res (security/check-url-ssrf-resolved
               "https://rebind.example.com/api"
               {:resolve-fn (fn [_] ["93.184.216.34" "127.0.0.1"])})]
      (is (false? (:allowed? res)))
      (is (= :resolved-loopback-host (:reason res))))
    (let [res (security/check-url-ssrf-resolved
               "https://corp-alias.example.com/api"
               {:resolve-fn (fn [_] ["10.0.0.42"])})]
      (is (false? (:allowed? res)))
      (is (= :resolved-private-network (:reason res)))))

  (testing "Rejects .local and .internal mDNS/cloud hostnames lexically"
    (is (false? (:allowed? (security/check-url-ssrf-resolved "https://printer.local/admin"))))
    (is (false? (:allowed? (security/check-url-ssrf-resolved "https://db.internal/metrics")))))

  (testing "Benign neighbors: multi-record public IPv4+IPv6 DNS allowed"
    (let [res (security/check-url-ssrf-resolved
               "https://example.com/docs"
               {:resolve-fn (fn [_] ["93.184.216.34" "2606:2800:220:1:248:1893:25c8:1946"])})]
      (is (true? (:allowed? res)))))

  (testing "Strict fail-closed DNS mode rejects resolution errors while default tolerates offline sandbox"
    (let [boom (fn [_] (throw (java.net.UnknownHostException. "offline")))]
      (is (true? (:allowed? (security/check-url-ssrf-resolved "https://example.com/" {:resolve-fn boom}))))
      (is (false? (:allowed? (security/check-url-ssrf-resolved "https://example.com/"
                                                               {:resolve-fn boom
                                                                :fail-closed-on-dns-error? true})))))))

(deftest a2a-tool-blocks-dns-rebinding-but-preserves-explicit-localhost-bridge
  (testing "a2a_task blocks hostname that resolves to metadata or loopback IP"
    (with-redefs [security/resolve-host-ips (fn [_] ["93.184.216.34" "169.254.169.254"])
                  a2a-client/run-task (fn [_] (throw (ex-info "must not reach network" {})))]
      (let [res (a2a-tool/a2a-task {:url "https://169.254.169.254.nip.io/a2a" :text "ping"})]
        (is (= :error (:status res)))
        (is (true? (:ssrf/blocked? res))))))

  (testing "Benign neighbor: explicit http://127.0.0.1 local OpenCrabs bridge still works"
    (with-redefs [a2a-tool/stored-token (fn [] "local-tok")
                  a2a-client/run-task (fn [_] {:ok? true :state "completed" :text "pong" :task-id "t1"})]
      (let [res (a2a-tool/a2a-task {:url "http://127.0.0.1:8787" :text "ping"})]
        (is (= :ok (:status res)))))))

(deftest browser-tool-blocks-split-record-ssrf
  (testing "browser_read refuses URL whose second DNS record is link-local metadata"
    (with-redefs [security/resolve-host-ips (fn [_] ["93.184.216.34" "169.254.169.254"])]
      (let [res (browser-tool/read-page {:url "https://dual.example.com/page"})]
        (is (= :error (:status res)))
        (is (false? (:executed? res)))))))

;; ---------------------------------------------------------------------------
;; 2. Dangling-symlink workspace jail confinement (policy/check-workspace-jail)
;; ---------------------------------------------------------------------------

(deftest workspace-jail-blocks-dangling-and-intermediate-symlink-escapes
  (let [root (fs/create-temp-dir {:prefix "v1104-jail-"})
        ws (fs/path root "workspace")
        outside (fs/path root "outside")]
    (try
      (fs/create-dirs ws)
      (fs/create-dirs outside)
      ;; Leaf dangling symlink escaping outside workspace
      (let [dangling-leaf (fs/path ws "escape.txt")
            outside-future (fs/path outside "pwned.txt")]
        (fs/create-sym-link dangling-leaf outside-future)
        (let [chk (policy/check-workspace-jail (str ws) (str dangling-leaf))]
          (is (false? (:confined? chk))
              "Dangling leaf symlink pointing outside workspace MUST NOT be confined")))

      ;; Intermediate dangling directory symlink escaping outside workspace
      (let [dangling-dir (fs/path ws "dir-escape")
            outside-dir (fs/path outside "new-dir")]
        (fs/create-sym-link dangling-dir outside-dir)
        (let [chk (policy/check-workspace-jail (str ws) (str (fs/path dangling-dir "secret.txt")))]
          (is (false? (:confined? chk))
              "Intermediate dangling dir symlink pointing outside workspace MUST NOT be confined")))

      ;; Symlink loop must fail closed without hanging or overflowing
      (let [loop-a (fs/path ws "loop-a")
            loop-b (fs/path ws "loop-b")]
        (fs/create-sym-link loop-a loop-b)
        (fs/create-sym-link loop-b loop-a)
        (let [chk (policy/check-workspace-jail (str ws) (str loop-a))]
          (is (false? (:confined? chk))
              "Symlink cycle MUST fail closed")))

      ;; Benign neighbors: in-workspace dangling symlink and normal nonexistent nested path
      (let [in-ws-link (fs/path ws "good-link.txt")]
        (fs/create-sym-link in-ws-link (fs/path "sub" "future.txt"))
        (is (true? (:confined? (policy/check-workspace-jail (str ws) (str in-ws-link)))))
        (is (true? (:confined? (policy/check-workspace-jail (str ws) "a/b/new.clj")))))
      (finally
        (fs/delete-tree root)))))

;; ---------------------------------------------------------------------------
;; 3. Lexer-backed reversibility classification (shell_lexer + approval)
;; ---------------------------------------------------------------------------

(deftest classify-reversibility-catches-flag-bypasses-and-eliminates-quoted-fps
  (testing "Bypasses closed: flag-interleaved git/terraform, wrappers, and unclosed syntax"
    (is (= :irreversible (approval/classify-reversibility "shell" {:cmd "git -C /repo push origin main"})))
    (is (= :irreversible (approval/classify-reversibility "shell" {:cmd "git --git-dir=/repo/.git push"})))
    (is (= :irreversible (approval/classify-reversibility "shell" {:cmd "terraform -chdir=infra apply -auto-approve"})))
    (is (= :irreversible (approval/classify-reversibility "shell" {:cmd "env rm -rf /tmp/foo"})))
    (is (= :irreversible (approval/classify-reversibility "shell" {:cmd "kubectl --context=prod delete pod web"})))
    (is (= :irreversible (approval/classify-reversibility "shell" {:cmd "gh release create v1.0.0"})))
    (is (= :irreversible (approval/classify-reversibility "shell" {:cmd "rm \"unclosed"})))
    (is (true? (shell-lexer/irreversible-command? "git -C /repo push origin main"))))

  (testing "Benign neighbors: quoted strings, commit messages, grep patterns, and --dry-run are NOT irreversible"
    (is (= :costly-reversible (approval/classify-reversibility "shell" {:cmd "echo \"rm -rf /tmp/foo\""})))
    (is (= :costly-reversible (approval/classify-reversibility "shell" {:cmd "git commit -m \"fix deploy script\""})))
    (is (= :costly-reversible (approval/classify-reversibility "shell" {:cmd "rg \"drop table\" src/"})))
    (is (= :costly-reversible (approval/classify-reversibility "shell" {:cmd "git push --dry-run origin main"})))
    (is (= :costly-reversible (approval/classify-reversibility "shell" {:cmd "git push -n origin main"})))
    (is (= :costly-reversible (approval/classify-reversibility "shell" {:cmd "git status && rg foo src/"})))
    (is (false? (shell-lexer/irreversible-command? "echo \"rm -rf /tmp/foo\"")))))
