(ns bb-agent.blood-tg-html-test
  (:require [bb-agent.blood-tg-html :as blood-tg-html]
            [bb-agent.telegram-rich :as tr]
            [bb-agent.test-support :as sup]
            [clojure.test :refer [deftest is testing]]))

(deftest resolve-lib-precedence-test
  (is (= "/custom/libblood_tg_html.dylib"
         (blood-tg-html/resolve-lib {:lib "/custom/libblood_tg_html.dylib"}
                                    {"BLOOD_TG_HTML_LIB" "/env/libblood_tg_html.dylib"})))
  (is (= "/env/libblood_tg_html.dylib"
         (blood-tg-html/resolve-lib {} {"BLOOD_TG_HTML_LIB" "/env/libblood_tg_html.dylib"})))
  (is (= blood-tg-html/default-lib
         (blood-tg-html/resolve-lib {} {})))
  (is (= blood-tg-html/default-lib
         (blood-tg-html/resolve-lib {:lib "   "} {"BLOOD_TG_HTML_LIB" ""})))
  (is (false? (blood-tg-html/ffi-available? {:lib "/nonexistent/libblood_tg_html.dylib"})))
  (is (false? (blood-tg-html/ffi-available? {:no-ffi? true}))))

(deftest graceful-fallback-when-lib-missing-test
  (is (nil? (blood-tg-html/to-html "**hi**" {:lib "/nonexistent/libblood_tg_html.dylib"})))
  (is (nil? (blood-tg-html/to-html "**hi**" {:no-ffi? true})))
  (with-redefs [blood-tg-html/ffi-available? (constantly false)]
    (is (= "<b>hi</b>" (tr/to-html "**hi**")))
    (is (nil? (tr/to-html nil)))))

(def ^:private parity-corpus
  [;; 1-5: Empty, whitespace, newlines, CRLF
   ""
   "\n"
   "\n\n\n"
   "plain text without markdown"
   "line 1\r\nline 2\r\nline 3\r\n"
   ;; 6-8: HTML escaping
   "& < > \" '"
   "1 < 2 && 3 > 1"
   "<script>alert('xss')</script>"
   ;; 9-14: Fenced code blocks (including protection from inline formatting & edge cases)
   "```clj\n(+ 1 2)\n```"
   "```python\n**not bold** & <tag>\n*not italic*\n```"
   "```\nline 1\nline 2\n\n```"
   "```foo```"
   "```a```b```"
   "before\n```sh\necho $HOME\n```\nafter **bold**"
   ;; 15-20: GFM tables (unpiped, piped, alignment, uneven cols, unicode, 1-col non-table)
   "a | b\n--- | ---\n1 | 2"
   "| a | b |\n| --- | --- |\n| 1 | 2 |"
   "Name | Score | Note\n:--- | :---: | ---:\nAlice | 100 | **raw**\nBob | 7 | <ok>"
   "k | v\n-- | --\nonly-header-and-one"
   "| a |\n| --- |\n| 1 |"
   "col1 | col2\n--- | ---\n日本語 | 🚀\nfoo | bar"
   ;; 21-24: Inline code (and protection)
   "`inline code`"
   "run `bb test` and `**not bold** <x>` now"
   "empty `` backticks and `one` and `two`"
   "unclosed `backtick\non next line`"
   ;; 25-31: Headings (levels 1-6, level 7 non-heading, trailing hashes, blank lines)
   "# H1"
   "## H2 ##"
   "###### H6 ###  "
   "####### not a heading"
   "# Heading with **bold** and *italic*"
   "# a\n\n\n### b"
   "#   \nnext"
   ;; 32-35: Blockquotes (single, multi-line, no-space, mixed with inline)
   "> single quote"
   "> line 1\n> line 2\nplain\n> line 3"
   ">no space\n> with space"
   "> **bold** and `code` and [link](https://example.com)"
   ;; 36-41: Bold, italic, strikethrough, nested/degenerate delimiters
   "**bold** and *italic* and ~~strike~~"
   "***foo***"
   "****"
   "*****"
   "~~~~"
   "~~~~~"
   ;; 42-46: Links (valid, brackets in label, invalid space in url, multiple)
   "[Theseus](https://example.com/theseus)"
   "[a [b](https://x.com)"
   "[a](bad url) [b](https://ok.example/path?a=1&b=2)"
   "See [one](https://1.test) and [two](https://2.test)."
   "[empty]() and [](https://empty-label.test)"
   ;; 47-48: Unicode & full realistic mixed message
   "こんにちは **世界** 🚀 `コード` ~~旧~~ [リンク](https://example.jp/🚀)"
   (str "# Deploy Report\n\n"
        "> Status: **green** (all 42 checks passed)\n"
        "> Branch: `main` <v1.180.0>\n\n"
        "Service | Latency | Status\n"
        "--- | ---: | :---:\n"
        "api | 12ms | OK\n"
        "worker | 34ms | OK\n\n"
        "```bash\ncurl -s https://example.com/health?a=1&b=2\n```\n\n"
        "Notes: *fast*, ~~slow~~, see [runbook](https://example.com/runbook).")])

