(ns bb-agent.blood-turn-guard-test
  "Parity between the native Blood inert-rejection classifier and the Clojure
   reference `bb-agent.doom-loop/inert-class-clj`, plus a 500-call benchmark.

   The corpus deliberately includes the traps that make this seam easy to get
   wrong: three needles are probed case-SENSITIVELY in the reference (`:script`,
   `requires :path`, `sh-argv`), the needle groups are ordered so the first hit
   wins (`delimiter` beats `unable to resolve`), and any non-ASCII byte must
   DEFER to the reference rather than guess."
  (:require [bb-agent.blood-turn-guard :as tg]
            [bb-agent.doom-loop :as dl]
            [clojure.test :refer [deftest is testing]]))

(def ^:private corpus
  [["Mismatched delimiter ']' at line 23, col 270" :syntax]
   ["Unclosed '(' opened at line 17, col 1" :syntax]
   ["Workflow parse failed at line 1, col 1: duplicate key" :syntax]
   ["unexpected token near '}'" :syntax]
   ["EOF while reading, starting at line 3" :syntax]
   ["DELIMITER MISMATCH IN FORM" :syntax]
   ["run_workflow requires a non-empty script body" :script-shape]
   ["Missing key :script in tool args" :script-shape]
   ["MISSING KEY :SCRIPT IN ARGS" :inert]
   ["sandbox denies direct call to slurp" :sandbox]
   ["refused: unsafe path outside the workspace" :sandbox]
   ["forbidden direct call to System/exit" :sandbox]
   ["the tool is locked in read-only mode" :codemode]
   ["MODE-FENCE: shell is fenced by :tools/mode" :codemode]
   ["edit_file requires :path, :old and :new" :edit-shape]
   ["EDIT REQUIRES :PATH ENTRIES" :inert]
   ["pass an argv vector, not a hand-quoted line" :argv]
   ["use (sh-argv [\"bb\" \"lint\"]) instead" :argv]
   ["ARGV ORDER IS WRONG" :argv]
   ["Unable to resolve symbol: args/e1" :eval]
   ["No matching method for this class" :eval]
   ["cannot call nil as a function" :eval]
   ["Could not find namespace bb-agent.nom" :eval]
   ["Wrong number of arguments (3) for fn/2" :eval]
   ["" :inert]
   ["   " :inert]
   ["Shell command failed (exit 1)" :inert]
   ["Tests failed: fail=25 error=0" :inert]
   ["Telegram plan card upsert failed: request timeout" :inert]
   ["a plain message with no known shape" :inert]
   ["Unclosed '(' and unable to resolve symbol" :syntax]
   ["sandbox denies: requires a non-empty script" :script-shape]
   ["requires :path inside the argv entry" :edit-shape]
   ["pass :script and an argv vector" :script-shape]
   ["unsafe path plus an unclosed bracket" :syntax]
   ["locked in a mode and it cannot call that" :codemode]
   ["unable to resolve, but no delimiter problem" :syntax]
   ["I couldn\u2019t resolve the symbol" :defer]
   ["naive error with an em dash \u2014 here" :defer]])

