(ns bb-agent.v185-repo-map-and-security-fastpaths-test
  "v1.85.0 (ADR 0101) Red/Green TDD tests:
   1. security/sanitize-untrusted-text skips redundant re-seq on clean text while
      preserving 100% stripping parity for leading BOM and mid-text zero-width/Bidi/Tag chars.
   2. security/extract-urls skips regex scanning on URL-free text while preserving
      full extraction + trailing-punctuation normalization when URLs exist.
   3. repo-map/build-index prunes ignored subtrees (.git, node_modules, build)
      without descending into them and computes O(E) PageRank hub rankings accurately."
  (:require [babashka.fs :as fs]
            [bb-agent.repo-map :as rm]
            [bb-agent.security :as sec]
            [clojure.test :refer [deftest is testing]]))

(defn- tmp-dir [prefix]
  (str (fs/create-temp-dir {:prefix (str "theseus-v185-" prefix "-")})))

(deftest security-sanitize-and-extract-urls-fastpaths-preserve-parity
  (testing "clean text skips redundant re-seq and returns identical string reference"
    (let [clean "Normal ASCII and UTF-8 text — no invisible smuggling or URLs here."]
      (with-redefs [re-seq (fn [& _] (throw (ex-info "must not call re-seq on clean fast-path" {})))]
        (let [res (sec/sanitize-untrusted-text clean)
              urls (sec/extract-urls clean)]
          (is (false? (:suspicious? res)))
          (is (= 0 (:stripped-count res)))
          (is (identical? clean (:text res)))
          (is (= [] urls))))))
  (testing "leading BOM, mid-text zero-width/Tag chars, and real URLs retain 100% parity"
    (let [bom-res (sec/sanitize-untrusted-text "\uFEFFhello world")
          zw-res (sec/sanitize-untrusted-text "hi\u200Bthere\u202E!" {:wrap? true :tool "mcp"})
          urls (sec/extract-urls "See https://example.com/a, and http://localhost:8080/b.")]
      (is (false? (:suspicious? bom-res)))
      (is (= 1 (:stripped-count bom-res)))
      (is (= "hello world" (:text bom-res)))
      (is (true? (:suspicious? zw-res)))
      (is (= 2 (:stripped-count zw-res)))
      (is (= "<untrusted_tool_output tool=\"mcp\">\nhithere!\n</untrusted_tool_output>" (:text zw-res)))
      (is (= ["https://example.com/a" "http://localhost:8080/b"] urls)))))

(deftest repo-map-prunes-ignored-subtrees-and-ranks-hub-via-o-e-pagerank
  (testing "build-index ignores .git/node_modules/build subtrees and ranks hub highest"
    (let [root (tmp-dir "rm")]
      (try
        (fs/create-dirs (fs/path root "src"))
        (fs/create-dirs (fs/path root ".git" "objects" "aa"))
        (fs/create-dirs (fs/path root "node_modules" "pkg"))
        (fs/create-dirs (fs/path root "build"))
        ;; Hub module + 6 callers
        (spit (str (fs/path root "src" "hub.clj")) "(ns app.hub)\n(defn core-fn [x] x)\n")
        (doseq [i (range 6)]
          (spit (str (fs/path root "src" (str "caller_" i ".clj")))
                (str "(ns app.caller-" i " (:require [app.hub :as h]))\n(defn f" i " [] (h/core-fn 1))\n")))
        (spit (str (fs/path root "src" "leaf.clj")) "(ns app.leaf)\n(defn lonely [] 42)\n")
        ;; Files inside ignored subtrees must never appear
        (spit (str (fs/path root ".git" "objects" "aa" "x.clj")) "(ns hidden.git)\n")
        (spit (str (fs/path root "node_modules" "pkg" "index.js")) "export function bad() {}\n")
        (spit (str (fs/path root "build" "gen.clj")) "(ns hidden.build)\n")
        (let [idx (rm/build-index root {:use-cache? false})
              paths (set (map :path (:files idx)))
              by-path (into {} (map (juxt :path identity) (:files idx)))
              hub-rank (:rank (get by-path "src/hub.clj"))
              leaf-rank (:rank (get by-path "src/leaf.clj"))]
          (is (= 8 (count (:files idx))))
          (is (not (contains? paths ".git/objects/aa/x.clj")))
          (is (not (contains? paths "node_modules/pkg/index.js")))
          (is (not (contains? paths "build/gen.clj")))
          (is (= 6 (:in-degree (get by-path "src/hub.clj"))))
          (is (> hub-rank leaf-rank) "hub required by 6 callers must outrank leaf"))
        (finally
          (fs/delete-tree root))))))
