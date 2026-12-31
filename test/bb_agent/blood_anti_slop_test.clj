(ns bb-agent.blood-anti-slop-test
  (:require [bb-agent.anti-slop :as anti-slop]
            [bb-agent.blood-anti-slop :as blood-anti-slop]
            [bb-agent.test-support :as sup]
            [clojure.test :refer [deftest is testing]]))

(deftest resolve-lib-precedence-test
  (is (= "/custom/libblood_anti_slop.dylib"
         (blood-anti-slop/resolve-lib {:lib "/custom/libblood_anti_slop.dylib"}
                                      {blood-anti-slop/lib-env-var "/env/libblood_anti_slop.dylib"})))
  (is (= "/env/libblood_anti_slop.dylib"
         (blood-anti-slop/resolve-lib {}
                                      {blood-anti-slop/lib-env-var "/env/libblood_anti_slop.dylib"})))
  (is (= blood-anti-slop/default-lib
         (blood-anti-slop/resolve-lib {} {})))
  (is (= blood-anti-slop/default-lib
         (blood-anti-slop/resolve-lib {:lib "   "} {blood-anti-slop/lib-env-var ""})))
  (is (false? (blood-anti-slop/ffi-available? {:lib "/nonexistent/libblood_anti_slop.dylib"}))))

(deftest graceful-fallback-when-lib-missing-test
  (is (nil? (blood-anti-slop/detect-file-slop "src/a.clj" "(prn :x)\n"
                                              {:lib "/nonexistent/libblood_anti_slop.dylib"})))
  (with-redefs [blood-anti-slop/ffi-available? (constantly false)]
    (let [hits (anti-slop/detect-file-slop "src/a.clj" "(prn :x)\n")]
      (is (= 1 (count hits)))
      (is (= :debug-print (:rule (first hits)))))))

(defn- overlong-fn-sample [n-body]
  (str "(defn giant-fn [x]\n"
       (apply str (repeat n-body "  x\n"))
       "(defn tiny-fn [] 1)\n"))

