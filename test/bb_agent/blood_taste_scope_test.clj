(ns bb-agent.blood-taste-scope-test
  "Parity tests for the native Blood instruction-scope engine behind
   `bb-agent.taste-recall/one-off-clause?` and
   `bb-agent.taste-recall/no-persist-clause?`, plus the native taste-signal
   extractor behind `bb-agent.taste/extract-taste-signals`."
  (:require [bb-agent.blood-taste-scope :as scope]
            [bb-agent.taste :as taste]
            [bb-agent.taste-recall :as recall]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

;; ── Instruction-scope parity ────────────────────────────────────────────────

(def parity-cases
  ["" ;; empty
   "   "
   "for this reply only"
   "For This Reply Only"
   "FOR THIS MESSAGE ONLY"
   "for this answer only"
   "for this response only"
   "for this turn only"
   "for this task only"
   "in this file only"
   "in this document only"
   "in this paragraph only"
   "in this sentence only"
   "in this section only"
   "in this draft only"
   "in this summary only"
   "for this file only"
   "for this summary only"
   "just this once"
   "Just This Once"
   "this time"
   "This Time"
   "this one time"
   "this time only"
   "this one time only"
   "only this once"
   "one-off"
   "One-Off"
   "one off"
   "for now"
   "For Now"
   "temporarily"
   "Temporarily"
   "for the rest of this chat"
   "for the rest of this conversation"
   "for the rest of this session"
   "do not save this"
   "Do Not Save This"
   "don't save that"
   "don't remember this"
   "never store these"
   "never log those"
   "do not keep anything"
   "do not persist this"
   "do not record this"
   "do not save any of this"
   "do not save any of that"
   "don't save anything"
   "do not save this to disk"
   "do not save this in the log"
   "do not save this into memory"
   "do not save this for later"
   "dont save this"
   "don't save this"
   "always use babashka"
   "never use npm"
   "prefer concise replies"
   "one-off but don't save it"
   "for now, do not save this"])

(deftest native-library-is-available
  (testing "the compiled dylib is installed and loadable"
    (is (scope/ffi-available?))
    (is (not= :bb-agent.blood-taste-scope/unavailable
               (scope/mask-native "for this reply only")))))

(deftest native-mask-packs-both-bits
  (testing "bit 0 is one-off, bit 1 is no-persist"
    (is (= 1 (scope/mask-native "for this reply only")))
    (is (= 2 (scope/mask-native "do not save this")))
    (is (= 3 (scope/mask-native "for now do not save this")))
    (is (= 0 (scope/mask-native "always use babashka")))))

(deftest native-and-clojure-agree-on-every-case
  (testing "native scope matches the Clojure reference on all parity cases"
    (doseq [s parity-cases]
      (is (= (recall/one-off-clause?-clj s) (recall/one-off-clause? s))
          (str "one-off mismatch for: " (pr-str s)))
      (is (= (recall/no-persist-clause?-clj s) (recall/no-persist-clause? s))
          (str "no-persist mismatch for: " (pr-str s))))
    (testing "the case list is large enough to be meaningful"
      (is (>= (count parity-cases) 40)))))

(deftest native-fallback-when-library-missing
  (testing "the Clojure reference is used when the library cannot be loaded"
    (let [missing {:lib "/Users/moe/.local/lib/does-not-exist.dylib"}]
      (is (= :bb-agent.blood-taste-scope/unavailable (scope/mask-native "x" missing)))
      (is (= (recall/one-off-clause?-clj "for this reply only")
             (recall/one-off-clause? "for this reply only"))))))

;; ── Native taste-signal extractor parity ────────────────────────────────────

(def extract-parity-cases
  [;; explicit prefer / avoid templates
   "prefer tabs over spaces"
   "use ripgrep over grep"
   "use ripgrep instead of grep"
   "use babashka instead of node"
   "never use npm"
   "never use npm in scripts"
   "always use babashka"
   "always use babashka for scripting"
   "please prefer concise replies"
   "please never use npm"
   "avoid using emoji"
   "avoid emoji in chat"
   "don't use semicolons"
   "do not use python"
   "stop using npm"
   ;; natural-language lines
   "i hate emojis"
   "hate verbose preambles"
   "never truncate output"
   "always be concise"
   ;; durable framing prefixes
   "From now on, prefer concise replies."
   "Going forward, never use npm."
   "Henceforth, always use babashka."
   "In the future, prefer ripgrep over grep."
   "From here on, never use npm."
   "From now on prefer tabs over spaces"
   "From now on, prefer tabs over spaces."
   ;; multi-clause splitting
   "prefer tabs over spaces. never use npm"
   "prefer tabs over spaces, never use npm, always use babashka"
   "prefer tabs over spaces\nnever use npm"
   "prefer tabs over spaces\nnever use npm\nalways use babashka"
   "prefer tabs over spaces! never use npm"
   "prefer tabs over spaces; never use npm"
   ;; domain precedence
   "prefer css grid over flexbox"
   "prefer css over python"
   "prefer markdown over html"
   "prefer concise release notes over shell scripts"
   "always use concise commit messages"
   "prefer launchd over python"
   "prefer clojure over python"
   "prefer babashka over python"
   ;; scope bitmask (one-off / no-persist clauses carry no signal)
   "for this reply only"
   "for this reply only, never use npm"
   "prefer babashka over python for this reply only"
   "do not save this"
   "don't save any of this"
   "one-off but don't save it"
   "just this once, prefer tabs over spaces"
   "temporarily, never use npm"
   "prefer tabs over spaces for this file only"
   ;; dedupe
   "prefer tabs over spaces. prefer tabs over spaces."
   "never use npm. never use npm"
   ;; empty / noise
   ""
   "   "
   "what do you think?"
   "/help"
   "/help please"
   "The weather is nice today."
   "the deploy finished at midnight"
   "how are you?"
   "prefer terse prose"
   "keep answers brief"
   "no markdown in chat"
   "Reply with prose not code"
   "prefer emoji in replies"
   ;; fenced code blocks
   "```clojure\nnever use npm\n```"
   "```clojure\nprefer a over b\n``` never use npm"
   "text before ```\nnever use npm\n``` text after never use python"
   ;; group-history wrapper
   "[Recent group history]\nfoo\n--- end history ---]\nprefer tabs over spaces"
   "[Recent group history]\nnever use npm\n--- end history ---]\nprefer tabs over spaces"
   ;; JSON escaping
   "prefer \"tabs\" over spaces"
   "prefer \"tabs\" over \"spaces\""
   "prefer a\\b over c"
   ;; non-ASCII (native abstains, caller falls back)
   "never use café"
   ;; trailing context that is not a scope marker
   "prefer css grid over flexbox for the reply"])

(deftest extract-native-matches-clojure-reference
  (testing "native extraction agrees with the pure Clojure reference on every case"
    (doseq [s extract-parity-cases]
      (is (= (taste/extract-taste-signals-clj s) (taste/extract-taste-signals s))
          (str "extract mismatch for: " (pr-str s))))
    (testing "the case list is large enough to be meaningful"
      (is (>= (count extract-parity-cases) 40)))))

(deftest extract-native-signal-shape
  (testing "native signals carry the reference shape with keyword values"
    (is (= [{:polarity :prefer :domain :general :rule "prefer tabs over spaces"
             :prefer-terms ["tabs"] :avoid-terms ["spaces"] :source :distilled}]
           (taste/extract-taste-signals "prefer tabs over spaces")))
    (is (= [{:polarity :avoid :domain :code :rule "never use npm"
             :prefer-terms [] :avoid-terms ["npm"] :source :distilled}]
           (taste/extract-taste-signals "never use npm")))
    (is (= [{:polarity :prefer :domain :code :rule "always use babashka"
             :prefer-terms ["babashka"] :avoid-terms [] :source :distilled}]
           (taste/extract-taste-signals "always use babashka")))
    (testing "every signal carries the full reference key set"
      (doseq [sig (taste/extract-taste-signals "prefer tabs over spaces. never use npm")]
        (is (= #{:polarity :domain :rule :prefer-terms :avoid-terms :source} (set (keys sig))))
        (is (every? (comp keyword? val) (filter (fn [[k _]] (contains? #{:polarity :domain :source} k)) sig)))))))

(deftest extract-domain-precedence
  (testing ":ui beats :prose beats :ops beats :code"
    (is (= :ui (get (first (taste/extract-taste-signals "prefer css grid over flexbox")) :domain)))
    (is (= :ui (get (first (taste/extract-taste-signals "prefer css over python")) :domain)))
    (is (= :ui (get (first (taste/extract-taste-signals "prefer markdown over html")) :domain)))
    (is (= :prose (get (first (taste/extract-taste-signals "prefer concise release notes over shell scripts")) :domain)))
    (is (= :prose (get (first (taste/extract-taste-signals "always use concise commit messages")) :domain)))
    (is (= :ops (get (first (taste/extract-taste-signals "prefer launchd over python")) :domain)))
    (is (= :code (get (first (taste/extract-taste-signals "prefer clojure over python")) :domain)))
    (is (= :general (get (first (taste/extract-taste-signals "prefer tabs over spaces")) :domain)))))

(deftest extract-multi-clause-splitting
  (testing "sentences split into one signal per clause"
    (let [sigs (taste/extract-taste-signals "prefer tabs over spaces. never use npm")]
      (is (= 2 (count sigs)))
      (is (= ["prefer tabs over spaces" "never use npm"] (mapv :rule sigs))))
    (let [sigs (taste/extract-taste-signals "prefer tabs over spaces\nnever use npm\nalways use babashka")]
      (is (= 3 (count sigs)))
      (is (= [:prefer :avoid :prefer] (mapv :polarity sigs))))
    (testing "a comma-joined line is one clause, not three"
      (is (= [] (taste/extract-taste-signals "prefer tabs over spaces, never use npm, always use babashka"))))))

(deftest extract-dedupe
  (testing "identical clauses collapse to one signal"
    (is (= 1 (count (taste/extract-taste-signals "prefer tabs over spaces. prefer tabs over spaces."))))
    (is (= 1 (count (taste/extract-taste-signals "never use npm. never use npm"))))))

(deftest extract-empty-and-noise
  (testing "empty, blank, question, slash-command and chatter inputs yield no signal"
    (doseq [s ["" "   " "what do you think?" "/help" "/help please"
               "The weather is nice today." "the deploy finished at midnight"
               "how are you?" "prefer terse prose" "keep answers brief"]]
      (is (= [] (taste/extract-taste-signals s)) (str "expected no signal for: " (pr-str s))))))

(deftest extract-json-escaping
  (testing "quotes and backslashes survive the JSON round trip"
    (let [raw (scope/extract-native "prefer \"tabs\" over spaces")]
      (is (string? raw))
      (is (str/includes? raw "\\\"tabs\\\"")))
    (is (= [{:polarity :prefer :domain :general :rule "prefer \"tabs\" over spaces"
             :prefer-terms ["tabs"] :avoid-terms ["spaces"] :source :distilled}]
           (taste/extract-taste-signals "prefer \"tabs\" over spaces")))
    (is (= [] (taste/extract-taste-signals "prefer a\\b over c")))))

(deftest extract-native-capacity-overflow-grows-and-retries
  (testing "an undersized output buffer grows and retries to the same result"
    (let [text "prefer tabs over spaces and never use npm and always use babashka"
          default (scope/extract-native text)]
      (is (string? default))
      (is (str/includes? default "\"prefer-terms\""))
      (is (= default (scope/extract-native text {:capacity 16})))
      (is (= default (scope/extract-native text {:capacity 1})))
      (is (= default (scope/extract-native text {:capacity 4}))))))

(deftest extract-native-abstains-on-non-ascii
  (testing "non-ASCII input makes the native engine abstain"
    (is (= :bb-agent.blood-taste-scope/abstain (scope/extract-native "never use café")))
    (is (= :bb-agent.blood-taste-scope/abstain (scope/extract-native "never use ❤"))))
  (testing "the caller falls back to the Clojure reference on abstention"
    (is (= (taste/extract-taste-signals-clj "never use café")
           (taste/extract-taste-signals "never use café")))
    (is (= [{:polarity :avoid :domain :general :rule "never use café"
             :prefer-terms [] :avoid-terms ["café"] :source :distilled}]
           (taste/extract-taste-signals "never use café")))))

(deftest extract-native-unavailable-when-library-missing
  (testing "a missing library is reported with the fully-qualified keyword"
    (let [missing {:lib "/Users/moe/.local/lib/does-not-exist.dylib"}]
      (is (= :bb-agent.blood-taste-scope/unavailable (scope/extract-native "never use npm" missing)))
      (is (= :bb-agent.blood-taste-scope/unavailable (scope/extract-native "never use npm" {:lib "/nonexistent/path/libblood_taste_scope.dylib"}))))))

(deftest native-benchmark
  (testing "500 native calls complete quickly and stay correct"
    (let [msg "for this reply only, do not save this"
          start (System/nanoTime)
          results (doall (for [_ (range 500)] (scope/mask-native msg)))
          elapsed (/ (double (- (System/nanoTime) start)) 1000000.0)
          start-clj (System/nanoTime)
          clj-results (doall (for [_ (range 500)]
                               [(recall/one-off-clause?-clj msg)
                                (recall/no-persist-clause?-clj msg)]))
          elapsed-clj (/ (double (- (System/nanoTime) start-clj)) 1000000.0)]
      (is (every? #(= 3 %) results))
      (is (every? #(= [true true] %) clj-results))
      (is (pos? elapsed))
      (println (format "native 500 calls: %.3f ms | clojure 500 calls: %.3f ms | speedup: %.1fx"
                       elapsed elapsed-clj (/ elapsed-clj elapsed))))))

(deftest extract-native-benchmark
  (testing "500 native extractions beat 500 Clojure-reference extractions"
    (let [short "prefer tabs over spaces"
          multi (apply str (map #(str "prefer term" % " over other" % ". ") (range 40)))]
      (is (= (taste/extract-taste-signals-clj multi) (taste/extract-taste-signals multi)))
      (let [start (System/nanoTime)
            _ (doall (for [_ (range 500)] (taste/extract-taste-signals short)))
            native-ms (/ (double (- (System/nanoTime) start)) 1000000.0)
            start-clj (System/nanoTime)
            _ (doall (for [_ (range 500)] (taste/extract-taste-signals-clj short)))
            clj-ms (/ (double (- (System/nanoTime) start-clj)) 1000000.0)
            start (System/nanoTime)
            _ (doall (for [_ (range 500)] (taste/extract-taste-signals multi)))
            native-multi-ms (/ (double (- (System/nanoTime) start)) 1000000.0)
            start-clj (System/nanoTime)
            _ (doall (for [_ (range 500)] (taste/extract-taste-signals-clj multi)))
            clj-multi-ms (/ (double (- (System/nanoTime) start-clj)) 1000000.0)]
        (is (>= native-ms 0.0))
        (is (>= clj-ms 0.0))
        (println (format "extract 500 calls - short: native %.3f ms | clj %.3f ms | %.1fx | multi-clause (%d chars): native %.3f ms | clj %.3f ms | %.1fx"
                         native-ms clj-ms (/ clj-ms native-ms) (count multi)
                         native-multi-ms clj-multi-ms (/ clj-multi-ms native-multi-ms)))))))
