(ns bb-agent.blood-policy-secrets-test
  "Parity, abstention, missing-library fallback, and throughput tests for the
   native `libblood_policy_secrets.dylib` secret-detector mask against the pure
   Clojure reference (`bb-agent.policy/scan-secrets-clj`)."
  (:require [bb-agent.blood-policy-secrets :as bp]
            [bb-agent.policy :as policy]
            [clojure.test :refer [deftest is testing]]))

(def ^:private parity-cases
  "Outbound payloads covering all 10 secret detectors, their negative
   lookbehind/lookahead boundaries, placeholder passwords, local hosts,
   URL-only clean text, and multi-secret payloads."
  [;; detector 0: openai / anthropic
   "key sk-abcdefghij0123456789abcd end"
   "xsk-abcdefghij0123456789abcd"
   "sk-abcdefghij0123456789abc"
   "sk-ant-abcdefghijkl"
   "sk-ant-abcdefg"
   "sk-ant-token1234567890"
   "export OPENAI_API_KEY=sk-proj-abcdefghij0123456789abcd"
   "prefixsk-abcdefghij0123456789abcd"
   ;; detector 1: github
   "token ghp_abcdefghij0123456789"
   "gho_abcdefghij0123456789"
   "ghu_abcdefghij0123456789"
   "ghs_abcdefghij0123456789"
   "ghr_abcdefghij0123456789"
   "ghp_abcdefghij012345678"
   "xghp_abcdefghij0123456789"
   "gha_abcdefghij0123456789"
   "GHP_abcdefghij0123456789"
   ;; detector 2: aws
   "AKIAIOSFODNN7EXAMPLE"
   "AKIAIOSFODNN7EXAMPLE trail"
   "XAKIAIOSFODNN7EXAMPLE"
   "AKIAIOSFODNN7EXAMPL"
   "AKIAIOSFODNN7EXAMPLEX"
   "akiaiosfodnn7example"
   "AKIAIOSFODNN7EXAMPL9"
   ;; detector 3: stripe
   "sk_live_abcdefghij0123456789"
   "sk_test_abcdefghij0123456789"
   "rk_live_abcdefghij0123456789"
   "rk_test_abcdefghij0123456789"
   "sk_live_abcdefghij012345"
   "xsk_live_abcdefghij0123456789"
   "pk_live_abcdefghij0123456789"
   "sk_live_abcdefghij012345678"
   ;; detector 4: slack
   "xoxb-123456789012-abcdefgh"
   "xoxa-123456789012-abcdefgh"
   "xoxp-123456789012-abcdefgh"
   "xoxr-123456789012-abcdefgh"
   "xoxs-123456789012-abcdefgh"
   "xoxb-12345678901"
   "xxoxb-123456789012-abcdefgh"
   "xoxz-123456789012-abcdefgh"
   ;; detector 5: pem
   "-----BEGIN RSA PRIVATE KEY-----"
   "-----BEGIN PRIVATE KEY-----"
   "-----BEGIN OPENSSH PRIVATE KEY-----"
   "-----BEGIN EC PRIVATEKEY-----"
   "-----BEGIN PUBLIC KEY-----"
   "-----BEGIN CERTIFICATE-----"
   "-----BEGIN\tPRIVATE\tKEY-----"
   "x-----BEGIN RSA PRIVATE KEY-----"
   ;; detector 6: jwt
   "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTYifQ.abc1234567890"
   "aeyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTYifQ.abc1234567890"
   "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTYifQ.abc12345678"
   "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTYifQ.ab-1234567890"
   "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTYifQ.abc12345678_"
   ;; detector 7: google
   "AIzaSyD-abcdefghijklmnopqrstuvwxyz012345"
   "XAIzaSyD-abcdefghijklmnopqrstuvwxyz012345"
   "AIzaSyD-abcdefghijklmnopqrstuvwxyz01234"
   "AIzaSyD-abcdefghijklmnopqrstuvwxyz012345X"
   ;; detector 8: telegram
   "123456789:AAabcdefghijklmnopqrstuvwxyz0123456"
   "1234567:AAabcdefghijklmnopqrstuvwxyz0123456"
   "1234567890:AAabcdefghijklmnopqrstuvwxyz0123456"
   "123456789012:AAabcdefghijklmnopqrstuvwxyz0123456"
   "x123456789:AAabcdefghijklmnopqrstuvwxyz0123456"
   "123456789:AAabcdefghijklmnopqrstuvwxyz012345"
   "123456789:AAabcdefghijklmnopqrstuvwxyz0123456X"
   ;; detector 9: database url credential
   "postgres://user:supersecretpass@db.example.com/mydb"
   "postgresql://user:supersecretpass@db.example.com:5432/mydb"
   "mysql://root:hunter2pass@db.prod.internal:3306/app"
   "mongodb://user:supersecretpass@cluster0.example.net/db"
   "mongodb+srv://user:supersecretpass@cluster0.example.net/db"
   "redis://user:supersecretpass@cache.example.com:6379"
   "rediss://user:supersecretpass@cache.example.com:6379"
   "amqp://user:supersecretpass@mq.example.com:5672/vhost"
   "POSTGRES://user:supersecretpass@db.example.com/mydb"
   "Postgres://user:supersecretpass@db.example.com/mydb"
   "postgres://user:short@db.example.com/mydb"
   "postgres://user:supersecretpass@localhost/mydb"
   "postgres://user:supersecretpass@localhost:5432/mydb"
   "postgres://user:supersecretpass@127.0.0.1/mydb"
   "postgres://user:supersecretpass@[::1]/mydb"
   "postgres://user:password@db.example.com/mydb"
   "postgres://user:changeme@db.example.com/mydb"
   "postgres://user:example@db.example.com/mydb"
   "postgres://user:secret@db.example.com/mydb"
   "postgres://user:your-password@db.example.com/mydb"
   "postgres://user:your_password@db.example.com/mydb"
   "postgres://:supersecretpass@db.example.com/mydb"
   "xpostgres://user:supersecretpass@db.example.com/mydb"
   "postgres:/user:supersecretpass@db.example.com/mydb"
   "postgres://user:supersecretpass@/mydb"
   ;; clean / URL-only text
   "https://example.com/path"
   "see https://example.com/a and https://example.com/b?x=1 for details"
   "git clone https://github.com/org/repo.git"
   "plain build log line without credentials 12345"
   ""
   ;; multi-secret payloads
   "sk-abcdefghij0123456789abcd and AKIAIOSFODNN7EXAMPLE"
   "ghp_abcdefghij0123456789 + postgres://user:supersecretpass@db.example.com/mydb"
   "-----BEGIN RSA PRIVATE KEY-----\nAKIAIOSFODNN7EXAMPLE\n123456789:AAabcdefghijklmnopqrstuvwxyz0123456"
   ;; non-ASCII (native abstains, Clojure reference answers)
   "caf\u00e9 log line"
   "key sk-abcdefghij0123456789abcd \u2014 leaked"
   "postgres://user:supersecretpass@db.example.com/mydb \u00e9"
   "\ud83d\ude80 emoji payload with AKIAIOSFODNN7EXAMPLE"])

