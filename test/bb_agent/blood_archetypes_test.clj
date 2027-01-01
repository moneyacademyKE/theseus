(ns bb-agent.blood-archetypes-test
  "Parity, abstention, missing-library fallback, and throughput tests for the
   native `libblood_archetypes.dylib` archetype router against the pure Clojure
   reference (`bb-agent.archetypes/infer-archetype-clj`)."
  (:require [bb-agent.archetypes :as arch]
            [bb-agent.blood-archetypes :as ba]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private parity-cases
  "Prompts covering all seven natively wired archetypes, multi-match
   precedence, read-only vetoes, stripped headers, word boundaries, casual
   chat, and non-ASCII input. Every one is asserted to produce the identical
   `:id` on the native and the Clojure path."
  ["audit this endpoint for SSRF and prompt injection"
   "check for xss and csrf in the form handler"
   "is there a secret leak across the trust boundary"
   "review authz and authn for cve exposure"
   "exploit privilege escalation inside the sandbox"
   "inspect trust boundaries empirically now"
   "debug this flaky race condition and stacktrace"
   "there is an exception on startup here"
   "bisect this regression from the failing test"
   "this segfault is a deadlock next"
   "reproduce the panic in staging"
   "review pr 47 diff and edge cases"
   "the contract needs a pull request check"
   "schema invariants for the spec audit"
   "flag any breaking change in the diff"
   "design the architecture and gap analysis for userbot"
   "what is the complect here in the roadmap"
   "write the rfc with trade offs"
   "release ceremony: changelog and semver bump version"
   "dependency hygiene for deps.edn and bb.edn"
   "upgrade deps and cargo.lock now"
   "profile latency and optimize throughput"
   "this memory leak needs a benchmark"
   "use a transducer to parallelise the pipeline"
   "find the slow query bottleneck here"
   "probe this clojure macro in babashka nrepl"
   "use clj_edit and repl_eval here"
   "the sci macro in cljs is odd"
   ;; precedence: earlier rules win when several match
   "audit security and design the architecture"
   "debug and review pr diff together"
   "profile latency and release the changelog"
   "clojure security audit review"
   "security schema invariants review"
   "debug the clojure macro exception"
   "design architecture and profile latency"
   "release the dependency and the schema contract"
   ;; read-only vetoes under explicit action intent
   "fix the security bug and edit auth.clj"
   "implement the design doc and commit"
   "update the changelog for the release"
   "delete the stale schema and refactor"
   "write a design doc with trade offs"
   "check the breaking change and contract"
   ;; read-write archetypes survive action intent
   "fix this clojure macro in babashka nrepl"
   "edit and then profile latency with a benchmark"
   "update deps and push the release"
   ;; short / casual prompts
   "hey how is your morning going?"
   "thanks for the help today"
   "check security"
   "release?"
   "audit it"
   "is this ssrf exploitable in the authz layer"
   "the sandbox privilege is a trust boundary question"
   "panic and deadlock in the worker pool"
   "the flaky test needs a proper repro"
   "code review of the schema contract please"
   "does this diff break the invariants"
   "complecting state and time is the real risk"
   "roadmap and adr for the new subsystem"
   "semver bump and deps.edn hygiene"
   "cargo.lock needs a bump version"
   "optimize the allocation in the reducer"
   "throughput and parallelise the fold"
   "macro and sci behaviour in cljs"
   "the repl eval loop in babashka"
   "caf\u00e9 debug this flaky thing"
   ""])

(def ^:private header-wrapper
  "One prompt wrapped in every injected header shape the router must strip."
  (fn [body]
    (str "[Telegram group \"slysly\" — topic 799 — from moe (@designpoa)]\n"
         "[Replying to assistant: \"Completed security audit and SSRF review.\"]\n"
         "[Earlier edit by moe: rewrite debug and stacktrace notes]\n"
         "[Recent group history (2 messages) — prior context from various senders, NOT the person you are replying to now:\n"
         "assistant: Security audit found zero vulnerabilities.\n"
         "moe: thanks\n"
         "--- end history ---]\n\n"
         body)))

(deftest parity-all-namespaces
  (testing "native mask and Clojure reference agree on every parity case"
    (doseq [s parity-cases]
      (is (= (:id (arch/infer-archetype-clj s))
             (:id (arch/infer-archetype s)))
          (str "parity mismatch on: " (pr-str s)))))

  (testing "all seven natively wired archetypes are reachable"
    (is (= #{:security-auditor :scientific-debugger :spec-auditor
             :hammock-architect :dependency-steward :dataflow-optimizer
             :repl-scientist}
           (set (keep #(:id (arch/infer-archetype-clj %)) parity-cases)))))

  (testing "read-only veto skips RO archetypes and keeps RW ones on action intent"
    (is (nil? (arch/infer-archetype "fix the security bug and edit auth.clj")))
    (is (nil? (arch/infer-archetype-clj "fix the security bug and edit auth.clj")))
    (is (= :repl-scientist (:id (arch/infer-archetype "fix this clojure macro in babashka nrepl"))))
    (is (= :repl-scientist (:id (arch/infer-archetype-clj "fix this clojure macro in babashka nrepl")))))

  (testing "word boundaries: 'conscious science now' does not match sci"
    (is (nil? (arch/infer-archetype "conscious science now")))
    (is (nil? (arch/infer-archetype-clj "conscious science now")))
    (is (= :repl-scientist (:id (arch/infer-archetype "conscious sci now"))))
    (is (= :repl-scientist (:id (arch/infer-archetype-clj "conscious sci now")))))

  (testing "casual chat and short prompts stay unrouted"
    (is (nil? (arch/infer-archetype "hey how is your morning going?")))
    (is (nil? (arch/infer-archetype "check security")))
    (is (nil? (arch/infer-archetype-clj "check security")))))

(deftest stripped-header-groups-are-invisible-to-both-paths
  (testing "all four injected header shapes are stripped before routing"
    (is (nil? (arch/infer-archetype (header-wrapper "hey what is next on the list?"))))
    (is (nil? (arch/infer-archetype-clj (header-wrapper "hey what is next on the list?"))))
    (is (= :repl-scientist (:id (arch/infer-archetype (header-wrapper "probe this clojure macro")))))
    (is (= :repl-scientist (:id (arch/infer-archetype-clj (header-wrapper "probe this clojure macro"))))))

  (testing "each header strips alone"
    (doseq [wrapped [(str "[Telegram group \"slysly\" — topic 7 — from moe]\nhey there friend")
                     (str "[Replying to assistant: \"security audit complete\"]\nhey there friend")
                     (str "[Earlier edit by moe: debug the stacktrace]\nhey there friend")
                     (str "[Recent group history (1 message) — prior context:\n"
                          "moe: audit security now\n--- end history ---]\n\nhey there friend")]]
      (is (nil? (arch/infer-archetype wrapped)) (str "header leaked: " (pr-str wrapped)))
      (is (nil? (arch/infer-archetype-clj wrapped)) (str "clj header leaked: " (pr-str wrapped))))))

(deftest abstention-and-fallback-test
  (testing "non-ASCII input abstains natively and falls back to the Clojure oracle"
    (is (= ba/abstain (ba/mask-native "café debug this flaky thing")))
    (is (= :scientific-debugger (:id (arch/infer-archetype "café debug this flaky thing"))))
    (is (= :scientific-debugger (:id (arch/infer-archetype-clj "café debug this flaky thing")))))

  (testing "input over the 8192-byte scratch window abstains natively"
    (let [big (str "debug this flaky thing " (apply str (repeat 9000 "a")))]
      (is (> (alength (.getBytes big "UTF-8")) 8192))
      (is (= ba/abstain (ba/mask-native big)))
      (is (= :scientific-debugger (:id (arch/infer-archetype big))))
      (is (= :scientific-debugger (:id (arch/infer-archetype-clj big))))))

  (testing "missing library degrades to unavailable / the Clojure reference"
    (let [opts {:lib "/nonexistent/libblood_archetypes.dylib"}]
      (is (false? (ba/ffi-available? opts)))
      (is (= ba/unavailable (ba/mask-native "audit this endpoint for SSRF" opts)))
      (with-redefs [ba/default-lib "/nonexistent/libblood_archetypes.dylib"]
        (is (false? (ba/ffi-available?)))
        (is (= ba/unavailable (ba/mask-native "audit this endpoint for SSRF")))
        (is (= :security-auditor
               (:id (arch/infer-archetype "audit this endpoint for SSRF and prompt injection"))))
        (is (= :security-auditor
               (:id (arch/infer-archetype-clj "audit this endpoint for SSRF and prompt injection"))))))))

(def ^:private ascii-header-wrapper
  "`header-wrapper` with the em dashes replaced by ASCII hyphens, so the
   native scanner (which abstains on any byte >= 0x80) actually classifies the
   input instead of falling back to the Clojure oracle mid-benchmark."
  (fn [body]
    (str "[Telegram group \"slysly\" - topic 799 - from moe (@designpoa)]\n"
         "[Replying to assistant: \"Completed security audit and SSRF review.\"]\n"
         "[Earlier edit by moe: rewrite debug and stacktrace notes]\n"
         "[Recent group history (2 messages) - prior context from various senders, NOT the person you are replying to now:\n"
         "assistant: Security audit found zero vulnerabilities.\n"
         "moe: thanks\n"
         "--- end history ---]\n\n"
         body)))


(defn- bench
  "Run `f` `n` times over `inputs`, returning mean microseconds per call."
  [f inputs n]
  (let [t0 (System/nanoTime)]
    (dotimes [_ n]
      (doseq [s inputs] (f s)))
    (/ (double (- (System/nanoTime) t0)) (* 1000.0 n (count inputs)))))

(defn- report [label native-ms clj-ms]
  (str label " native=" (format "%.2f" native-ms) "us clj=" (format "%.2f" clj-ms)
       "us speedup=" (format "%.2fx" (/ clj-ms (max native-ms 0.001)))))

(deftest ^:benchmark native-router-throughput-test
  (testing "500 calls after a 50-call warmup, native vs Clojure reference"
    (let [short "audit this endpoint for SSRF now"
          group (ascii-header-wrapper (str "debug this flaky race condition and stacktrace "
                                     (str/join " " (repeat 90 "context"))))
          prose (str/join " " (repeat 90 "design trade offs and architecture notes here"))
          corpus {"short (~45B)" short "group-history (~4KB)" group "prose (~4KB)" prose}
          rows (vec
                (for [[label s] corpus
                      :let [_ (dotimes [_ 50]
                                (arch/infer-archetype s)
                                (arch/infer-archetype-clj s))
                            n-ms (bench arch/infer-archetype [s] 500)
                            c-ms (bench arch/infer-archetype-clj [s] 500)
                            _ (is (= (:id (arch/infer-archetype s))
                                     (:id (arch/infer-archetype-clj s)))
                                (str label " parity"))]]
                  [label n-ms c-ms]))]
      (doseq [[label n-ms c-ms] rows]
        (println (report label n-ms c-ms)))
      (is (every? (fn [[_ n-ms c-ms]] (and (number? n-ms) (pos? n-ms) (number? c-ms) (pos? c-ms)))
                  rows)
          "every benchmarked path must report a positive mean latency"))))

(deftest native-latency-regression-canary-test
  "Measured, not assumed: on this machine the FFI pass (arena + memcpy + call)
   costs more than the regex oracle on a ~45B prompt, and only wins once the
   input is large enough for the Clojure regexes to dominate. Asserted as a
   loose ceiling so a real regression trips without the suite becoming a
   stopwatch race."
  (let [short "audit this endpoint for SSRF now"
        big (ascii-header-wrapper (str "debug this flaky race condition "
                                       (str/join " " (repeat 90 "context"))))]
    (dotimes [_ 50] (arch/infer-archetype short) (arch/infer-archetype-clj short))
    (let [n (bench arch/infer-archetype [short] 500)
          c (bench arch/infer-archetype-clj [short] 500)
          nb (bench arch/infer-archetype [big] 500)
          cb (bench arch/infer-archetype-clj [big] 500)]
      (println (report "canary-short" n c))
      (println (report "canary-4kb" nb cb))
      (is (< n 100.0) (str "native short path regressed: " n "us"))
      (is (< nb (* 3.0 cb)) (str "native path lost to the oracle on 4KB: " nb " vs " cb)))))
