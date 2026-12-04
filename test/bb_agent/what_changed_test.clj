(ns bb-agent.what-changed-test
  "The changelog note must report the newest release, in plain words, and the
   boot announcement must fire exactly once per version — never again on a
   restart, and never at all when the version has not moved."
  (:require [babashka.fs :as fs]
            [bb-agent.what-changed :as wc]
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
