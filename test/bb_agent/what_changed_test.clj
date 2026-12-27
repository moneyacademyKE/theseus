(ns bb-agent.what-changed-test
  "The changelog note must report the newest release, in plain words, and the
   boot announcement must fire exactly once per version — never again on a
   restart, and never at all when the version has not moved."
  (:require [babashka.fs :as fs]
            [bb-agent.what-changed :as wc]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def sample
  (str "# Changelog\n"
       "## Unreleased\n"
       "- not shipped yet, must never appear\n"
       "## v1.43.0 - 2026-12-04\n"
       "### Added — Bounded Schedule\n"
       "- A scheduled command can now be capped so a runaway loop stops itself.\n"
       "  - sub-bullet that is maintainer detail, not a point\n"
       "### Fixed\n"
       "- The daily digest no longer repeats itself after a restart.\n"
       "## v1.42.0 - 2026-11-30\n"
       "### Added\n"
       "- Older release that must not be the headline.\n"))

(deftest newest-release-wins
  (testing "an unreleased heading is skipped and the newest version leads"
    (let [found (wc/releases sample)]
      (is (= ["v1.43.0" "v1.42.0"] (mapv :version found)))
      (is (= "2026-12-04" (:date (wc/latest found))))
      (is (nil? (some #(= "Unreleased" (:version %)) found)))))
  (testing "an em dash or colon opens a maintainer essay, which is dropped"
    (let [text (str "## v2.0.0 - 2026-12-05\n"
                    "### Fixed\n"
                    "- The shell now refuses to leak secrets — the child process inherits a scrubbed env.\n"
                    "- A timeout is recorded: the exact deadline and the command that hit it.\n")]
      (is (= ["The shell now refuses to leak secrets"
              "A timeout is recorded: the exact deadline and the command that hit it."]
             (->> (wc/releases text) wc/latest wc/outline first :points))))))

(deftest render-is-plain-and-short
  (let [text (wc/render (wc/latest (wc/releases sample)))]
    (is (re-find #"^🆕 Theseus v1\.43\.0 \(2026-12-04\)" text))
    (is (re-find #"capped so a runaway loop stops" text))
    (is (re-find #"no longer repeats itself" text))
    (is (not (re-find #"Older release" text)) "a stale release never leaks in")
    (is (not (re-find #"sub-bullet" text)) "indented maintainer detail is dropped")
    (is (not (re-find #"not shipped yet" text)))
    (is (not (re-find #"[`*]" text)) "no markdown left for the reader to decode")
    (is (<= (count text) wc/max-total-chars))))

(deftest empty-release-says-so
  (let [text (wc/render {:version "v9.0.0" :date nil :lines ["### Fixed" "- Verified receipts: green"]})]
    (is (re-find #"v9\.0\.0" text))
    (is (re-find #"no user-visible changes" text))
    (is (not (re-find #"Verified receipts" text)))))

(deftest v2-report-keeps-feature-names-and-drops-maintainer-noise
  (let [release {:version "v2.0.0"
                 :date "2026-12-20"
                 :lines ["### Ultraflagship — The Living Babashka RDD Supercomputer (ADR 0201)"
                         "- **Babashka Runtime Upgrade (`v1.13.230` → `v1.13.232`, GraalVM `25.0.4` Substrate VM):** Unlocked native JDK 25 Virtual Threads and lossless multi-file edits."
                         "- **Engine 1 — Speculative Parallel `sci/fork` Universe Evaluator (`src/bb_agent/speculative.clj`, ADR 0201):** Forks up to 16 isolated Clojure universes and checks competing solutions before use."
                         "- **Engine 2 — Atomic Multi-File Structural AST Transactions (`src/bb_agent/ast_tx.clj`, ADR 0201):** Applies safe multi-file edits as one all-or-nothing change."
                         "- **Engine 3 — Warm Persistent SCI `bb_eval` (`src/bb_agent/warm_eval.clj`, ADR 0201):** Keeps a fast sandbox alive between calls."
                         "- **Engine 4 — Self-Healing Compaction Anchor Probe (`src/bb_agent/compression.clj`, ADR 0201):** Checks that important file changes survive compaction."
                         "### Tests & Chaos"
                         "- **Tests & Chaos:** Added deterministic probes (235/235)."
                         "### Verification"
                         "- `bb lint`: `{:errors 0, :warnings 0, :exit 0}`"
                         "- `bb test-roster`: `{:files 278, :never-run 0, :ghost 0, :exit 0}"]}
        report (wc/render release)]
    (is (re-find #"Highlights:" report))
    (is (re-find #"Babashka Runtime Upgrade" report))
    (is (re-find #"Speculative Parallel" report))
    (is (re-find #"Atomic Multi-File" report))
    (is (re-find #"Warm Persistent SCI" report))
    (is (re-find #"Self-Healing Compaction" report))
    (is (not (re-find #"Engine [1-4]" report)))
    (is (not (re-find #"src/|ADR 0201|Ultraflagship|bb lint|test-roster|235/235|Verification|deterministic probes" report)))
    (is (<= (count report) wc/max-total-chars))))

(deftest unheaded-and-mixed-releases
  (is (= [{:area "Highlights" :points ["Install video updates."]}
          {:area "Fixed" :points ["Test drive works."]}]
         (wc/outline {:lines ["- Install video updates. More detail."
                              "### Verification" "- Internal probe"
                              "### Fixed" "* Test drive works."]}))))

(deftest announces-once-per-version
  (let [dir (fs/create-temp-dir {:prefix "what-changed-"})
        changelog (str dir "/CHANGELOG.md")
        stamp (str dir "/stamp.edn")
        sent (atom [])]
    (spit changelog sample)
    (testing "first boot of a version produces exactly one note"
      (let [res (wc/maybe-announce! {:chat-id 7}
                                    (fn [chat text] (swap! sent conj [chat text]))
                                    {:path changelog :stamp-path stamp})]
        (is (= "v1.43.0" (:version res)))
        (is (= 1 (count @sent)))
        (is (= 7 (ffirst @sent)))))
    (testing "a second boot of the same version stays quiet"
      (is (nil? (wc/maybe-announce! {:chat-id 7}
                                    (fn [& _] (swap! sent conj :again))
                                    {:path changelog :stamp-path stamp})))
      (is (= 1 (count @sent))))
    (testing "nowhere to send means nothing is stamped, so it can retry"
      (is (nil? (wc/maybe-announce! {}
                                    (fn [& _] (is false "must not send"))
                                    {:path changelog
                                     :stamp-path (str dir "/other.edn")})))
      (is (not (fs/exists? (str dir "/other.edn")))))))

(deftest announces-to-the-real-config-shape
  ;; Regression: production config.edn has no :chat-id / :owner-chat-id /
  ;; :notify under :telegram — only :allowed-chat-ids. The resolver missed it,
  ;; so every boot silently returned nil and moe never got a note.
  (let [dir (fs/create-temp-dir)
        changelog (str dir "/CHANGELOG.md")
        stamp (str dir "/what-changed.edn")
        sent (atom [])]
    (spit changelog sample)
    (testing "allowed-chat-ids is enough to find the owner's chat"
      (let [res (wc/maybe-announce! {:allowed-chat-ids [1608111860 293040805]}
                                    (fn [chat text] (swap! sent conj [chat text]))
                                    {:path changelog :stamp-path stamp})]
        (is (= "v1.43.0" (:version res)))
        (is (= [[1608111860]] (map (comp vector first) @sent)))))
    (testing "an explicit :chat-id still wins over the allowed list"
      (let [other (str dir "/other.edn")
            sent2 (atom [])]
        (wc/maybe-announce! {:chat-id 42 :allowed-chat-ids [1608111860]}
                             (fn [chat _] (swap! sent2 conj chat))
                             {:path changelog :stamp-path other})
        (is (= [42] @sent2))))))

;; 2026-12-04 — the boot call site uses the 2-arity (no opts map). It must work
;; with the real stamp path; a destructured local named `stamp-path` used to
;; shadow the fn of the same name and NPE on every boot, so no note ever sent.
(deftest default-arity-uses-the-real-stamp-path
  (let [dir (fs/create-temp-dir {:prefix "what-changed-default-"})
        stamp (str dir "/what-changed.edn")
        changelog (str dir "/CHANGELOG.md")
        sent (atom [])]
    (spit changelog sample)
    (with-redefs [wc/stamp-path (fn [] stamp)
                  wc/changelog-path (fn [] changelog)]
      (testing "2-arity sends and stamps instead of throwing"
        (is (= {:version "v1.43.0"}
               (wc/maybe-announce! {:allowed-chat-ids [1608111860]}
                                   (fn [chat-id text]
                                     (swap! sent conj [chat-id text])))))
        (is (= 1 (count @sent)))
        (is (= 1608111860 (ffirst @sent)))
        (is (= "v1.43.0" (wc/last-announced stamp))))
      (testing "second boot of the same version stays quiet"
        (is (nil? (wc/maybe-announce! {:allowed-chat-ids [1608111860]}
                                      (fn [chat-id text]
                                        (swap! sent conj [chat-id text])))))
        (is (= 1 (count @sent)))))))

(deftest wave-prefixes-clojure-bang-fns-and-since-rollup
  (let [cl (str "## v2.55.0 - 2026-12-25\n"
                "### Added & Optimized — 23 Structural Improvements (ADR 0257)\n"
                "- **Wave 1 — Universal `(mtime, size)` EDN Cache (`atomic_io.clj`):** Added bounded `aio/read-edn-cached` across stores.\n"
                "- **Wave 2 — Supercharged Workflow Kit (`workflow_kit.clj`):** Added `verify-changed!` and `edit-and-verify!` helpers.\n"
                "## v2.52.0 - 2026-12-25\n"
                "### Added\n"
                "- **Unified `self-heal/heal!` Hygiene (`src/bb_agent/self_heal.clj`):** Wired stale-plan archiving and compaction.\n"
                "## v2.48.0 - 2026-12-25\n"
                "### Added\n"
                "- **Native CodeGraph (`src/bb_agent/code_graph.clj`, ADR 0249):** Built a native Clojure call graph.\n")
        found (wc/releases cl)
        v255 (wc/render (first found))
        v252 (wc/render (second found))
        v248 (wc/render (nth found 2))
        rollup (wc/render-since found "v2.48.0")]
    (is (str/includes? v255 "Universal (mtime, size) EDN Cache") "Wave 1 prefix is stripped without dropping description")
    (is (not (re-find #"• Wave 1\b" v255)) "never renders bare Wave 1 stub")
    (is (str/includes? v255 "and edit-and-verify! helpers.") "Clojure ! bang functions do not chop the sentence")
    (is (str/includes? v252 "Unified self-heal/heal! Hygiene") "self-heal/heal! does not truncate the bullet")
    (is (not (str/includes? v248 "*")) "no stray markdown asterisk after bold+code heading")
    (is (str/includes? rollup "v2.48.0 → v2.55.0 (2 releases"))
    (is (str/includes? rollup "v2.55.0"))
    (is (str/includes? rollup "v2.52.0"))
    (is (not (str/includes? rollup "• v2.48.0")))))

(deftest inline-code-asterisks-and-change-intelligence-summary
  (let [cl (str "## v2.103.0 - 2026-12-28\n"
                "### Added\n"
                "- **Test-Tree `:repl-gate` Exemption:** Exempted `(^|/)test/.*\\.clj$` while keeping `src/**/*.clj` gated.\n"
                "- **Second Highlight:** Added `0291-*.md` backfill.\n"
                "## v2.102.0 - 2026-12-28\n"
                "### Added\n"
                "- **Prior Release:** Baseline release.\n")
        found (wc/releases cl)
        ci (wc/change-intelligence found "v2.102.0")
        rollup (wc/render-since found "v2.102.0")]
    (is (= 1 (:release-count ci)))
    (is (= 2 (:total-highlights ci)))
    (is (str/includes? rollup "src/**/*.clj") "asterisks inside inline code globs survive")
    (is (str/includes? rollup "(+1 more)") "multi-highlight releases report remaining count")))

(deftest audit-docs-drift-catches-unindexed-adrs-broken-links-and-version-mismatch
  (let [dir (fs/create-temp-dir {:prefix "docs-drift-"})]
    (try
      (fs/create-dirs (fs/path dir "docs" "adr"))
      (fs/create-dirs (fs/path dir "src" "bb_agent"))
      (spit (str (fs/path dir "docs" "adr" "0001-one.md")) "# ADR 0001\n")
      (spit (str (fs/path dir "docs" "adr" "0002-two.md")) "# ADR 0002\n")
      (spit (str (fs/path dir "docs" "INDEX.md"))
            "- [ADR 0001](adr/0001-one.md)\n- [Ghost](adr/9999-missing.md)\n")
      (spit (str (fs/path dir "CHANGELOG.md"))
            "## v1.0.0 - 2026-12-25\n### Added\n- **Feature:** Real user-visible change description.\n")
      (spit (str (fs/path dir "src" "bb_agent" "version.clj")) "(ns bb-agent.version)\n(def v \"v0.9.9\")\n")
      (let [bad (wc/audit-docs-drift (str dir))]
        (is (true? (:applicable? bad)))
        (is (false? (:ok? bad)))
        (is (= ["0002-two.md"] (:unindexed-adrs bad)))
        (is (= ["adr/9999-missing.md"] (:broken-index-links bad)))
        (is (= {:version-clj "v0.9.9" :changelog "v1.0.0"} (:version-mismatch bad))))
      (spit (str (fs/path dir "docs" "INDEX.md"))
            "- [ADR 0001](adr/0001-one.md)\n- [ADR 0002](adr/0002-two.md)\n")
      (spit (str (fs/path dir "src" "bb_agent" "version.clj")) "(ns bb-agent.version)\n(def v \"v1.0.0\")\n")
      (let [good (wc/audit-docs-drift (str dir))]
        (is (true? (:ok? good)))
        (is (empty? (:unindexed-adrs good)))
        (is (empty? (:broken-index-links good)))
        (is (nil? (:version-mismatch good)))
        (is (empty? (:what-changed-stubs good))))
      (finally
        (fs/delete-tree dir)))))