(deftest live-native-parity-and-edge-cases-test
  (sup/live (blood-tg-html/ffi-available?)
    (testing "nil and empty handling"
      (is (nil? (blood-tg-html/to-html nil)))
      (is (nil? (tr/to-html nil)))
      (is (= "" (blood-tg-html/to-html "")))
      (is (= "" (tr/to-html ""))))

    (testing "100% byte-for-byte parity across 48 diverse markdown cases"
      (is (>= (count parity-corpus) 30))
      (doseq [sample parity-corpus]
        (let [expected (tr/to-html-clj sample)
              native (blood-tg-html/to-html sample)
              wired (tr/to-html sample)]
          (is (= expected native)
              (str "native parity mismatch for: " (pr-str sample)))
          (is (= expected wired)
              (str "wired telegram-rich/to-html mismatch for: " (pr-str sample))))))

    (testing "overflow grow-and-retry with tiny initial :capacity 16"
      (let [doc (last parity-corpus)
            expected (tr/to-html-clj doc)
            actual (blood-tg-html/to-html doc {:capacity 16})]
        (is (> (count expected) 16))
        (is (= expected actual))))

    (testing "~20 KB realistic markdown benchmark: native Blood FFI vs pure-Clojure"
      (let [section (str "## Section Summary\n\n"
                         "> Telemetry update for **cluster-west** (`prod-01`) with <ok> & nominal load.\n"
                         "> Latency remains *well below* ~~500ms~~ budget.\n\n"
                         "Component | P50 | P99 | Owner\n"
                         "--- | ---: | ---: | ---\n"
                         "ingress | 4ms | 19ms | @net\n"
                         "router | 2ms | 11ms | @core\n"
                         "storage | 9ms | 42ms | @db\n\n"
                         "```clojure\n"
                         "(defn health-check [{:keys [host port]}]\n"
                         "  {:ok true :url (str \"https://\" host \":\" port \"/health?a=1&b=2\")})\n"
                         "```\n\n"
                         "Details in [dashboard](https://metrics.example.com/west?tab=p99&env=prod) "
                         "and `bb doctor --json`.\n\n")
            doc-20k (apply str (repeat 42 section))
            expected (tr/to-html-clj doc-20k)
            actual (blood-tg-html/to-html doc-20k)]
        (is (>= (count doc-20k) 18000))
        (is (= expected actual))
        ;; Warm up both paths
        (dotimes [_ 5]
          (blood-tg-html/to-html doc-20k)
          (tr/to-html-clj doc-20k))
        (let [iters 30
              t0 (System/nanoTime)
              _ (dotimes [_ iters] (blood-tg-html/to-html doc-20k))
              ffi-ms (/ (- (System/nanoTime) t0) 1e6)
              t1 (System/nanoTime)
              _ (dotimes [_ iters] (tr/to-html-clj doc-20k))
              clj-ms (/ (- (System/nanoTime) t1) 1e6)]
          (println (format "blood_tg_html ~%dKB markdown (%dx): FFI=%.2fms (%.3fms/call) vs CLJ=%.2fms (%.3fms/call) -> %.2fx speedup"
                           (quot (count doc-20k) 1024)
                           iters ffi-ms (/ ffi-ms iters)
                           clj-ms (/ clj-ms iters)
                           (/ clj-ms (max 0.001 ffi-ms))))
          (is (pos? ffi-ms)))))))
