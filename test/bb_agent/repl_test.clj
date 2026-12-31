(ns bb-agent.repl-test
  "Red/Green tests for REPL-driven development enforcement (ADR 0013)."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.doctor :as doctor]
            [bb-agent.repl :as repl]
            [bb-agent.repl-session :as rs]
            [bb-agent.tool :as tool]
            [bb-agent.tool.common :as common]
            [bb-agent.tools :as tools]
            [bencode.core :as bencode]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest clojure-file-detection-and-parse-check
  (testing "clojure-file? recognizes Clojure source extensions only"
    (is (true? (repl/clojure-file? "src/bb_agent/core.clj")))
    (is (true? (repl/clojure-file? "src/app.cljc")))
    (is (true? (repl/clojure-file? "web/app.cljs")))
    (is (true? (repl/clojure-file? "scripts/check.bb")))
    (is (false? (repl/clojure-file? "README.md")))
    (is (false? (repl/clojure-file? "config.edn")))
    (is (false? (repl/clojure-file? "web/js/main.js"))))
  (testing "parse-check-clojure validates balanced syntax including reader macros"
    (is (true? (:ok? (repl/parse-check-clojure "(ns a)\n(defn f [x] #_skip ::kw `(~x))"))))
    (let [bad (repl/parse-check-clojure "(defn broken [x] (+ x 1)")]
      (is (false? (:ok? bad)))
      (is (string? (:error bad))))))

(deftest repl-eval-bb-fallback-and-error-handling
  (let [dir (fs/create-temp-dir {:prefix "theseus-bb-fallback-"})]
    (try
      (let [res (repl/eval-code! {:code "(println \"hi\") (+ 1 2 3)" :cwd (str dir)})]
        (is (true? (:ok? res)))
        (is (= :bb (:mode res)))
        (is (= "6" (:value res)))
        (is (str/includes? (:stdout res) "hi")))
      (let [err (repl/eval-code! {:code "(/ 1 0)" :cwd (str dir)})]
        (is (false? (:ok? err)))
        (is (string? (:error err))))
      (finally
        (fs/delete-tree dir)))))

(deftest repl-eval-prefers-live-nrepl-port-over-bencode
  (let [dir (fs/create-temp-dir {:prefix "theseus-nrepl-"})
        ss (java.net.ServerSocket. 0 1 (java.net.InetAddress/getByName "127.0.0.1"))
        port (.getLocalPort ss)
        server-fut (future
                     (try
                       (with-open [sock (.accept ss)
                                   in (java.io.PushbackInputStream. (.getInputStream sock))
                                   out (.getOutputStream sock)]
                         (let [_req (bencode/read-bencode in)]
                           (bencode/write-bencode out {"out" "from-nrepl\n"})
                           (bencode/write-bencode out {"value" "42" "ns" "user"})
                           (bencode/write-bencode out {"status" ["done"]})
                           (.flush out)))
                       (catch java.net.SocketException e
                         (when-not (.isClosed ss) (throw e)))))]
    (try
      (spit (str (fs/path dir ".nrepl-port")) (str port))
      (let [res (repl/eval-code! {:code "(+ 40 2)" :cwd (str dir)})]
        (is (true? (:ok? res)))
        (is (= :nrepl (:mode res)))
        (is (= "42" (:value res)))
        (is (str/includes? (str (:stdout res)) "from-nrepl")))
      (finally
        (.close ss)
        @server-fut
        (fs/delete-tree dir)))))

