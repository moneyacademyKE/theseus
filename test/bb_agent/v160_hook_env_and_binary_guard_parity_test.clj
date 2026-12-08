(ns bb-agent.v160-hook-env-and-binary-guard-parity-test
  (:require [babashka.fs :as fs]
            [bb-agent.hooks :as hooks]
            [bb-agent.platform :as platform]
            [bb-agent.tool.file :as tfile]
            [bb-agent.tool.path :as tpath]
            [bb-agent.tool.process :as tproc]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest hook-subprocess-sanitizes-env-and-injects-noninteractive-guards-test
  (let [tmp (fs/create-temp-dir {:prefix "theseus-v160-hook-"})
        marker (fs/path tmp "hook-env.txt")]
    (try
      (testing "Hook subprocess inherits non-interactive guards (CI=true, GIT_TERMINAL_PROMPT=0) and strips secret env keys"
        (let [h {:id "env-probe"
                 :event :pre-tool-use
                 :tool "shell"
                 :enabled? true
                 :command ["sh" "-c"
                           (str "printf 'CI=%s|GIT=%s|KEY=%s' \"$CI\" \"$GIT_TERMINAL_PROMPT\" \"$OPENAI_API_KEY\" > '"
                                (platform/posix-slashes marker) "'")]}
              res (hooks/run-hooks! [h] {:event :pre-tool-use
                                         :tool "shell"
                                         :cwd (str tmp)
                                         :input {:cmd "echo hi"}})]
          (is (true? (:allowed? res)))
          (let [out (slurp (str marker))]
            (is (str/includes? out "CI=true"))
            (is (str/includes? out "GIT=0"))
            (is (str/ends-with? out "KEY=")))))
      (finally
        (fs/delete-tree tmp)))))

(deftest shared-binary-file-guard-across-read-edit-and-document-read-test
  (let [tmp (fs/create-temp-dir {:prefix "theseus-v160-bin-"})
        bin-file (fs/path tmp "blob.bin")
        txt-file (fs/path tmp "hello.txt")
        read-fn (get tfile/handlers "read_file")
        edit-fn (get tfile/handlers "edit_file")
        doc-fn (get tproc/handlers "document_read")]
    (try
      (fs/write-bytes bin-file (byte-array [0x89 0x50 0x4E 0x47 0x0D 0x0A 0x1A 0x0A 0x00 0x00 0x00 0x0D]))
      (spit (str txt-file) "hello world\n")
      (testing "bb-agent.tool.path/binary-file? classifies binary vs text accurately"
        (is (true? (tpath/binary-file? bin-file)))
        (is (false? (tpath/binary-file? txt-file))))
      (testing "read_file refuses binary with :binary? true and does not misdirect to document_read"
        (let [r (read-fn {:path (str bin-file)})]
          (is (= :error (:status r)))
          (is (true? (:binary? r)))
          (is (not (str/includes? (str (:error/message r)) "document_read")))))
      (testing "edit_file refuses binary file before slurp with :binary? true"
        (let [r (edit-fn {:path (str bin-file) :old_text "PNG" :new_text "JPG"})]
          (is (= :error (:status r)))
          (is (true? (:binary? r)))
          (is (false? (:executed? r)))))
      (testing "document_read refuses binary file before slurp with :binary? true"
        (let [r (doc-fn {:path (str bin-file)})]
          (is (= :error (:status r)))
          (is (true? (:binary? r)))
          (is (false? (:executed? r)))))
      (testing "document_read still reads normal text files cleanly"
        (let [r (doc-fn {:path (str txt-file)})]
          (is (= :ok (:status r)))
          (is (= "hello world\n" (get-in r [:document :text])))))
      (finally
        (fs/delete-tree tmp)))))
