(ns bb-agent.blood-unison-session-test
  "Gates the sticky-session seam: id framing, native resync, blank and desync
  handling, timeout poisoning, pool lifecycle and cap. Pure checks always run;
  the native-protocol checks are gated on an installed `bloodunison` so a fresh
  box skips rather than reds. Desync is gated on a stub binary, so it runs
  everywhere.

  Character literals for quote and backslash are built with `char` so the test
  inputs stay readable instead of turning into escape soup."
  (:require [bb-agent.test-support :refer [live]]
            [babashka.fs :as fs]
            [bb-agent.blood-unison-repl :as ur]
            [cheshire.core :as json]
            [bb-agent.blood-unison-session :as ses]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]))

(def ^:private dq (char 34))
(def ^:private bs (char 92))

;; Build a flat JSON object without escape soup in the test source.
(defn- json-object [kvs]
  (str "{" (str/join ","
                      (map (fn [[k v]] (str dq k dq ":" dq v dq)) kvs)) "}"))

(defn- sh-stub [body]
  (let [f (fs/create-temp-file {:prefix "bu-sess-stub-" :suffix ".sh"})]
    (spit (str f) (str "#!/bin/sh" \newline body))
    (fs/set-posix-file-permissions f "rwxr-xr-x")
    (str f)))

(def ^:private dirs (atom []))

(defn- workspace! [tag]
  (let [d (str (fs/create-temp-dir {:prefix (str "bu-sess-" tag "-")}))]
    (swap! dirs conj d)
    d))

(use-fixtures
  :each
  (fn [f]
    (try
      (f)
      (finally
        (ses/stop-all!)
        (doseq [d @dirs]
          (try (fs/delete-tree d) (catch Exception _ nil)))
        (reset! dirs [])))))

(deftest form-depth-test
  (testing "balanced forms are sendable"
    (is (= {:depth 0 :mode :code} (ses/form-depth "(+ 2 3)")))
    (is (true? (ses/sendable? "(json-encode 1)")))
    (is (true? (ses/sendable? "zzq"))))
  (testing "an open paren is caught before it can swallow the tail"
    (is (= 1 (:depth (ses/form-depth "(+ 1"))))
    (is (= 1 (:depth (ses/form-depth "(define (f x)"))) "(define (f x) nets one open")
    (is (= 2 (:depth (ses/form-depth "(define (f x"))) "two opens, no close")
    (is (false? (ses/sendable? "(+ 1")))
    (is (false? (ses/sendable? "(let [a 1"))))
  (testing "stray closers stay sendable: they error alone and the next line runs"
    (is (= -1 (:depth (ses/form-depth "(+ 1 2))"))))
  (testing "brackets inside a string literal do not count"
    (is (= 0 (:depth (ses/form-depth (str "(str " dq "a ( b" dq ")")))))
    (is (true? (ses/sendable? (str "(str " dq "a ( b" dq ")"))))))
  (testing "an escaped quote does not end the string"
    (let [open (str "(str " dq "a " bs dq " (")
          shut (str "(str " dq "a " bs dq " (" dq " x)")]
      (is (= {:depth 1 :mode :string} (ses/form-depth open)))
      (is (= {:depth 0 :mode :code} (ses/form-depth shut)))))
  (testing "line comments hide their brackets"
    (is (= 0 (:depth (ses/form-depth "(+ 1 2) -- tail ("))))
    (is (= 0 (:depth (ses/form-depth "(+ 1 2) // ("))))
    (is (= :comment (:mode (ses/form-depth "-- ("))))))

(deftest sendable?-test
  (is (false? (ses/sendable? (str "(str " dq "abc"))))
  (is (true? (ses/sendable? "")))
  (is (true? (ses/sendable? ":vars"))))

(deftest frame-request-test
  (testing "a request is a tagged object carrying the caller line verbatim"
    (is (= {:id "x1" :expr "(+ 1 2)"}
           (json/parse-string (ses/frame-request "x1" "(+ 1 2)") true)))
    (is (= {:id "x2" :expr "(str \"a ( b\")"}
           (json/parse-string (ses/frame-request "x2" (str "(str " dq "a ( b" dq ")")) true))
        "brackets and quotes inside the expr survive the framing round trip")
    (is (= {:id "x3" :expr ":vars"}
           (json/parse-string (ses/frame-request "x3" ":vars") true))))
  (testing "ids never repeat within a JVM, or matching by id is meaningless"
    (is (= 500 (count (set (repeatedly 500 ses/request-id)))))))

(deftest session-key-test
  (testing "same dir gives the same key, different dirs differ"
    (let [a (workspace! "key-a")
          b (workspace! "key-b")]
      (is (= (ses/session-key {:dir a}) (ses/session-key {:dir a})))
      (is (not= (ses/session-key {:dir a}) (ses/session-key {:dir b}))))))

(deftest canon-dir-test
  (testing "a relative path canonicalises; nil never throws"
    (is (str/starts-with? (ses/canon-dir ".") "/"))
    (is (str/starts-with? (ses/canon-dir nil) "/")))
  (testing "session-key is lower-cased"
    (is (= (ses/session-key {:dir "/Tmp/Mixed"})
           (str/lower-case (ses/canon-dir "/Tmp/Mixed"))))))

(deftest binary-missing-test
  (testing "a missing binary is a structured failure, never an exception"
    (let [r (ses/eval! ["(+ 1 2)"]
                       {:dir (workspace! "missing")
                        :bin "/nonexistent/bloodunison-not-here"})]
      (is (false? (:ok? r)))
      (is (= :binary-missing (:error r)))
      (is (empty? (:results r)))
      (is (empty? (ses/sessions))))))