(defn- big-file-sample [n-lines]
  (apply str (map #(str "(def v" % " " % ")\n") (range n-lines))))

(def ^:private parity-cases
  [["clean clj" "src/clean.clj" "(ns clean)\n(defn add [a b] (+ a b))\n"]
   ["empty content" "src/empty.clj" ""]
   ["only newlines" "src/blank.clj" "\n\n\n"]
   ["crlf lines" "src/crlf.clj" "(ns c)\r\n;; TODO fix\r\n(prn 1)\r\n"]
   ["merge conflict markers" "src/mc.clj"
    (str (apply str (repeat 7 \<)) " HEAD\n"
         "=======\n"
         "=======   \n"
         (apply str (repeat 7 \>)) " branch\n"
         "======= not-end\n")]
   ["hardcoded secrets" "src/sec.clj"
    (str "\"" "sk-" (apply str (take 16 (cycle "ab12-_"))) "\"\n"
         "\"" "ghp_" (apply str (take 20 (cycle "AbCd0123"))) "\"\n"
         "\"" "AIza" (apply str (take 20 (cycle "XyZ9-_01"))) "\"\n"
         "\"sk-tooshort\"\n")]
   ["stub bodies" "src/stub.clj"
    (str "throw new Error('Not" "Implemented');\n"
         ";; stub\n"
         ";; stubborn\n"
         "# TODO: implement this\n"
         "pass # stub\n"
         "bypass # stub\n")]
   ["ellipsis leaks" "src/ell.clj"
    (str "// " "... rest of code\n"
         ";; ... existing\n"
         "# ... remaining\n"
         "// ... unchanged\n"
         ";; ... more\n"
         "// ... moreover\n")]
   ["empty catches" "src/catch.clj"
    (str "(try 1 (catch Exception _ nil))\n"
         "(try 1 (catch Throwable _ nil ))\n"
         "try { f() } catch (e) { }\n"
         "try { f() } catch (e) { log(e) }\n")]
   ["todo placeholders" "src/todo.clj"
    ";; TODO fix\n// FIXME later\n# XXX check\n;; HACK workaround\n;; TODOING not-word\n"]
   ["debug prints" "src/dbg.clj"
    "console.log(1)\n(prn :a)\ndbg!(x)\nmy_console.log(1)\n(prn-str :a)\n"]
   ["hardcoded user path src vs test vs non-src" "src/path.clj"
    "\"/Users/alice/foo\"\n'/Users/bob/bar'\n"]
   ["hardcoded user path in test exempt" "test/path_test.clj"
    "\"/Users/alice/foo\"\n"]
   ["hardcoded user path in scripts non-src" "scripts/path.clj"
    "\"/Users/alice/foo\"\n"]
   ["js unsafe sinks" "web/app.js"
    "eval('1');\ndocument.write('x');\nel.innerHTML = s;\nmyeval('1');\n"]
   ["ts unsafe sinks" "web/app.tsx"
    "eval (x);\nel.innerHTML=y;\n"]
   ["js test exempt" "test/app.js"
    "eval('1');\nel.innerHTML = s;\n"]
   ["css important and magic hex" "web/styles.css"
    ".a { color: #ff00aa !important; border: 1px solid #abc; }\n.b { color: #12345678; }\n.c { color: #123456789; }\n"]
   ["tokens.css exempt" "web/tokens.css"
    ":root { --c: #ff00aa !important; }\n"]
   ["dead comment blocks 3 vs 4 vs 6" "src/dead.clj"
    (str ";; (def a 1)\n;; (def b 2)\n;; (def c 3)\n"
         "(def live 1)\n"
         "// const x = 1\n// let y = 2\n// if (x) {\n// return y\n// const z = 3\n")]
   ["duplicate lines with allow and delims" "src/dup.clj"
    (str "  (+ 1 1)\n  (+ 1 1)\n"
         "  (+ 2 2) ;; anti-slop:allow duplicate-line\n  (+ 2 2) ;; anti-slop:allow duplicate-line\n"
         "  ))))))\n  ))))))\n"
         "  short\n  short\n")]
   ["overlong function boundary 120 vs 121" "src/long.clj"
    (str (overlong-fn-sample 119) (overlong-fn-sample 120))]
   ["trailing whitespace" "src/tw.clj"
    "clean\ntrail-space   \ntrail-tab\t\nallowed-trail   ;; anti-slop:allow trailing-whitespace   \n"]
   ["file loc ceiling 500 vs 501" "src/big.clj" (big-file-sample 501)]
   ["file loc ceiling exempt in test" "test/big_test.clj" (big-file-sample 501)]
   ["unbalanced clj delimiters" "src/unbal.clj" "(defn x [] (+ 1 2"]
   ["balanced clj with strings comments chars regex" "src/bal.clj"
    "(ns bal)\n;; (unclosed in comment\n(def s \"(\")\n(def c \\()\n(def r #\"[\")\n(defn ok [] [1 {:a 2}])\n"]
   ["anti-slop:allow multi-rule" "src/allow.clj"
    (str "(prn :x) ;; TODO fix anti-slop:allow debug-print,todo-placeholder\n"
         "(prn :y) ;; TODO keep anti-slop:allow debug-print\n")]
   ["anti_slop.clj self exemption" "src/bb_agent/anti_slop.clj"
    ";; TODO self\n(prn :self)\n;; (def a 1)\n;; (def b 2)\n;; (def c 3)\n;; (def d 4)\n  (+ 1 1)\n  (+ 1 1)\n"]])

(deftest live-native-parity-overflow-and-benchmark-test
  (sup/live (blood-anti-slop/ffi-available?)
    (testing "exact parity across all 15+ detectors, edge cases, and allowlists"
      (doseq [[label path content] parity-cases]
        (let [expected (anti-slop/detect-file-slop-clj path content)
              actual-ffi (blood-anti-slop/detect-file-slop path content)
              actual-wired (anti-slop/detect-file-slop path content)]
          (is (= expected actual-ffi) (str "FFI parity mismatch for case: " label))
          (is (= expected actual-wired) (str "Wired parity mismatch for case: " label)))))

    (testing "exact parity on real repo files"
      (doseq [path ["src/bb_agent/core.clj"
                    "src/bb_agent/anti_slop.clj"
                    "src/bb_agent/blood_anti_slop.clj"
                    "src/bb_agent/security.clj"
                    "test/bb_agent/anti_slop_test.clj"]]
        (let [content (slurp path)
              expected (anti-slop/detect-file-slop-clj path content)
              actual (blood-anti-slop/detect-file-slop path content)]
          (is (= expected actual) (str "Repo file parity mismatch for: " path)))))

    (testing "overflow grow-and-retry with tiny initial capacity (16 bytes)"
      (let [path "src/overflow.clj"
            content (str "(prn :one)\n(prn :two)\n;; TODO fix\n"
                         "(try 1 (catch Exception _ nil))\n")
            expected (anti-slop/detect-file-slop-clj path content)
            actual (blood-anti-slop/detect-file-slop path content {:capacity 16})]
        (is (= 4 (count expected)))
        (is (= expected actual))))

    (testing "benchmark: native Blood FFI vs pure-Clojure on real repo files"
      (let [corpus (mapv (fn [p] [p (slurp p)])
                         ["src/bb_agent/core.clj"
                          "src/bb_agent/anti_slop.clj"
                          "src/bb_agent/security.clj"
                          "src/bb_agent/blood_anti_slop.clj"
                          "test/bb_agent/anti_slop_test.clj"])]
        ;; Warm up both paths
        (dotimes [_ 3]
          (doseq [[p c] corpus]
            (blood-anti-slop/detect-file-slop p c)
            (anti-slop/detect-file-slop-clj p c)))
        (let [iters 10
              t0 (System/nanoTime)
              _ (dotimes [_ iters]
                  (doseq [[p c] corpus]
                    (blood-anti-slop/detect-file-slop p c)))
              ffi-ms (/ (- (System/nanoTime) t0) 1e6)
              t1 (System/nanoTime)
              _ (dotimes [_ iters]
                  (doseq [[p c] corpus]
                    (anti-slop/detect-file-slop-clj p c)))
              clj-ms (/ (- (System/nanoTime) t1) 1e6)]
          (println (format "blood_anti_slop (%d files x %d iters): FFI=%.2fms (%.3fms/pass) vs CLJ=%.2fms (%.3fms/pass) -> %.2fx speedup"
                           (count corpus) iters
                           ffi-ms (/ ffi-ms iters)
                           clj-ms (/ clj-ms iters)
                           (/ clj-ms (max 0.001 ffi-ms))))
          (is (pos? ffi-ms)))))))