(deftest repl-gate-enforces-eval-before-clojure-edit-and-parse-check-before-write
  (let [dir (fs/create-temp-dir {:prefix "theseus-repl-gate-"})
        clj-file (str (fs/path dir "demo.clj"))
        md-file (str (fs/path dir "notes.md"))
        evals (atom 0)
        cfg {:approval/mode :auto-all
             :cwd (str dir)
             :repl/enforce true
             :repl/evals evals}]
    (try
      (testing "repl_eval is advertised in tools/definitions and approval-gated (not safe-auto)"
        (is (some #(= "repl_eval" (get-in % [:function :name])) tools/definitions))
        (is (some #(= "repl_eval" (get-in % [:function :name])) (tools/active-definitions nil)))
        (is (not (contains? common/safe-auto-tools "repl_eval"))))

      (testing "non-Clojure edits are not blocked by :repl-gate"
        (let [r (tool/handle-tool-request
                 {:tool/name "write_file"
                  :tool/args {:path md-file :content "# hello"}}
                 cfg)]
          (is (= :ok (:status r)))))

      (testing "Clojure edit BEFORE any repl_eval is denied by :repl-gate"
        (let [r (tool/handle-tool-request
                 {:tool/name "write_file"
                  :tool/args {:path clj-file :content "(ns demo)\n(def x 1)\n"}}
                 cfg)]
          (is (= :denied (:status r)))
          (is (= :repl-gate (:denial/source r)))
          (is (not (fs/exists? clj-file)))))

      (testing "after one successful repl_eval, valid Clojure write succeeds"
        (let [ev (tool/handle-tool-request
                  {:tool/name "repl_eval"
                   :tool/args {:code "(+ 1 1)"}}
                  cfg)]
          (is (= :ok (:status ev)))
          (is (= 1 @evals)))
        (let [w (tool/handle-tool-request
                 {:tool/name "write_file"
                  :tool/args {:path clj-file :content "(ns demo)\n(def x 1)\n"}}
                 cfg)]
          (is (= :ok (:status w)))
          (is (fs/exists? clj-file))))

      (testing "parse-before-land refuses unbalanced Clojure on both write_file and edit_file"
        (let [bad-w (tool/handle-tool-request
                     {:tool/name "write_file"
                      :tool/args {:path clj-file :content "(ns demo)\n(defn broken [x]"}}
                     cfg)
              bad-e (tool/handle-tool-request
                     {:tool/name "edit_file"
                      :tool/args {:path clj-file :old_text "(def x 1)" :new_text "(def x 1"}}
                     cfg)]
          (is (= :error (:status bad-w)))
          (is (= :error (:status bad-e)))
          (is (= "(ns demo)\n(def x 1)\n" (slurp clj-file))
              "broken Clojure must never overwrite the valid file on disk")))

      (testing "opt-out :repl/enforce false disables :repl-gate"
        (let [r (tool/handle-tool-request
                 {:tool/name "write_file"
                  :tool/args {:path (str (fs/path dir "optout.clj"))
                              :content "(ns optout)\n"}}
                 {:approval/mode :auto-all :repl/enforce false :repl/evals (atom 0)})]
          (is (= :ok (:status r)))))
      (finally
        (fs/delete-tree dir)))))

(deftest doctor-recognizes-repl-enforce-config-key
  (let [home (fs/create-temp-dir {:prefix "theseus-repl-doc-"})]
    (try
      (spit (str (fs/path home "config.edn"))
            (pr-str {:provider :fake :model "fake-deterministic" :repl/enforce true}))
      (with-redefs [config/home (constantly (str home))]
        (let [chk (first (filter #(= :config-keys (:check %)) (doctor/run-checks)))]
          (is (= :ok (:status chk)))))
      (finally
        (fs/delete-tree home)))))

;; ---------------------------------------------------------------------------
;; Nested-require hoisting (session audit round 2, 2026-12-08)
;;
;; After the top-level split landed, repl_eval still failed on the shape the
;; model writes naturally: a require inside a `let`. SCI analyses the whole
;; body before evaluating any of it, so the alias is unresolvable. The fix
;; hoists require/use/import from ANY depth to top level.
;; ---------------------------------------------------------------------------

(deftest nested-require-is-hoisted-so-the-alias-resolves-test
  (let [r (repl/eval-code! {:code "(let [x 1] (require '[clojure.string :as s]) (s/upper-case \"a\"))"
                            :cwd (str (fs/cwd))
                            :timeout-ms 20000})]
    (is (true? (:ok? r)) (str "nested require must not fail analysis: " (:error r)))
    (is (= "\"A\"" (str (:value r))))))

;; ---------------------------------------------------------------------------
;; Blank error messages (msg 3150, 2026-12-31)
;;
;; The nREPL bencode loop treated a present-but-empty ex field as a message
;; ((or ex-s err) where ex-s was ""), so repl_eval returned :ok? false with
;; :error "" and the model got an error result with no words in it. These two
;; tests pin the seam (repl_session) and the choke point (common/error-result).
;; ---------------------------------------------------------------------------

(deftest blank-nrepl-ex-field-cannot-produce-a-blank-error-message-test
  (let [dir (fs/create-temp-dir {:prefix "theseus-nrepl-blank-ex-"})
        ss (java.net.ServerSocket. 0 1 (java.net.InetAddress/getByName "127.0.0.1"))
        port (.getLocalPort ss)
        server-fut (future
                     (try
                       (with-open [sock (.accept ss)
                                   in (java.io.PushbackInputStream. (.getInputStream sock))
                                   out (.getOutputStream sock)]
                         (let [_req (bencode/read-bencode in)]
                           (bencode/write-bencode out {"ex" ""})
                           (bencode/write-bencode out {"status" ["done" "error"]})
                           (.flush out)))
                       (catch java.net.SocketException e
                         (when-not (.isClosed ss) (throw e)))))]
    (try
      (spit (str (fs/path dir ".nrepl-port")) (str port))
      (let [res (repl/eval-code! {:code "(+ 1 1)" :cwd (str dir)})]
        (is (false? (:ok? res)))
        (is (not (str/blank? (str (:error res))))
            (str "blank :error reached the model: " (pr-str res))))
      (finally
        (.close ss)
        @server-fut
        (fs/delete-tree dir)))))

(deftest error-result-never-emits-a-blank-error-message-test
  (doseq [m [nil "" "   " "\n"]]
    (let [r (common/error-result "repl_eval" m {:detail 1})]
      (is (= :error (:status r)))
      (is (not (str/blank? (str (:error/message r))))
          (str "blank error/message for input " (pr-str m))))))

(deftest require-in-a-do-block-is-hoisted-test
  (let [r (repl/eval-code! {:code "(do (require '[clojure.set :as st]) (st/union #{1} #{2}))"
                            :cwd (str (fs/cwd))
                            :timeout-ms 20000})]
    (is (true? (:ok? r)) (str "require inside do must resolve: " (:error r)))
    (is (= "#{1 2}" (str (:value r))))))

(deftest quoted-require-data-is-not-executed-test
  (let [r (repl/eval-code! {:code "(quote (require '[clojure.string :as s]))"
                            :cwd (str (fs/cwd))
                            :timeout-ms 20000})]
    (is (true? (:ok? r)))
    (is (str/includes? (str (:value r)) "clojure.string")
        "quoted data that merely looks like a require must be returned as data")))

(deftest plain-arithmetic-is-untouched-by-the-hoist-test
  (let [r (repl/eval-code! {:code "(+ 1 2)" :cwd (str (fs/cwd)) :timeout-ms 20000})]
    (is (true? (:ok? r)))
    (is (= "3" (str (:value r))))))
;; ---------------------------------------------------------------------------
;; Stale upstream project dependency on :test reload? true (2026-12-31)
;;
;; repl_eval {:action :test} reloaded only the test ns plus its matching source
;; ns (ADR 0123), so an already-loaded *transitive* upstream project dep stayed
;; on the OLD function objects after its file was edited. Two turns paid for it:
;; msg 3159 and msg 3163 both read stale function objects off identical bytes.
;; ns-req-form now reloads the test ns's loaded project deps first,
;; deepest-first, before the test ns itself.
;; ---------------------------------------------------------------------------

(deftest stale-upstream-dep-is-reloaded-before-the-test-ns-test
  (let [dir (fs/create-temp-dir {:prefix "theseus-stale-dep-"})
        helper (fs/path dir "src" "stale_dep" "helper.clj")
        value (fs/path dir "src" "stale_dep" "value.clj")
        testf (fs/path dir "test" "stale_dep" "value_test.clj")]
    (try
      (fs/create-dirs (fs/parent helper))
      (fs/create-dirs (fs/parent testf))
      (spit (str (fs/path dir "bb.edn")) (pr-str {:paths ["src" "test"]}))
      (spit (str helper)
            (str "(ns stale-dep.helper)\n(def marker :v1)\n(defn read-marker [] marker)\n"))
      (spit (str value)
            (str "(ns stale-dep.value (:require [stale-dep.helper :as h]))\n"
                 "(defn read-marker [] (h/read-marker))\n"))
      (spit (str testf)
            (str "(ns stale-dep.value-test\n"
                 "  (:require [clojure.test :refer [deftest is]] [stale-dep.value :as v]))\n"
                 "(deftest dep-on-disk-is-what-the-test-sees-test\n"
                 "  (is (= :v2 (v/read-marker))))\n"))
      (let [first-run (repl/run-repl-tool! {:action "test" :ns "stale-dep.value-test" :cwd (str dir)})
            _ (spit (str helper)
                    (str "(ns stale-dep.helper)\n(def marker :v2)\n(defn read-marker [] marker)\n"))
            second-run (repl/run-repl-tool! {:action "test" :ns "stale-dep.value-test" :cwd (str dir)})]
        (is (= 1 (get-in first-run [:test/summary :fail]))
            (str "first run must fail against :v1: " (pr-str (:test/summary first-run))))
        (is (zero? (get-in second-run [:test/summary :fail]))
            (str "test saw a stale upstream dep after reload?: " (pr-str (:test/summary second-run))))
        (is (= :ok (:status second-run)) (pr-str (select-keys second-run [:status :error]))))
      (finally
        (rs/stop-server! (str dir))
        (fs/delete-tree dir)))))