(deftest timeout-poisons-and-marks-unsent-test
  (testing "a session that stops answering is destroyed, and the tail is named"
    (let [bin (sh-stub (str "read line" \newline "sleep 4" \newline))
          r (ses/eval! ["(+ 1 2)" "(+ 3 4)"]
                       {:dir (workspace! "poison") :bin bin :timeout-ms 300})]
      (is (false? (:ok? r)))
      (is (true? (:poisoned? r)))
      (is (= 2 (count (:results r))))
      (is (= "timeout" (:kind (first (:results r)))))
      (is (true? (:not-run? (second (:results r)))))
      (is (str/includes? (:error (second (:results r))) "never sent"))
      (is (empty? (ses/sessions)) "the poisoned session leaves the pool"))))


(deftest desync-poisons-and-marks-unsent-test
  (testing "a reply without our id voids the batch instead of being guessed past"
    (let [reply (json-object [["ok" "true"] ["kind" "eval"] ["output" "7"] ["error" ""]])
          bin (sh-stub (str "while read l; do echo '" reply "'; done" \newline))
          r (ses/eval! ["(+ 1 2)" "(+ 3 4)"]
                       {:dir (workspace! "desync") :bin bin :timeout-ms 2000})]
      (is (false? (:ok? r)))
      (is (true? (:poisoned? r)))
      (is (= 2 (count (:results r))))
      (is (= "desync" (:kind (first (:results r)))))
      (is (str/includes? (:error (first (:results r))) "request id"))
      (is (true? (:not-run? (second (:results r)))))
      (is (empty? (ses/sessions)) "a desynced session leaves the pool"))))

(deftest live-sticky-test
  (live (ur/available?)
    (testing "one define per line, and bindings survive across separate calls"
      (let [ws (workspace! "live")
            opts {:dir ws}
            r1 (ses/eval! ["(define zzq 41)" "(+ zzq 1)" "bogus-name"] opts)
            r2 (ses/eval! ["zzq"] opts)
            r3 (ses/eval! ["(+ 9" "(+ 2 3)"] opts)]
        (is (true? (:ok? r1)) (str "lane failed: " (pr-str r1)))
        (is (true? (:restarted? r1)))
        (is (false? (:restarted? r2)) "second call reuses the warm process")
        (is (= 3 (count (:results r1))))
        (is (= "42" (:output (second (:results r1)))))
        (is (false? (:ok (nth (:results r1) 2))) "unknown names still fail")
        (is (= "41" (:output (first (:results r2))))
            "bindings must survive across calls")
        (is (false? (:all-ok? r1)) "one rejected form is not an accepted batch")
        (testing "native resync answers an unbalanced line and keeps the session alive"
          (is (= 2 (count (:results r3))))
          (is (= "(+ 9" (:input (first (:results r3)))) "the receipt names its own line")
          (is (= "incomplete" (:kind (first (:results r3)))) "native verdict, not a client-side refusal")
          (is (nil? (:skipped? (first (:results r3)))) "the line was actually sent")
          (is (false? (:poisoned? r3)) "an unbalanced form must not void the session")
          (is (true? (:ok? r3)) (str "lane failed: " (pr-str r3)))
          (is (false? (:all-ok? r3)) "an incomplete form is not an accepted batch")
          (is (= "5" (:output (second (:results r3))))
              "the next line must actually run")
          (is (= "42" (:stdout (second (:results r1)))) "the native stdout channel passes through")
          (let [r4 (ses/eval! ["(define qd 5)" "(+ 1" "(+ qd 2)"] opts)]
            (is (= "incomplete" (:kind (second (:results r4)))))
            (is (false? (:poisoned? r4)) "resync leaves the pooled process warm")
            (is (true? (:ok? r4)) (str "lane failed: " (pr-str r4)))
            (is (false? (:all-ok? r4)) "the stranded form is still a failure")
            (is (= "7" (:output (nth (:results r4) 2)))
                "a define made before an incomplete form stays in scope")))))))

(deftest live-verbs-test
  (live (ur/available?)
    (testing ":vars and :reset reach the REPL and come back as records"
      (let [ws (workspace! "verbs")
            opts {:dir ws}]
        (ses/eval! ["(define vv 1)"] opts)
        (let [v (ses/command! ":vars" opts)]
          (is (= ":vars" (:input v)))
          (is (true? (:ok v)))
          (is (str/includes? (:output v) "vv")))
        (let [rs (ses/command! ":reset" opts)
              after (ses/eval! ["vv"] opts)]
          (is (= "reset" (:output rs)))
          (is (false? (:ok (first (:results after))))
              ":reset really cleared the bindings"))))))

(deftest live-lifecycle-test
  (live (ur/available?)
    (testing "sessions lists, stop! removes, both stop paths are idempotent"
      (let [ws (workspace! "life")]
        (ses/eval! ["(+ 1 1)"] {:dir ws})
        (is (= 1 (count (ses/sessions))))
        (is (= 1 (:forms (first (ses/sessions)))))
        (is (:stopped? (ses/stop! {:dir ws})))
        (is (:already-stopped? (ses/stop! {:dir ws})))
        (is (empty? (ses/sessions)))
        (is (= 0 (:stopped (ses/stop-all!))))))))

(deftest live-lru-cap-test
  (live (ur/available?)
    (testing "the pool never holds more than max-sessions warm processes"
      (doseq [i (range (+ 2 ses/max-sessions))]
        (ses/eval! ["(+ 1 1)"] {:dir (workspace! (str "cap" i))}))
      (is (<= (count (ses/sessions)) ses/max-sessions)))))
