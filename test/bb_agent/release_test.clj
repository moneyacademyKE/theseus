(ns bb-agent.release-test
  "V6 pins (bk-5e88): the changelog promotion is the release's soul —
   Unreleased must be present and must become the dated section."
  (:require [clojure.string :as str]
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
