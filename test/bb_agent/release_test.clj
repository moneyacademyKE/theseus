(ns bb-agent.release-test
  "V6 pins (bk-5e88): the changelog promotion is the release's soul —
   Unreleased must be present and must become the dated section."
  (:require [clojure.string :as str]
            [bb-agent.commit-gate :as cg]
            [bb-agent.release :as release]
            [clojure.test :refer [deftest is testing]]))

(deftest promote-changelog-test
  (testing "Unreleased becomes the dated section; no section = refuse"
    (let [cl "# Changelog\n\n## Unreleased\n\n### Added\n\n- thing\n\n## v0.9.0 - 2026-09-09\n"]
      (is (str/includes? (release/promote-changelog cl "v1.0.0" "2026-09-10")
                         "## v1.0.0 - 2026-09-10"))
      (is (str/includes? (release/promote-changelog cl "v1.0.0" "2026-09-10")
                         "### Added"))
      (is (not (str/includes? (release/promote-changelog cl "v1.0.0" "2026-09-10")
                              "## Unreleased"))))
    (is (nil? (release/promote-changelog "# Changelog\n\n## v0.9.0\n" "v1.0.0" "2026-09-10"))
        "a release without notes is refused")))

(deftest promote-changelog-anchors-on-the-heading-line
  (testing "an inline mention of ## Unreleased is not a section"
    (let [cl (str "# Changelog\n\n## v2.129.0 - 2026-12-29\n\n### Added\n"
                  "- **`bb release`**: promotes `## Unreleased` in the changelog and tags.\n")]
      (is (nil? (release/promote-changelog cl "v2.131.0" "2026-12-31")))
      (is (not (release/unreleased? cl)))))
  (testing "a real heading is promoted, and only the heading"
    (let [cl (str "# Changelog\n\n## Unreleased\n\n### Fixed\n\n- thing\n\n"
                  "## v2.129.0 - 2026-12-29\n\n- prose mentioning `## Unreleased` stays\n")
          out (release/promote-changelog cl "v2.131.0" "2026-12-31")]
      (is (str/starts-with? out "# Changelog\n\n## v2.131.0 - 2026-12-31\n"))
      (is (str/includes? out "- prose mentioning `## Unreleased` stays")))))

;; bd-3faa — the release commit must cite a bead id, or opt out explicitly.
;; Six release commits (c88f3419..8d3605e6) carried hand-added bead ids
;; because the tool committed the bare message "release vX.Y.Z" and the
;; witness gate vetoed it for citing no bead id.

(def ^:private red-witness
  {:witness (str "RED: 3 failures / 12 assertions on the unfixed code; "
                 "replayed against the unfixed tree: 3 failures")})

(deftest the-bare-release-message-is-vetoed-by-the-gate
  (testing "the message bb release used to commit is what the gate refuses"
    (let [v (cg/witness-gate "release v2.184.0" {} ["src/bb_agent/version.clj"])]
      (is (= :veto (:verdict v)))
      (is (str/includes? (str (:detail v)) "bead id")))))

(deftest a-bead-citing-release-message-passes-the-witness-gate
  (testing "the message bb release would commit passes the gate that vetoed it"
    (let [msg (release/release-message "v2.184.0" {:bead "bd-3faa"})
          beads {"bd-3faa" (assoc red-witness :id "bd-3faa")}
          v (cg/witness-gate msg beads ["src/bb_agent/version.clj"])]
      (is (= :pass (:verdict v)) (str "gate detail: " (:detail v))))))

(deftest an-unknown-bead-id-is-refused
  (testing "a bead that is not in the ledger is refused, never committed"
    (let [resolve (requiring-resolve 'bb-agent.release/resolve-release)
          r (resolve "v2.184.0" ["--bead" "bd-nope"] {"bd-3faa" red-witness})]
      (is (nil? (:message r)))
      (is (str/includes? (str (:error r)) "bd-nope")))))

(deftest neither-flag-is-refused
  (testing "no --bead and no --non-fix: refuse with the usage note"
    (let [resolve (requiring-resolve 'bb-agent.release/resolve-release)
          r (resolve "v2.184.0" [] {})]
      (is (nil? (:message r)))
      (is (str/includes? (str (:error r)) "Usage:")))))

(deftest non-fix-appends-the-typed-opt-out-trailer
  (testing "--non-fix carries the gate's own trailer, on its own line"
    (let [msg (release/release-message "v2.184.0" {:non-fix? true})]
      (is (re-find #"(?m)^\s*Commit-Gate-Opt-Out:\s*non-fix\s*$" msg))
      (is (= :pass (:verdict (cg/witness-gate msg {} ["src/bb_agent/version.clj"])))))))

(deftest the-dry-run-plan-prints-the-exact-message
  (testing "the plan shows the message the release would commit"
    (let [resolve (requiring-resolve 'bb-agent.release/resolve-release)
          r (resolve "v2.184.0" ["--bead" "bd-3faa"] {"bd-3faa" red-witness})
          lines (release/plan "v2.184.0" r)]
      (is (some #(str/includes? % "release v2.184.0 (bd-3faa)") lines)))))