(defn- probe-mask
  "Native mask for `s`, as a long or the abstain/unavailable keyword."
  [s]
  (bp/secret-mask-native s))

(deftest native-ffi-availability-test
  (is (bp/ffi-available?) "libblood_policy_secrets.dylib must be resolvable")
  (is (string? (bp/resolve-lib)))
  (is (= "/opt/x/libblood_policy_secrets.dylib"
         (bp/resolve-lib {:lib "/opt/x/libblood_policy_secrets.dylib"})))
  (is (= "/opt/env/libblood_policy_secrets.dylib"
         (bp/resolve-lib {} {"BLOOD_POLICY_SECRETS_LIB" "/opt/env/libblood_policy_secrets.dylib"})))
  (is (= bp/default-lib (bp/resolve-lib {} {})))
  (is (integer? (probe-mask "plain text")))
  (is (= 0 (probe-mask "plain text")))
  (is (= bp/abstain (probe-mask "caf\u00e9")))
  (is (not (zero? (bit-and (bit-shift-left 1 63) bp/abstain-bit)))))

(deftest mask-bit-parity-with-clojure-reference-test
  (testing "native mask bits agree with which detectors the Clojure reference fires"
    (let [det->bit [[:openai-or-anthropic-key bp/bit-openai]
                    [:github-token bp/bit-github]
                    [:aws-access-key bp/bit-aws]
                    [:stripe-secret bp/bit-stripe]
                    [:slack-token bp/bit-slack]
                    [:pem-private-key bp/bit-pem]
                    [:jwt-token bp/bit-jwt]
                    [:google-api-key bp/bit-google]
                    [:telegram-bot-token bp/bit-telegram]
                    [:database-url-credential bp/bit-dburl]]]
      (doseq [s parity-cases
              :let [m (probe-mask s)]
              :when (integer? m)]
        (let [kinds (set (map :kind (:findings (policy/scan-secrets-clj s))))]
          (doseq [[kind bit] det->bit]
            (is (= (contains? kinds kind)
                   (not (zero? (bit-and m bit))))
                (str "bit mismatch for " kind " on " (pr-str s)))))))))

(deftest scan-secrets-parity-across-all-detectors-test
  (testing "70+ payloads produce identical scan-secrets / scan-secrets-clj results"
    (is (>= (count parity-cases) 70))
    (doseq [s parity-cases]
      (let [native (policy/scan-secrets s)
            ref (policy/scan-secrets-clj s)]
        (is (= (:findings ref) (:findings native))
            (str "findings drift on " (pr-str s)))
        (is (= (:blocked? ref) (:blocked? native))
            (str "blocked? drift on " (pr-str s)))
        (is (= (:redacted ref) (:redacted native))
            (str "redacted drift on " (pr-str s)))))))

