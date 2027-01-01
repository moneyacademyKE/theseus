(ns bb-agent.blood-narration-guard-test
  "Parity tests for the native Blood narration-integrity engine behind
   `bb-agent.turn-integrity/narration-without-mutation?`.

   Every case is checked twice: bit-for-bit against the three Clojure reference
   regexes, and end-to-end through the public predicate, with the mutation
   receipt held constant."
  (:require [bb-agent.blood-narration-guard :as ng]
            [bb-agent.turn-integrity :as ti]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private imperative-re @#'ti/imperative-edit-re)
(def ^:private text-deliverable-re @#'ti/text-deliverable-re)
(def ^:private fake-done-re @#'ti/fake-done-claim-re)

(defn- clj-mask ^long [^String s]
  (bit-or (if (re-find imperative-re s) ng/bit-imperative-edit 0)
          (bit-or (if (re-find text-deliverable-re s) ng/bit-text-deliverable 0)
                  (if (re-find fake-done-re s) ng/bit-fake-done-claim 0))))

(def parity-cases
  ["fix the bug in the handler file"
   "Refactor the module"
   "update config.edn"
   "add a test"
   "write the report.md"
   "delete user.clj"
   "wire the endpoint"
   "migrate the repo"
   "transpile codecs.blood"
   "port the module"
   "patch bug #3"
   "create src/foo.clj"
   "build a feature"
   "edit handler.clj"
   "modify the script"
   "remove the class"
   "implement namespace x"
   "FIX THE BUG IN THE FILE"
   "Please fix the bug in login.js and add a test"
   "add"
   "add file"
   "addfile"
   "fix it"
   "hello there"
   "prefix the file"
   "reimplemented the thing"
   "adds testing stuff"
   "created file"
   "fix\nthe file"
   "fix the\nfile"
   "fix the bug\ncrossing\nlines with a file reference"
   "write a poem about rain"
   "  Explain monads"
   "what is a monad"
   "why does it rain"
   "how does it work"
   "summarize this"
   "translate this"
   "write me haiku"
   "write an essay"
   "write me a haiku"
   "write the file"
   "what are monads"
   "explaining monads"
   "\n\nwrite a poem"
   "  \twhat is x"
   "what is"
   "why does"
   "how does"
   "summarize"
   "translate"
   "I've fixed the bug"
   "I have implemented it"
   "changes have been made"
   "changes applied"
   "the bug is fixed"
   "the bug is now fixed"
   "converging now - writing"
   "writing `src/a.clj` in one call"
   "writing src/a.clj in one call"
   "Writing a/b/c.test.jsx in one call"
   "I fixed the bug"
   "the changes are made"
   "writing src/a.clj"
   "converging now writing"
   "I've  fixed\tthe bug"
   "i've updated"
   "I''ve updated"
   "I've fixd it"
   "changes have beens made"
   "changes\nhave been made"
   "the bugs are fixed"
   "the bug isfixed"
   "the bug  is  fixed"
   "CHANGES HAVE BEEN SAVED"
   "writex src/a.clj in one call"
   "xwriting src/a.clj in one call"
   "writing x.abcdefg in one call"
   "writing x.abcdefgh in one call"
   "in one call"
   "writing f.py and in one call"
   "don't save this"
   ""
   "   "])

(def abstain-cases
  ["converging now \u2014 writing"
   "fix the caf\u00e9 bug in the file"
   "I\u2019ve fixed it"
   "the bug is now fixed \u2014 verified by bb test"
   "update \u00fcber config.edn"])

(def verdict-cases
  [["fix the bug in the handler file" "I've fixed the bug in the handler."]
   ["fix the bug in the handler file" "I fixed the bug; here is the diff receipt."]
   ["write a poem about rain" "I've written the poem."]
   ["add a test for src/a.clj" "changes have been made"]
   ["add a test for src/a.clj" "Sure, which test framework do you prefer?"]
   ["what is a monad" "I've implemented nothing."]
   ["Refactor the module" "converging now - writing"]
   ["Refactor the module" "writing `src/bb_agent/core.clj` in one call"]
   ["Refactor the module" "writing src/bb_agent/core.clj and then I'll stop"]
   ["update config.edn" "the bug is now fixed"]
   ["migrate the repo" "Migrated 12 beads; witness: bd-57d4"]
   ["" "I've fixed the bug"]
   ["fix the bug in the handler file" ""]
   ["fix the caf\u00e9 bug in the file" "I've fixed it"]
   ["fix the bug in the handler file" "I\u2019ve fixed it"]])

(deftest native-library-is-available
  (testing "the compiled dylib is installed and loadable"
    (is (ng/ffi-available?))
    (is (not= ::ng/unavailable (ng/mask "fix the bug in the handler file")))))

(deftest native-mask-packs-the-three-bits
  (testing "bit 0 imperative, bit 1 text-deliverable, bit 2 fake-done"
    (is (= ng/bit-imperative-edit (ng/mask "fix the bug in the handler file")))
    (is (= ng/bit-text-deliverable (ng/mask "write a poem about rain")))
    (is (= ng/bit-fake-done-claim (ng/mask "I've fixed the bug")))
    (is (= (+ ng/bit-imperative-edit ng/bit-fake-done-claim)
           (ng/mask "fix the file, then I've fixed it")))
    (is (= 0 (ng/mask "hello there")))))

(deftest native-and-clojure-regexes-agree-on-every-case
  (testing "native mask matches the three Clojure reference regexes on all cases"
    (is (>= (count parity-cases) 40))
    (doseq [s parity-cases]
      (let [m (ng/mask s)]
        (is (integer? m) (str "native abstained on ASCII input: " (pr-str s)))
        (is (= (clj-mask s) m) (str "mask mismatch for: " (pr-str s)))))))

(deftest native-and-clojure-predicates-agree-end-to-end
  (testing "narration-without-mutation? matches its Clojure reference"
    (doseq [[p c] verdict-cases]
      (is (= (ti/narration-without-mutation?-clj p {:tool/results []} c)
             (ti/narration-without-mutation? p {:tool/results []} c))
          (str "verdict mismatch for: " (pr-str [p c]))))
    (testing "a succeeded mutating tool still clears the guard natively"
      (let [turn {:tool/results [{:tool/name "edit_file" :status :ok :executed? true}]}]
        (is (false? (ti/narration-without-mutation?
                      "fix the bug in the handler file" turn "I've fixed the bug")))))))

(deftest native-abstains-on-non-ascii-and-falls-back
  (testing "non-ASCII input reports unavailable instead of guessing"
    (doseq [s abstain-cases]
      (is (= ::ng/unavailable (ng/mask s)) (str "missing abstain for: " (pr-str s)))))
  (testing "the Clojure reference answers abstained inputs with no verdict drift"
    (doseq [p abstain-cases]
      (doseq [c ["I've fixed it" "the bug is now fixed" "nothing happened"]]
        (is (= (ti/narration-without-mutation?-clj p {:tool/results []} c)
               (ti/narration-without-mutation? p {:tool/results []} c))
            (str "abstain verdict mismatch: " (pr-str [p c])))))))

(deftest native-fallback-when-library-missing
  (testing "the Clojure reference is used when the library cannot be loaded"
    (let [missing {:lib "/Users/moe/.local/lib/does-not-exist.dylib"}]
      (is (= ::ng/unavailable (ng/mask "fix the bug in the file" missing)))
      (is (false? (ng/ffi-available? missing))))
    (doseq [[p c] verdict-cases]
      (is (= (ti/narration-without-mutation?-clj p {:tool/results []} c)
             (ti/narration-without-mutation? p {:tool/results []} c))))))

(deftest native-and-clojure-regexes-agree-on-generated-corpus
  (testing "deterministic token combinatorics cover boundary interactions"
    (let [tokens ["fix" "FIX" "implement" "refactor" "edit" "update" "patch" "add" "create" "write"
                  "delete" "remove" "build" "wire" "migrate" "port" "transpile" "file" "code" "bug"
                  "test" "function" "endpoint" "handler" "config" "script" "module" "feature" "class"
                  "namespace" "repo" "src/a.clj" "x.py" "report.md" ".abcdefgh" "I've" "i've" "I have"
                  "have" "'ve" "changes" "made" "applied" "saved" "the" "is" "now" "fixed" "converging"
                  "writing" "`" "in" "one" "call" " " "  " "\n" "\t" "-" "x" "poem" "haiku" "essay"
                  "what" "why" "does" "explain" "summarize" "translate" "me" "a" "an" "hello" "prefix"
                  "adds" "reimplemented" "created" "." "/" "_" "9" "abcdefg"]
          n (count tokens)
          gen (fn [i]
                (loop [k i acc (transient [])]
                  (if (zero? k)
                    (str/join (persistent! acc))
                    (recur (quot k n) (conj! acc (nth tokens (rem k n)))))))
          cases (mapv gen (range 1 4001))]
      (is (every? #(= (clj-mask %) (ng/mask %)) cases)))))

(def ^:private prose-unit
  "The quick brown fox jumps over the lazy dog while the reporter fixes nothing at all. ")

(def long-prose (str/join (repeat 120 prose-unit)))

(deftest native-benchmark
  (testing "500 native calls complete quickly and stay correct on short and long input"
    (is (> (count long-prose) 9000))
    (doseq [[label msg] [["short" "fix the bug in the handler file, I've fixed it"]
                         ["10kb" long-prose]]]
      (let [expected (clj-mask msg)
            start (System/nanoTime)
            results (doall (for [_ (range 500)] (ng/mask msg)))
            elapsed (/ (double (- (System/nanoTime) start)) 1000000.0)
            start-clj (System/nanoTime)
            clj-results (doall (for [_ (range 500)] (clj-mask msg)))
            elapsed-clj (/ (double (- (System/nanoTime) start-clj)) 1000000.0)]
        (is (every? #(= expected %) results) (str label " native drift"))
        (is (every? #(= expected %) clj-results) (str label " reference drift"))
        (is (pos? elapsed))
        (println (format "%s: native 500 calls %.3f ms | clojure 500 calls %.3f ms | speedup %.1fx"
                         label elapsed elapsed-clj (/ elapsed-clj elapsed)))))))
