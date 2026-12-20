(ns bb-agent.v1114-hot-path-caching-test
  "Red/Green TDD suite for v1.114.0 (ADR 0125 — Pillar A hot-path optimization):
   1. knowledge-usage incremental RandomAccessFile byte-offset cache + truncation reset
   2. brain-hints (dir, mtime, size) corpus cache + live invalidation on add/edit/delete"
  (:require [babashka.fs :as fs]
            [bb-agent.brain-hints :as bh]
            [bb-agent.config :as config]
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