(deftest scan-secrets-allowlist-parity-test
  (let [cases [["key sk-abcdefghij0123456789abcd end" ["sk-abcdefghij0123456789abcd"]]
               ["AKIAIOSFODNN7EXAMPLE" ["AKIAIOSFODNN7EXAMPLE"]]
               ["ghp_abcdefghij0123456789 + AKIAIOSFODNN7EXAMPLE" ["ghp_abcdefghij0123456789"]]
               ["postgres://user:supersecretpass@db.example.com/mydb"
                ["postgres://user:supersecretpass@db.example.com/mydb"]]
               ["-----BEGIN RSA PRIVATE KEY-----" ["-----BEGIN RSA PRIVATE KEY-----"]]
               ["123456789:AAabcdefghijklmnopqrstuvwxyz0123456"
                ["123456789:AAabcdefghijklmnopqrstuvwxyz0123456"]]
               ["caf\u00e9 key sk-abcdefghij0123456789abcd" ["sk-abcdefghij0123456789abcd"]]
               ["plain text https://example.com" []]]]
    (doseq [[s allowlist] cases]
      (let [opts {:allowlist allowlist}
            native (policy/scan-secrets s opts)
            ref (policy/scan-secrets-clj s opts)]
        (is (= ref native) (str "allowlist drift on " (pr-str s)))))))

(deftest clean-url-text-is-identical-and-zero-regex-test
  (testing "URL-only https text: native zero mask returns the input instance"
    (doseq [s ["https://example.com/path"
               "see https://example.com/a and https://example.com/b?x=1 for details"
               "git clone https://github.com/org/repo.git"
               (apply str (repeat 200 "https://example.com/p/123 " ))]]
      (let [r (policy/scan-secrets s)]
        (is (false? (:blocked? r)))
        (is (empty? (:findings r)))
        (is (identical? s (:redacted r))
            "zero-mask fast path must return the exact input String instance")))))

(deftest non-ascii-abstention-and-missing-lib-fallback-test
  (testing "non-ASCII input abstains natively and falls back to the Clojure scanner"
    (let [s "caf\u00e9 key sk-abcdefghij0123456789abcd"]
      (is (= bp/abstain (probe-mask s)))
      (is (= (policy/scan-secrets-clj s) (policy/scan-secrets s)))))
  (testing "missing library reports unavailable and scan-secrets falls back"
    (is (= bp/unavailable
           (bp/secret-mask-native "sk-abcdefghij0123456789abcd"
                                  {:lib "/nonexistent/libblood_policy_secrets.dylib"})))
    (is (false? (bp/ffi-available? {:lib "/nonexistent/libblood_policy_secrets.dylib"})))
    (let [s "key sk-abcdefghij0123456789abcd end"]
      (with-redefs [bp/default-lib "/nonexistent/libblood_policy_secrets.dylib"]
        (is (= bp/unavailable (bp/secret-mask-native s)))
        (is (= (policy/scan-secrets-clj s) (policy/scan-secrets s)))))))

(defn- bench [f s n]
  (dotimes [_ 50] (f s))
  (let [t0 (System/nanoTime)]
    (dotimes [_ n] (f s))
    (/ (double (- (System/nanoTime) t0)) n 1000.0)))

(defn- kb-text
  "~10 KB payload of `unit` fragments."
  [unit]
  (let [n (max 1 (quot 10000 (count unit)))]
    (apply str (repeat n unit))))

(deftest scan-secrets-native-throughput-benchmark-test
  (let [url-clean (kb-text "see https://example.com/path/123 for details ")
        with-secret (str (kb-text "plain log line without credentials 12345 ")
                         " postgres://user:supersecretpass@db.example.com/mydb ")
        short-url "https://example.com/a/b?x=1 and more text 1234567890"
        n 500
        nat-clean (bench policy/scan-secrets url-clean n)
        clj-clean (bench policy/scan-secrets-clj url-clean n)
        nat-secret (bench policy/scan-secrets with-secret n)
        clj-secret (bench policy/scan-secrets-clj with-secret n)
        nat-short (bench policy/scan-secrets short-url n)
        clj-short (bench policy/scan-secrets-clj short-url n)]
    (println "scan-secrets 10KB url-clean: native" (format "%.2f" nat-clean) "us  clj"
             (format "%.2f" clj-clean) "us  speedup" (format "%.2fx" (/ (double clj-clean) nat-clean)))
    (println "scan-secrets 10KB with-secret: native" (format "%.2f" nat-secret) "us  clj"
             (format "%.2f" clj-secret) "us  speedup" (format "%.2fx" (/ (double clj-secret) nat-secret)))
    (println "scan-secrets 60B  short-url: native" (format "%.2f" nat-short) "us  clj"
             (format "%.2f" clj-short) "us  speedup" (format "%.2fx" (/ (double clj-short) nat-short)))
    (is (= (policy/scan-secrets-clj url-clean) (policy/scan-secrets url-clean)))
    (is (= (policy/scan-secrets-clj with-secret) (policy/scan-secrets with-secret)))
    (is (= (policy/scan-secrets-clj short-url) (policy/scan-secrets short-url)))
    (is (pos? nat-clean))
    (is (pos? clj-clean))))
