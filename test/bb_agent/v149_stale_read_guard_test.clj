(ns bb-agent.v149-stale-read-guard-test
  "v1.49.0 (ADR 0065) Red/Green TDD tests:
   1. External modification after read_file blocks write_file fail-closed (:stale-read? true)
   2. Re-reading refreshes the SHA-256 snapshot and unlocks write_file
   3. Identical-byte mtime bump (IDE autosave) does NOT false-trip stale-read guard
   4. Own write_file and edit_file refresh snapshot so read -> edit -> write succeeds"
  (:require [babashka.fs :as fs]
            [bb-agent.tool :as tool]
            [bb-agent.tool.file :as tfile]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest sha256-external-modification-guard-on-write-file
  (let [dir (fs/create-temp-dir {:prefix "theseus-v149-stale-"})
        f (str (fs/path dir "doc.txt"))
        sid (str "sess-v149-" (random-uuid))
        cfg {:session/id sid :cwd (str dir) :approval/mode :auto-all :repl/enforce false}]
    (try
      (spit f "v1\n")

      (testing "read_file followed by external edit blocks write_file with :stale-read? true"
        (is (= :ok (:status (tool/handle-tool-request {:tool/name "read_file" :tool/args {:path "doc.txt"}} cfg))))
        (spit f "v2-from-human\n")
        (is (true? (tfile/externally-modified? sid f)))
        (let [w (tool/handle-tool-request {:tool/name "write_file" :tool/args {:path "doc.txt" :content "stale-agent-write\n"}} cfg)]
          (is (= :error (:status w)))
          (is (false? (:executed? w)))
          (is (true? (:stale-read? w)))
          (is (str/includes? (str/lower-case (:error/message w)) "modified externally"))
          (is (= "v2-from-human\n" (slurp f)) "external human edit must not be clobbered")))

      (testing "re-reading refreshes SHA-256 and unlocks write_file"
        (is (= :ok (:status (tool/handle-tool-request {:tool/name "read_file" :tool/args {:path "doc.txt"}} cfg))))
        (is (false? (tfile/externally-modified? sid f)))
        (let [w (tool/handle-tool-request {:tool/name "write_file" :tool/args {:path "doc.txt" :content "v3-agent\n"}} cfg)]
          (is (= :ok (:status w)))
          (is (= "v3-agent\n" (slurp f)))))

      (testing "IDE autosave mtime touch with identical bytes does not false-trip"
        (fs/set-last-modified-time f (+ (System/currentTimeMillis) 60000))
        (is (false? (tfile/externally-modified? sid f)))
        (let [w (tool/handle-tool-request {:tool/name "write_file" :tool/args {:path "doc.txt" :content "v4-agent\n"}} cfg)]
          (is (= :ok (:status w)))
          (is (= "v4-agent\n" (slurp f)))))

      (testing "own edit_file refreshes snapshot so subsequent write_file succeeds"
        (let [e (tool/handle-tool-request {:tool/name "edit_file"
                                           :tool/args {:path "doc.txt" :old_text "v4-agent" :new_text "v5-edited"}}
                                          cfg)]
          (is (= :ok (:status e)))
          (is (false? (tfile/externally-modified? sid f)))
          (let [w (tool/handle-tool-request {:tool/name "write_file" :tool/args {:path "doc.txt" :content "v6-final\n"}} cfg)]
            (is (= :ok (:status w)))
            (is (= "v6-final\n" (slurp f))))))

      (finally
        (fs/delete-tree dir)))))
