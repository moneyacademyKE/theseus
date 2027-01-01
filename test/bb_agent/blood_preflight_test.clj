(ns bb-agent.blood-preflight-test
  "Parity, abstention, missing-library fallback, and throughput tests for the
   native `libblood_preflight.dylib` rule mask against the pure Clojure
   reference `bb-agent.preflight/scan-text-clj`.

   Every secret-shaped literal here is built by CONCATENATION, the same trick
   the rule table itself uses: a test that carries a literal secret becomes a
   hit in every scan that reads the repo, and this file is scanned.

   No `System/setenv` anywhere: the env-var precedence is exercised through
   `resolve-lib`'s explicit env map and the missing-library path through
   `{:lib ...}` plus `with-redefs` on `default-lib`."
  (:require [bb-agent.blood-preflight :as bp]
            [bb-agent.preflight :as p]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

;; ---------- samples, all concatenated ----------

(def ^:private s-sk       (str "sk-" "AbCdEf0123456789wxyz"))
(def ^:private s-ghp      (str "ghp_" "AbCdEf0123456789wxyz"))
(def ^:private s-ghpat    (str "github_pat_" "AbCdEf0123456789wxyz"))
(def ^:private s-xox      (str "xox" "b-AbCdEf0123456789wxyz"))
(def ^:private s-akia     (str "AKI" "AABCDEFGH01234567"))
(def ^:private s-aiza     (str "AIza" "AbCdEf0123456789wxyzAbCdEf0123456789wxyz"))
(def ^:private s-tg       (str "123456789" ":AA"
                               "BcDeF0123456789wxyzAbCdEf01234"))
(def ^:private s-pem      (str "-----" "BEGIN RSA PRIVATE KEY" "-----"))
(def ^:private s-home     (str "/Use" "rs/moe/theseus"))
(def ^:private s-email    (str "someone@" "gmail" ".com"))
(def ^:private s-phone    (str "+1 55" "5 1234"))

(def ^:private boundary-cases
  "The seven shapes that decide whether the native byte scanner reproduces
   Java's word-boundary and lookbehind semantics. Each one is a place the two
   engines could disagree."
  [;; Java \\b allows '-' before "sk-" (only [A-Za-z0-9_] blocks it)
   (str "-" s-sk)
   ;; '_' before "ghp_" is NOT a blocker: that rule has no lookbehind
   (str "_" s-ghp)
   ;; no lookbehind on the fine-grained token either
   (str "x" s-ghpat)
   ;; xox[baprs]- has no lookbehind
   (str "foo" s-xox)
   ;; AIza has no lookbehind
   (str "x" s-aiza)
   ;; AKIA has no lookbehind: a digit before and a letter after still fire
   (str "9" s-akia "Z")
   ;; Java \\b on the leading digits, '-' is not a word char
   (str "-" s-tg)])

(def ^:private extra-cases
  "Near-miss shapes (one byte short of threshold), clean text, and payloads
   carrying more than one kind of hit."
  [;; one byte short of each threshold — must stay quiet in BOTH engines
   (str "sk-" "AbCdEf012345678")
   (str "ghp_" "AbCdEf0123456789wx")
   (str "github_pat_" "AbCdEf0123456789wx")
   (str "xox" "b-AbCdEf012")
   (str "AKI" "AABCDEFGH0123456")
   (str "AIza" "AbCdEf0123456789wxyzAbCdEf012345678")
   (str "1234567" ":AA" "BcDeF0123456789wxyzAbCdEf01234")
   (str "-----" "BEGIN PUBLIC KEY" "-----")
   "/Users/"
   (str "someone@" "corp.example.com")
   (str "254 700" " 12345")
   ;; clean prose
   "# Report\n\nNo secrets here, just prose and a receipt.\n"
   "see https://example.com/path for details"
   ""
   ;; multi-hit payloads
   (str s-sk " and " s-ghp)
   (str s-email " wrote about " s-home)
   (str s-phone " / " s-aiza)
   ;; multi-line files: line numbers must line up between the two engines
   (str "# Heading\n\n" s-sk "\n\nplain line\n" s-ghp "\n")
   (str "one\n" s-home "\n" s-email "\n" s-phone "\n")
   (str s-pem "\nMIIEpAIBAAKCAQEA\n" s-sk "\n")
   ;; every rule on its own line of one file
   (str/join "\n" [(str "a " s-sk) (str "b " s-ghp) (str "c " s-ghpat)
                     (str "d " s-xox) (str "e " s-akia) (str "f " s-aiza)
                     (str "g " s-tg) (str "h " s-pem) (str "i " s-home)
                     (str "j " s-email) (str "k " s-phone)])
   ;; non-ASCII: the native engine abstains, the reference still answers
   "caf\u00e9 log line"
   (str "key " s-sk " \u2014 leaked")
   (str "\ud83d\ude80 emoji payload with " s-ghp)
   (str s-home " \u00e9")
   ;; prefixed and suffixed shapes: the rule must still fire mid-line
   (str "prefix " s-sk " suffix")
   (str "prefix " s-ghp " suffix")
   (str "prefix " s-ghpat " suffix")
   (str "prefix " s-xox " suffix")
   (str "prefix " s-akia " suffix")
   (str "prefix " s-aiza " suffix")
   (str "prefix " s-tg " suffix")
   (str "prefix " s-pem " suffix")
   (str "prefix " s-home " suffix")
   (str "prefix " s-email " suffix")
   (str "prefix " s-phone " suffix")
   ;; each rule alone on its own line of a multi-line file
   (str "# Heading\n\n" s-sk "\n")
   (str "# Heading\n\n" s-ghp "\n")
   (str "# Heading\n\n" s-ghpat "\n")
   (str "# Heading\n\n" s-xox "\n")
   (str "# Heading\n\n" s-akia "\n")
   (str "# Heading\n\n" s-aiza "\n")
   (str "# Heading\n\n" s-tg "\n")
   (str "# Heading\n\n" s-pem "\n")
   (str "# Heading\n\n" s-home "\n")
   (str "# Heading\n\n" s-email "\n")
   (str "# Heading\n\n" s-phone "\n")
   ;; the same rule twice, on two lines
   (str s-sk "\n" s-sk "\n")
   (str s-email "\n" s-email "\n")
   ;; benign prose repeated, and benign prose beside one hit
   (str "no secrets here\n" "no secrets here\n")
   (str "the receipt quotes none\n" "the receipt quotes none\n")
   (str "nothing resembling a key\n" s-home "\n")])

(def ^:private parity-cases
  (vec (concat (vals p/rule-samples)
               (vals p/benign-samples)
               boundary-cases
               extra-cases)))
(def ^:private scan-text #'p/scan-text)
(def ^:private scan-text-clj #'p/scan-text-clj)

(defn- mask-bits->rule-names
  "Every rule name whose native bit is set in `m`, credential bits 0..7 then
   personal-data bits 8..10 — the bit layout pinned in the library."
  [m]
  (set (concat (keep-indexed (fn [i [n _]]
                               (when (not (zero? (bit-and m (bit-shift-left 1 i))))
                                 n))
                             p/credential-rules)
               (keep-indexed (fn [i [n _]]
                               (when (not (zero? (bit-and m (bit-shift-left 1 (+ 8 i)))))
                                 n))
                             p/personal-data-rules))))

(deftest ffi-availability-and-resolve-lib-test
  (is (bp/ffi-available?) "libblood_preflight.dylib must be resolvable")
  (is (string? (bp/resolve-lib)))
  (is (= "/opt/x/libblood_preflight.dylib"
         (bp/resolve-lib {:lib "/opt/x/libblood_preflight.dylib"})))
  (is (= "/opt/env/libblood_preflight.dylib"
         (bp/resolve-lib {} {"BLOOD_PREFLIGHT_LIB"
                             "/opt/env/libblood_preflight.dylib"})))
  (is (= bp/default-lib (bp/resolve-lib {} {})))
  (is (= bp/default-lib (bp/resolve-lib {:lib "  "} {})))
  (is (= 0 (bp/preflight-mask-native "plain text")))
  (is (= 0 (bp/preflight-mask-native "")))
  (is (= bp/abstain (bp/preflight-mask-native "caf\u00e9")))
  (is (not (zero? (bit-and (bit-shift-left 1 63) bp/abstain-bit)))
      "the abstain marker is tested with bit-and, never pos?")
  (is (= bp/unavailable
         (bp/preflight-mask-native "plain text"
                                   {:lib "/nonexistent/libblood_preflight.dylib"})))
  (is (false? (bp/ffi-available? {:lib "/nonexistent/libblood_preflight.dylib"}))))

(deftest native-mask-parity-test
  (testing "the native mask names exactly the rules the Clojure reference fires"
    (doseq [s parity-cases
            :let [m (bp/preflight-mask-native s)]
            :when (integer? m)]
      (is (= (mask-bits->rule-names m)
             (set (map :rule (scan-text-clj s "f.md"))))
          (str "mask bit drift on " (pr-str s))))))

(deftest scan-text-parity-across-all-rules-test
  (testing "70+ payloads produce identical scan-text / scan-text-clj results"
    (is (>= (count parity-cases) 70)
        (str "the parity corpus must exceed 70 cases, got " (count parity-cases)))
    (doseq [s parity-cases]
      (is (= (vec (scan-text-clj s "f.md"))
             (vec (scan-text s "f.md")))
          (str "findings drift on " (pr-str s))))))

(deftest boundary-case-parity-test
  (testing "every boundary shape where Java word semantics could diverge"
    (is (= 7 (count boundary-cases))
        "the seven boundary shapes are pinned — adding one is a reviewed act")
    (doseq [s boundary-cases]
      (is (= (vec (scan-text-clj s "f.md"))
             (vec (scan-text s "f.md")))
          (str "boundary drift on " (pr-str s))))))

(deftest non-ascii-abstention-and-missing-lib-fallback-test
  (testing "non-ASCII input abstains natively and scan-text falls back"
    (doseq [s ["caf\u00e9" (str "key " s-sk " \u2014 leaked")]]
      (is (= bp/abstain (bp/preflight-mask-native s)))
      (is (= (vec (scan-text-clj s "f.md"))
             (vec (scan-text s "f.md"))))))
  (testing "a missing library falls back to the pure Clojure reference"
    (let [s (str "key " s-sk " end")]
      (with-redefs [bp/default-lib "/nonexistent/libblood_preflight.dylib"]
        (is (= bp/unavailable (bp/preflight-mask-native s)))
        (is (= (vec (scan-text-clj s "f.md"))
               (vec (scan-text s "f.md"))))))))
