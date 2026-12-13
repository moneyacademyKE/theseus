(ns bb-agent.v1114-hot-path-caching-test
  "Red/Green TDD suite for v1.114.0 (ADR 0125 — Pillar A hot-path optimization):
   1. knowledge-usage incremental RandomAccessFile byte-offset cache + truncation reset
   2. brain-hints (dir, mtime, size) corpus cache + live invalidation on add/edit/delete
   3. goal.health/git-head-present? zero-subprocess parity across unborn, normal, detached, packed-refs, worktree"
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.brain-hints :as bh]
            [bb-agent.config :as config]
            [bb-agent.goal.health :as ghealth]
            [bb-agent.knowledge-usage :as ku]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- with-tmp [prefix f]
  (let [d (str (fs/create-temp-dir {:prefix prefix}))]
    (try (f d)
         (finally (fs/delete-tree (fs/path d))))))

(deftest knowledge-usage-incremental-cache-parity-test
  (testing "incremental cache matches full load-events on initial load, append delta, truncation reset, and home isolation"
    (with-tmp "theseus-ku-a-"
      (fn [home-a]
        (with-tmp "theseus-ku-b-"
          (fn [home-b]
            (ku/clear-cache!)
            (with-redefs [config/home (constantly home-a)]
              (is (= {} (ku/hits)))
              (ku/record! {:page "alpha.md" :action :search-hit :surface :brain-hints})
              (ku/record! {:page "beta.md" :action :read :surface :tool})
              (is (= {"alpha.md" 1 "beta.md" 1} (ku/hits)))
              ;; Warm hit (unchanged file)
              (is (= (ku/aggregate (ku/load-events)) (ku/aggregate)))
              ;; Append delta (size grows) -> must fold only delta and match full parse
              (ku/record! {:page "alpha.md" :action :read :surface :tool})
              (is (= {"alpha.md" 2 "beta.md" 1} (ku/hits)))
              (is (= (ku/aggregate (ku/load-events)) (ku/aggregate)))
              ;; Truncate / rewrite smaller -> must reset cache cleanly
              (spit (str (ku/ledger-path))
                    (str (pr-str {:page "gamma.md" :action :read :surface :tool}) "\n"))
              (is (= {"gamma.md" 1} (ku/hits))))
            ;; Different home must not bleed cached hits
            (with-redefs [config/home (constantly home-b)]
              (is (= {} (ku/hits))))))))))

(deftest brain-hints-corpus-cache-invalidation-test
  (testing "brain-hints corpus cache invalidates cleanly on file add, edit, and delete"
    (with-tmp "theseus-bh-cache-"
      (fn [home]
        (bh/clear-cache!)
        (let [kdir (fs/path home "brain" "knowledge")
              p1 (fs/path kdir "deploy.md")]
          (fs/create-dirs kdir)
          (spit (str p1) "# Deploy\nKeywords: cloudflare wrangler\nInitial body.\n")
          (with-redefs [config/home (constantly home)]
            (let [h1 (bh/hints-for "cloudflare wrangler" {:record? false})]
              (is (string? h1))
              (is (str/includes? h1 "Initial body.")))
            ;; Edit file (sleep 15ms to ensure mtime/size shift)
            (Thread/sleep 15)
            (spit (str p1) "# Deploy\nKeywords: cloudflare wrangler\nUpdated longer body content.\n")
            (let [h2 (bh/hints-for "cloudflare wrangler" {:record? false})]
              (is (string? h2))
              (is (str/includes? h2 "Updated longer body content.")))
            ;; Delete file
            (fs/delete p1)
            (is (nil? (bh/hints-for "cloudflare wrangler" {:record? false})))))))))

(deftest goal-health-zero-subprocess-git-head-parity-test
  (testing "git-head-present? handles missing, unborn, committed, detached, packed-refs, and gitdir worktree"
    (with-tmp "theseus-ghead-"
      (fn [base]
        (let [d-none (str (fs/path base "none"))
              d-unborn (str (fs/path base "unborn"))
              d-commit (str (fs/path base "commit"))
              d-detach (str (fs/path base "detach"))
              d-packed (str (fs/path base "packed"))
              d-wt (str (fs/path base "wt"))
              init-commit! (fn [d]
                             (fs/create-dirs d)
                             (p/shell {:dir d :out :string :err :string} "git" "init" "-q")
                             (p/shell {:dir d :out :string :err :string} "git" "config" "user.email" "t@t")
                             (p/shell {:dir d :out :string :err :string} "git" "config" "user.name" "t")
                             (spit (str d "/a.txt") "hello\n")
                             (p/shell {:dir d :out :string :err :string} "git" "add" "a.txt")
                             (p/shell {:dir d :out :string :err :string} "git" "commit" "-q" "-m" "init"))]
          ;; 1. No .git
          (fs/create-dirs d-none)
          (is (false? (ghealth/git-head-present? d-none)))
          ;; 2. Unborn HEAD
          (fs/create-dirs d-unborn)
          (p/shell {:dir d-unborn :out :string :err :string} "git" "init" "-q")
          (is (false? (ghealth/git-head-present? d-unborn)))
          ;; 3. Normal committed repo
          (init-commit! d-commit)
          (is (true? (ghealth/git-head-present? d-commit)))
          ;; 4. Detached HEAD
          (init-commit! d-detach)
          (let [sha (str/trim (:out (p/shell {:dir d-detach :out :string :err :string}
                                             "git" "rev-parse" "HEAD")))]
            (p/shell {:dir d-detach :out :string :err :string} "git" "checkout" "-q" "--detach" sha)
            (is (true? (ghealth/git-head-present? d-detach))))
          ;; 5. Packed refs (git pack-refs --all removes loose ref)
          (init-commit! d-packed)
          (p/shell {:dir d-packed :out :string :err :string} "git" "pack-refs" "--all" "--prune")
          (is (true? (ghealth/git-head-present? d-packed)))
          ;; 6. .git file pointing to gitdir (worktree shape)
          (fs/create-dirs d-wt)
          (spit (str (fs/path d-wt ".git")) (str "gitdir: " (fs/path d-commit ".git") "\n"))
          (is (true? (ghealth/git-head-present? d-wt))))))))
