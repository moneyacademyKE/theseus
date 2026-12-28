(ns bb-agent.hybrid-batch-test
  (:require [babashka.fs :as fs]
            [bb-agent.cli-agent :as cli-agent]
            [bb-agent.compression-budget :as cb]
            [bb-agent.core :as core]
            [bb-agent.prefetch :as prefetch]
            [bb-agent.provider :as provider]
            [bb-agent.skill :as skill]
            [bb-agent.tool :as tool]
            [bb-agent.turn-integrity :as ti]
            [bb-agent.workflow-helpers :as wf-helpers]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(deftest cwd-resolves-batch-paths-and-multifile-edit-verify-test
  (let [dir (str (fs/create-temp-dir {:prefix "theseus-hb-"}))]
    (try
      (fs/create-dirs (fs/path dir "src"))
      (spit (str (fs/path dir "src" "a.txt")) "hello world\n")
      (spit (str (fs/path dir "src" "b.txt")) "foo bar\n")
      (let [cfg {:cwd dir :approval/mode :auto-all :repl/enforce false}
            ;; 1. Batch read_file resolves relative :paths against :cwd
            r1 (tool/handle-tool-request
                {:tool/name "read_file"
                 :tool/args {:paths ["src/a.txt" {:path "src/b.txt"}]}}
                cfg)
            ;; 2. Multi-file edit_file edits existing + creates new file + runs :verify_cmd in :cwd
            r2 (tool/handle-tool-request
                {:tool/name "edit_file"
                 :tool/args {:files [{:path "src/a.txt" :old_text "hello" :new_text "HI"}
                                     {:path "src/b.txt" :old_text "foo" :new_text "FOO"}
                                     {:path "src/new_mod.txt" :content "fresh module\n"}]
                             :verify_cmd "grep -q HI src/a.txt && grep -q FOO src/b.txt && grep -q fresh src/new_mod.txt"}}
                cfg)]
        (is (= :ok (:status r1)))
        (is (= 2 (:count r1)))
        (is (= :ok (:status r2)))
        (is (true? (:batch? r2)))
        (is (= 3 (:count r2)))
        (is (true? (get-in r2 [:verify :ok?])) "verify_cmd must execute in workspace root :cwd")
        (is (= "HI world\n" (slurp (str (fs/path dir "src" "a.txt")))))
        (is (= "FOO bar\n" (slurp (str (fs/path dir "src" "b.txt")))))
        (is (= "fresh module\n" (slurp (str (fs/path dir "src" "new_mod.txt"))))))
      (finally
        (fs/delete-tree dir)))))

(deftest prefetch-resolves-dirs-namespaces-and-test-siblings-test
  (let [dir (str (fs/create-temp-dir {:prefix "theseus-pf-"}))]
    (try
      (fs/create-dirs (fs/path dir "src" "shop"))
      (fs/create-dirs (fs/path dir "test" "shop"))
      (spit (str (fs/path dir "src" "shop" "money.clj")) "(ns shop.money)\n(def a 1)\n")
      (spit (str (fs/path dir "src" "shop" "order.clj")) "(ns shop.order)\n(def b 2)\n")
      (spit (str (fs/path dir "test" "shop" "order_test.clj")) "(ns shop.order-test)\n")
      (let [p-dir (prefetch/extract-prompt-paths "Audit all files in src/shop/" dir)
            p-ns (prefetch/extract-prompt-paths "Rename shop.money/format-money" dir)
            blk (prefetch/prefetch-block "Audit all files in src/shop/" dir)]
        (is (some #(= "src/shop/money.clj" %) p-dir))
        (is (some #(= "src/shop/order.clj" %) p-dir))
        (is (some #(= "test/shop/order_test.clj" %) p-dir))
        (is (some #(= "src/shop/money.clj" %) p-ns))
        (is (str/includes? blk "COMPLETE ground truth"))
        (is (str/includes? blk "Workspace files")))
      (finally
        (fs/delete-tree dir)))))

(deftest prefetch-large-repo-transitive-deps-markers-and-test-hint-test
  (let [dir (str (fs/create-temp-dir {:prefix "theseus-mega-pf-"}))]
    (try
      (spit (str (fs/path dir "bb.edn")) "{:paths [\"src\" \"test\"]}")
      (fs/create-dirs (fs/path dir "src" "mega" "util"))
      (fs/create-dirs (fs/path dir "src" "mega" "api"))
      (fs/create-dirs (fs/path dir "src" "mega" "auth"))
      (fs/create-dirs (fs/path dir "src" "mega" "decoy"))
      (fs/create-dirs (fs/path dir "test" "mega"))
      ;; >12 decoy files so small-repo prefetch does NOT fire
      (dotimes [i 15]
        (spit (str (fs/path dir "src" "mega" "decoy" (str "d_" i ".clj")))
              (str "(ns mega.decoy.d-" i ")\n(def x " i ")\n")))
      (spit (str (fs/path dir "src" "mega" "util" "leaf.clj")) "(ns mega.util.leaf)\n(defn f [x] x)\n")
      (spit (str (fs/path dir "src" "mega" "api" "entry.clj"))
            "(ns mega.api.entry (:require [mega.util.leaf :as leaf]))\n(defn g [x] (leaf/f x))\n")
      (spit (str (fs/path dir "src" "mega" "auth" "tok.clj"))
            "(ns mega.auth.tok)\n;; SEC-TODO: raise len\n(def n 8)\n")
      (spit (str (fs/path dir "test" "mega" "entry_test.clj"))
            "(ns mega.entry-test (:require [mega.api.entry :as e]))\n")
      (let [dep-paths (prefetch/extract-prompt-paths "Fix test/mega/entry_test.clj" dir)
            blk-m (prefetch/prefetch-block "Find all SEC-TODO comments in src/" dir)]
        (is (some #(= "src/mega/api/entry.clj" %) dep-paths))
        (is (some #(= "src/mega/util/leaf.clj" %) dep-paths))
        (is (not-any? #(str/includes? % "decoy") dep-paths) "must skip decoy files in large repos")
        (is (str/includes? blk-m "Exhaustive marker scan"))
        (is (str/includes? blk-m "src/mega/auth/tok.clj")))
      (finally
        (fs/delete-tree dir)))))

(deftest hybrid-prompt-injects-cwd-and-minimal-call-rules-test
  (let [p (wf-helpers/codemode-prompt-block {:tools/mode :hybrid :cwd "/tmp/my-repo"})]
    (is (str/includes? p "HYBRID MINIMAL-CALL MODE"))
    (is (str/includes? p "/tmp/my-repo"))
    (is (str/includes? p "verify_cmd"))
    (is (str/includes? p ":files"))
    (is (str/includes? p "bb blood:scan"))
    (is (str/includes? p "bb blood:brain"))
    (is (str/includes? p "bb blood:graph"))))

(deftest prefetch-loads-external-cwd-agents-md-and-stream-timeout-decouples-test
  (let [dir (str (fs/create-temp-dir {:prefix "theseus-agents-pf-"}))]
    (try
      (spit (str (fs/path dir "AGENTS.md")) "# Project Rules\nUse strict types.\n")
      (spit (str (fs/path dir "main.clj")) "(ns main)\n")
      (let [blk (prefetch/prefetch-block "Inspect main.clj" dir)]
        (is (str/includes? blk "### Project AGENTS.md"))
        (is (str/includes? blk "Use strict types.")))
      (finally
        (fs/delete-tree dir))))
  (is (= 360000 (provider/stream-request-timeout-ms {:timeout-ms 120000 :reasoning-effort "high"})))
  (is (= 180000 (provider/stream-request-timeout-ms {:timeout-ms 120000})))
  (is (= 500 (provider/stream-request-timeout-ms {:timeout-ms 500})))
  (is (= 240000 (provider/stream-request-timeout-ms {:timeout-ms 120000 :stream-total-timeout-ms 240000}))))

(deftest turn0-skill-activation-flat-repo-and-cli-flag-guard-test
  (let [skills [{:name "blood" :description "Blood lang" :body "Use blood test"}
                {:name "gleamunison" :description "GU" :body "Use gleam test"}
                {:name "unrelated" :description "Other" :body "Other"}]]
    (is (= ["blood"] (mapv :name (skill/match-skills-for-context skills "Fix ast.blood" ["ast.blood"]))))
    (is (= ["gleamunison"] (mapv :name (skill/match-skills-for-context skills "Check gleamunison parser" [])))))
  (let [dir (str (fs/create-temp-dir {:prefix "theseus-flat-pf-"}))]
    (try
      (spit (str (fs/path dir "a.erl")) "-module(a).\n")
      (spit (str (fs/path dir "b.erl")) "-module(b).\n")
      (let [blk (prefetch/prefetch-block "Update a.erl" dir)]
        (is (str/includes? blk "### a.erl"))
        (is (str/includes? blk "### b.erl") "flat small repo prefetches sibling files"))
      (finally
        (fs/delete-tree dir))))
  (let [usage-err (atom nil)
        usage! (fn [msg code] (reset! usage-err {:msg msg :code code}))]
    (cli-agent/run-prompt! ["--bogus-flag" "hello"] (constantly {}) usage!)
    (is (= 2 (:code @usage-err)))
    (is (str/includes? (:msg @usage-err) "Unknown flag: --bogus-flag")))
  (is (some? (core/recon-paralysis-nudge 3 "Fix ast.blood and add tests" [{:tool/name "shell"}])))
  (is (nil? (core/recon-paralysis-nudge 3 "Fix ast.blood and add tests" [{:tool/name "edit_file"}])))
  (is (nil? (core/recon-paralysis-nudge 3 "Explain how ast.blood works" [{:tool/name "read_file"}])))
  ;; v2.77.0: Turn-0 full-file prefetch seeds read-before-overwrite so write_file succeeds without redundant read_file
  (let [dir (str (fs/create-temp-dir {:prefix "theseus-pf-seed-"}))
        sid (str "test-pf-seed-" (System/currentTimeMillis))]
    (try
      (spit (str (fs/path dir "note.txt")) "v1\n")
      (let [blk (prefetch/prefetch-block "Update note.txt" dir sid)
            w (tool/handle-tool-request
               {:tool/name "write_file"
                :tool/args {:path "note.txt" :content "v2\n"}}
               {:cwd dir :session/id sid :approval/mode :auto-all :repl/enforce false})
            e (tool/handle-tool-request
               {:tool/name "edit_file"
                :tool/args {:files [{:path "note.txt" :text "v3\n"}]}}
               {:cwd dir :session/id sid :approval/mode :auto-all :repl/enforce false})]
        (is (str/includes? blk "### note.txt (1/1 lines)"))
        (is (= :ok (:status w)) "write_file must allow overwriting Turn-0 full-prefetched file")
        (is (= :ok (:status e)) "edit_file :files must accept :text alias for :content")
        (is (= "v3\n" (slurp (str (fs/path dir "note.txt")))))
        ;; v2.79.0: top-level edit_file with :content creates a brand-new file cleanly
        (let [c (tool/handle-tool-request
                 {:tool/name "edit_file"
                  :tool/args {:path "brand_new.txt" :content "fresh\n"}}
                 {:cwd dir :session/id sid :approval/mode :auto-all :repl/enforce false})]
          (is (= :ok (:status c)))
          (is (= "fresh\n" (slurp (str (fs/path dir "brand_new.txt")))))))
      (finally
        (fs/delete-tree dir))))
  (is (str/includes? (core/recon-paralysis-nudge 10 "Port formatter.gleam" [{:tool/name "shell"}])
                     "HARD STOP on recon"))
  ;; v2.80.0: shell recon does not satisfy file-edit guard; promised-write narration is caught
  (is (ti/narration-without-mutation?
       "Port namespace.gleam to namespace.blood"
       {:tool/results [{:tool/name "shell" :status :ok :executed? true}]}
       "Converging now — writing `namespace.blood` plus its tests in one call."))
  (is (not (ti/narration-without-mutation?
            "Port namespace.gleam to namespace.blood"
            {:tool/results [{:tool/name "write_file" :status :ok :executed? true}]}
            "I've written namespace.blood.")))
  ;; v2.82.0: OpenCrabs combo model gets 200K context window and 40K bounded output cap (not 32K/6.4K)
  (is (= 200000 (cb/model-context-tokens "combo")))
  (is (= 40000 (cb/bounded-output-tokens "combo" 65536))))
