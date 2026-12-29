(ns bb-agent.blood-unison-test
  (:require [bb-agent.test-support :refer [live]]
            [babashka.fs :as fs]
            [bb-agent.blood-unison :as bu]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- fake-bin
  "Create an executable /bin/sh stub so arg construction is testable without
  the real bloodunison binary."
  [body]
  (let [f (fs/create-temp-file {:prefix "fake-bloodunison" :suffix ".sh"})]
    (spit (str f) (str "#!/bin/sh\n" body "\n"))
    (fs/set-posix-file-permissions f "rwxr-xr-x")
    (str f)))

(def missing-bin "/nonexistent/bloodunison-not-here")

(deftest resolve-bin-test
  (testing "explicit :bin wins"
    (is (= "/custom/bloodunison" (bu/resolve-bin {:bin "/custom/bloodunison"}))))
  (testing "$BLOODUNISON_BIN used when :bin absent or blank"
    (is (= "/env/bloodunison"
           (bu/resolve-bin {:env {"BLOODUNISON_BIN" "/env/bloodunison"}})))
    (is (= "/env/bloodunison"
           (bu/resolve-bin {:bin "  " :env {"BLOODUNISON_BIN" "/env/bloodunison"}}))))
  (testing "falls back to the default install path"
    (is (= bu/default-bin (bu/resolve-bin {:env {}}))))
  (testing ":bin beats the env var"
    (is (= "/opt/x" (bu/resolve-bin {:bin "/opt/x"
                                      :env {"BLOODUNISON_BIN" "/env/bloodunison"}})))))

(deftest available?-test
  (is (false? (bu/available? {:bin missing-bin}))
      "a missing binary is reported as unavailable, not an exception")
  (is (true? (bu/available? {:bin (fake-bin "exit 0")})))
  (is (true? (bu/available? {:bin "/bin/sh" :env {}}))
      "sanity: /bin/sh is executable so this asserts the positive path"))

(deftest run-cmd!-missing-binary-graceful-test
  (let [r (bu/run-cmd! ["version"] {:bin missing-bin})]
    (is (= false (:ok? r)))
    (is (= :binary-missing (:error r)))
    (is (nil? (:exit r)))
    (is (= "" (:out r)))
    (is (= "" (:err r)))
    (is (= missing-bin (:bin r))))
  (testing "every wrapper degrades to :binary-missing, never throws"
    (doseq [r [(bu/version {:bin missing-bin})
               (bu/eval-expr "(+ 1 2)" {:bin missing-bin})
               (bu/type-expr "1" {:bin missing-bin})
               (bu/hash-expr "1" {:bin missing-bin})
               (bu/format-expr "1" {:bin missing-bin})
               (bu/lsp-diag "/tmp/x.blood" {:bin missing-bin})
               (bu/verify "n" "src" {:bin missing-bin})
               (bu/metrics {:bin missing-bin})
               (bu/metrics "builds" 3 {:bin missing-bin})]]
      (is (= false (:ok? r)))
      (is (= :binary-missing (:error r)))
      (is (= missing-bin (:bin r))))))

(deftest arg-construction-test
  (is (= ["version"] (bu/version-args)))
  (is (= ["eval" "(+ 1 2)"] (bu/eval-args "(+ 1 2)")))
  (is (= ["type" "(+ 1 2)"] (bu/type-args "(+ 1 2)")))
  (is (= ["hash" "(+ 1 2)"] (bu/hash-args "(+ 1 2)")))
  (is (= ["format" "(+   1 2)"] (bu/format-args "(+   1 2)")))
  (is (= ["lsp-diag" "/tmp/a.blood"] (bu/lsp-diag-args "/tmp/a.blood")))
  (is (= ["verify" "add" "pub fn add() -> u64 { 1 }"]
         (bu/verify-args "add" "pub fn add() -> u64 { 1 }")))
  (is (= ["metrics"] (bu/metrics-args)))
  (is (= ["metrics" "builds" "3"] (bu/metrics-args "builds" 3))))

(deftest run-cmd!-wire-test
  (testing "args reach the binary and stdout/exit are parsed"
    (let [bin (fake-bin "echo \"$@\"")
          r (bu/eval-expr "(+ 1 2)" {:bin bin})]
      (is (= true (:ok? r)))
      (is (= 0 (:exit r)))
      (is (= "eval (+ 1 2)" (str/trim (:out r))))
      (is (= "" (:err r)))
      (is (= bin (:bin r)))))
  (testing "non-zero exit is reported, not swallowed"
    (let [r (bu/version {:bin (fake-bin "echo boom >&2; exit 3")})]
      (is (= false (:ok? r)))
      (is (= 3 (:exit r)))
      (is (= "boom" (str/trim (:err r))))))
  (testing "a hung binary is bounded by :timeout"
    (let [r (bu/version {:bin (fake-bin "sleep 5") :timeout 300})]
      (is (= false (:ok? r)))
      (is (= :timeout (:error r))))))

(defn- blood-source-file []
  (let [f (fs/create-temp-file {:prefix "bu-smoke" :suffix ".blood"})]
    (spit (str f) "pub fn add(a: u64, b: u64) -> u64 { a + b }\n")
    (str f)))

(deftest ^{:live? true} live-smoke-test
  (live (bu/available?)
    (testing "version prints a bloodunison banner"
      (let [r (bu/version)]
        (is (true? (:ok? r)))
        (is (str/starts-with? (bu/out-trim r) "bloodunison"))))
    (testing "eval / type / hash on a literal"
      (is (= "3" (bu/out-trim (bu/eval-expr "(+ 1 2)"))))
      (is (= "Int" (bu/out-trim (bu/type-expr "(+ 1 2)"))))
      (is (re-matches #"[0-9a-f]{64}" (bu/out-trim (bu/hash-expr "(+ 1 2)")))))
    (testing "lsp-diag / verify / metrics / format return receipts"
      (doseq [r [(bu/lsp-diag (blood-source-file))
                 (bu/verify "add" "pub fn add(a: u64, b: u64) -> u64 { a + b }")
                 (bu/metrics)
                 (bu/metrics "smoke" 1)
                 (bu/format-expr (blood-source-file))]]
        (is (contains? r :ok?) "receipt shape")
        (is (integer? (:exit r)) "exit is always an int from a real run")
        (is (= bu/default-bin (:bin r)))))
  (when-not (bu/available?)
    (is true "binary absent: live smoke skipped"))))
