(ns bb-agent.v151-search-hygiene-test
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.tool :as tool]
            [bb-agent.tool.common :as common]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- with-temp-workspace [f]
  (let [tmp (fs/create-temp-dir {:prefix "theseus-v151-"})]
    (try
      (with-redefs [config/home (fn [] tmp)]
        (f tmp))
      (finally
        (fs/delete-tree tmp)))))

(deftest search-prunes-build-and-vendor-dirs-by-default-test
  (testing "Root search skips node_modules/target/dist/.venv/.clj-kondo while explicit subdir search still works"
    (with-temp-workspace
      (fn [tmp]
        (let [cfg {:cwd (str tmp) :approval/mode :auto-all :hooks/enabled? false}]
          (doseq [rel ["src/app.clj"
                       "node_modules/pkg/index.js"
                       "target/out.js"
                       "dist/bundle.js"
                       ".venv/lib/mod.py"
                       ".clj-kondo/cache/x.edn"]]
            (let [p (fs/path tmp rel)]
              (fs/create-dirs (fs/parent p))
              (spit (str p) (str "const NEEDLE_TOKEN = \"" rel "\";\n"))))
          (let [root-res (tool/handle-tool-request
                          {:tool/name "search" :tool/args {:path (str tmp) :query "NEEDLE_TOKEN"}}
                          cfg)
                paths (mapv :path (:matches root-res))]
            (is (= :ok (:status root-res)))
            (is (= 1 (count paths)))
            (is (str/ends-with? (str/replace (first paths) "\\" "/") "src/app.clj"))
            (is (nil? (:truncated? root-res))))
          ;; Explicitly targeting dist/ must still search inside dist/
          (let [dist-res (tool/handle-tool-request
                          {:tool/name "search" :tool/args {:path (str (fs/path tmp "dist")) :query "NEEDLE_TOKEN"}}
                          cfg)]
            (is (= :ok (:status dist-res)))
            (is (= 1 (count (:matches dist-res))))
            (is (str/ends-with? (str/replace (:path (first (:matches dist-res))) "\\" "/") "dist/bundle.js"))))))))

(deftest search-clips-minified-giant-lines-around-match-test
  (testing "A 10,000-char minified line is clipped around the matched token and flagged :line/truncated?"
    (with-temp-workspace
      (fn [tmp]
        (let [cfg {:cwd (str tmp) :approval/mode :auto-all :hooks/enabled? false}
              prefix (apply str (repeat 4000 "a"))
              suffix (apply str (repeat 6000 "b"))
              giant-line (str prefix "TARGET_ANCHOR_XYZ" suffix)
              f (str (fs/path tmp "min.js"))]
          (spit f (str giant-line "\n"))
          (let [res (tool/handle-tool-request
                     {:tool/name "search" :tool/args {:path f :query "TARGET_ANCHOR_XYZ"}}
                     cfg)
                m (first (:matches res))]
            (is (= :ok (:status res)))
            (is (= 1 (count (:matches res))))
            (is (true? (:line/truncated? m)))
            (is (<= (count (:line/text m)) 560))
            (is (str/includes? (:line/text m) "TARGET_ANCHOR_XYZ"))
            (is (str/includes? (:line/text m) "truncated"))))))))

(deftest search-signals-truncated-when-match-cap-exceeded-test
  (testing "Exceeding max-search-results emits :truncated? true; staying within cap omits it"
    (with-temp-workspace
      (fn [tmp]
        (let [cfg {:cwd (str tmp) :approval/mode :auto-all :hooks/enabled? false}
              cap common/max-search-results
              big-f (str (fs/path tmp "many.txt"))
              small-f (str (fs/path tmp "few.txt"))]
          (spit big-f (str/join "\n" (map #(str "HIT_ROW_" %) (range (+ cap 15)))))
          (spit small-f "HIT_ROW_1\nHIT_ROW_2\n")
          (let [r-big (tool/handle-tool-request
                       {:tool/name "search" :tool/args {:path big-f :query "HIT_ROW_"}}
                       cfg)
                r-small (tool/handle-tool-request
                         {:tool/name "search" :tool/args {:path small-f :query "HIT_ROW_"}}
                         cfg)]
            (is (= :ok (:status r-big)))
            (is (= cap (count (:matches r-big))))
            (is (true? (:truncated? r-big)))
            (is (= :ok (:status r-small)))
            (is (= 2 (count (:matches r-small))))
            (is (nil? (:truncated? r-small)))))))))