(defn- ref-class
  "The pure-Clojure oracle, called the way `observe-results` calls it."
  [msg]
  (#'dl/inert-class-clj {:error/message msg :stderr ""}))

(defn- wired-class [msg]
  (#'dl/inert-class {:error/message msg :stderr ""}))

(deftest native-library-is-installed
  (is (true? (tg/ffi-available?)) "libblood_turn_guard.dylib must be installed")
  (is (keyword? (tg/inert-class-native "Unclosed '(' at line 1"))))

(deftest parity-with-the-clojure-reference
  (is (>= (count corpus) 25) "parity corpus must stay at or above 25 rows")
  (testing "every corpus row matches the shipped reference exactly"
    (doseq [[msg expected] corpus]
      (if (= expected :defer)
        (is (= tg/unavailable (tg/inert-class-native msg))
            (str "scanner must defer on non-ascii: " (pr-str msg)))
        (do (is (= (ref-class msg) expected)
                (str "clojure reference drifted on: " (pr-str msg)))
            (is (= (tg/inert-class-native msg) expected)
                (str "native class drifted on: " (pr-str msg)))))))
  (testing "native and reference agree on every row the scanner answers"
    (doseq [[msg _] corpus
      :when (not= tg/unavailable (tg/inert-class-native msg))]
      (is (= (tg/inert-class-native msg) (ref-class msg))
          (str "parity break on: " (pr-str msg))))))

(deftest wired-inert-class-dispatches-to-native
  (doseq [[msg _] corpus]
    (is (= (wired-class msg) (ref-class msg))
        (str "wired entry point drifted on: " (pr-str msg)))))

(deftest non-ascii-defers-but-the-wired-path-still-answers
  (let [msg "I couldn\u2019t resolve the symbol"]
    (is (= tg/unavailable (tg/inert-class-native msg))
        "the scanner refuses to guess about Unicode case folding")
    (is (not= tg/unavailable (wired-class msg))
        "::unavailable is itself a keyword, so the wired path must not hand it
         back as a class - that was the second real defect found")
    (is (= (ref-class msg) (wired-class msg))
        "the fallback answers whatever the reference answers")))

(deftest empty-input-is-not-syntax
  ;; 0 is a live class code (:syntax), so an empty-input shortcut would mislabel
  ;; the message. Guarded here because it was the first real defect found.
  (is (= :inert (tg/inert-class-native "")))
  (is (= :inert (tg/inert-class-native nil)))
  (is (= :inert (wired-class ""))))

(deftest native-class-feeds-the-inert-fuse
  (let [res {:tool/name "run_workflow" :status :error :executed? false :tool-calls 0
             :error/message "Unclosed '(' opened at line 17"}
        rounds (loop [t (dl/new-tracker) n 0 out []]
                 (if (>= n 7)
                   out
                   (let [r (dl/observe-results t [res])]
                     (recur (:tracker r) (inc n)
                            (conj out [(:verdict r) (:failure-key r)])))))]
    (is (= :ok (first (first rounds))) "first rejection only records the streak")
    (is (= :nudge (first (second rounds))))
    (is (= :trip (first (nth rounds 5))) "inert fuse trips on the 6th identical rejection")
    (is (= "run_workflow:inert:syntax" (second (nth rounds 5)))
        "the streak key names the class the native scanner returned")))

(deftest fallback-shape-when-the-library-is-missing
  (is (= tg/unavailable (tg/class-code-native "delimiter" {:lib "/nonexistent/libblood_turn_guard.dylib"})))
  (is (= tg/unavailable (tg/inert-class-native "delimiter" {:lib "/nonexistent/x.dylib"})))
  (is (false? (tg/ffi-available? {:lib "/nonexistent/x.dylib"}))))

(deftest resolve-lib-precedence
  (is (= "/opt/x.dylib" (tg/resolve-lib {:lib "/opt/x.dylib"} {"BLOOD_TURN_GUARD_LIB" "/env/x.dylib"})))
  (is (= "/env/x.dylib" (tg/resolve-lib {} {"BLOOD_TURN_GUARD_LIB" "/env/x.dylib"})))
  (is (= tg/default-lib (tg/resolve-lib {} {}))))

(deftest class-code-map-is-exhaustive
  (is (= {0 :syntax 1 :script-shape 2 :sandbox 3 :codemode
          4 :edit-shape 5 :argv 6 :eval 7 :inert}
         (into (sorted-map) tg/code->class)))
  (is (not (contains? tg/code->class 63)) "code 63 is the deferral signal, not a class"))

(deftest benchmark-500-calls
  (let [msg (str "Workflow parse failed at line 23, col 270: Mismatched delimiter ']' "
                 "- expected ')' to close '(' opened at line 17; the body belongs in :script")
        n 500
        _ (dotimes [_ 50] (tg/inert-class-native msg))
        t0 (System/nanoTime)
        _ (dotimes [_ n] (tg/inert-class-native msg))
        native-us (/ (double (- (System/nanoTime) t0)) 1000.0)
        t1 (System/nanoTime)
        _ (dotimes [_ n] (ref-class msg))
        clj-us (/ (double (- (System/nanoTime) t1)) 1000.0)]
    (println (format "[bench] %d native calls = %.1f us (%.2f us/call); clojure = %.1f us (%.2f us/call); speedup %.2fx"
                     n native-us (/ native-us n) clj-us (/ clj-us n) (/ clj-us native-us)))
    (is (pos? native-us))
    (is (pos? clj-us))))
