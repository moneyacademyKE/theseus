(ns bb-agent.rsi-backlog-2-test
  "Red/Green TDD suite for the remaining 2 high-utility RSI backlog specs:
   1. 2026-12-09-unlisted-file-gate: `bb knowledge tiers` emits NEW-FORBIDDEN <path> + exit 1
   2. 2026-12-04-kernel-boundary: `bb-agent.kernel-boundary` audits kernel->extension requires"
  (:require [babashka.fs :as fs]
            [bb-agent.kernel-boundary :as kb]
            [bb-agent.knowledge :as k]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

;; 1. Unlisted-forbidden gate (2026-12-09-unlisted-file-gate-spec.txt)

(deftest tiers-new-forbidden-gate-test
  (testing "an unbaselined :forbidden path emits NEW-FORBIDDEN and forces exit 1 without rewriting baseline"
    (let [home (str (fs/create-temp-dir {:prefix "theseus-new-forb-"}))]
      (try
        (fs/create-dirs (fs/path home "brain"))
        (let [rules (fs/path home "brain/approval-baseline.edn")
              cfg (fs/path home "config.edn")
              new-law (fs/path home "brain/new-law.edn")
              _ (spit (str rules) "{:approval-baseline true}\n")
              _ (spit (str cfg) "{:config true}\n")
              _ (spit (str new-law) "{:law :strict}\n")
              sha1 (k/sha256-file (str rules))
              sha2 (k/sha256-file (str cfg))
              baseline (str (fs/path home "brain/tier-baseline.edn"))
              baseline-body (pr-str {sha1 "brain/approval-baseline.edn"
                                     sha2 "config.edn"})
              _ (spit baseline baseline-body)]
          ;; Baseline clean under normal protection-tiers -> PRISTINE, exit 0
          (let [out-clean (binding [k/*tiers-baseline* baseline]
                            (with-out-str (is (= 0 (k/-main ["tiers" home])))))]
            (is (str/includes? out-clean "PRISTINE"))
            (is (not (str/includes? out-clean "NEW-FORBIDDEN"))))
          ;; Add a new :forbidden path missing from baseline -> NEW-FORBIDDEN + exit 1
          (with-redefs [k/protection-tiers
                        (update k/protection-tiers :forbidden conj "brain/new-law.edn")]
            (let [audit (binding [k/*tiers-baseline* baseline]
                          (k/tiers-baseline-audit home))
                  exit-code (atom nil)
                  out (binding [k/*tiers-baseline* baseline]
                        (with-out-str
                          (reset! exit-code (k/-main ["tiers" home]))))]
              (is (= ["brain/new-law.edn"] (:new-forbidden audit)))
              (is (= 1 @exit-code))
              (is (str/includes? out "NEW-FORBIDDEN brain/new-law.edn"))
              (is (= baseline-body (slurp baseline))
                  "tiers gate is report-only and must never rewrite tier-baseline.edn"))))
        (finally
          (fs/delete-tree (fs/path home)))))))

;; 2. Kernel/extension boundary audit (2026-12-04-kernel-boundary-spec.txt)

(deftest kernel-boundary-audit-test
  (testing "flags kernel->extension requires, allows kernel->kernel and extension->kernel"
    (let [root (str (fs/create-temp-dir {:prefix "theseus-kb-"}))]
      (try
        (fs/create-dirs (fs/path root "src" "bb_agent"))
        ;; Violation: kernel (config) requiring extension (telegram)
        (spit (str (fs/path root "src" "bb_agent" "config.clj"))
              "(ns bb-agent.config\n  (:require [bb-agent.platform :as p]\n            [bb-agent.telegram :as tg]))\n")
        ;; Clean: kernel requiring kernel
        (spit (str (fs/path root "src" "bb_agent" "platform.clj"))
              "(ns bb-agent.platform\n  (:require [clojure.string :as str]))\n")
        ;; Clean: extension requiring kernel
        (spit (str (fs/path root "src" "bb_agent" "telegram.clj"))
              "(ns bb-agent.telegram\n  (:require [bb-agent.config :as config]))\n")
        ;; Violation via prefix-list syntax: kernel requiring extension
        (spit (str (fs/path root "src" "bb_agent" "session.clj"))
              "(ns bb-agent.session\n  (:require [bb-agent [web :as web]]))\n")
        (let [res (kb/audit root)
              pairs (set (map (juxt :from :to) (:violations res)))
              report (kb/format-report res)]
          (is (= 4 (:scanned res)))
          (is (= #{['bb-agent.config 'bb-agent.telegram]
                   ['bb-agent.session 'bb-agent.web]}
                 pairs))
          (is (str/includes? report "VIOLATION"))
          (is (str/includes? report "bb-agent.config -> bb-agent.telegram"))
          (is (str/includes? report "Report only — nothing was edited."))
          (let [exit-code (atom nil)
                _ (with-out-str (reset! exit-code (kb/-main [root])))]
            (is (= 0 @exit-code))))
        (finally
          (fs/delete-tree (fs/path root)))))))
