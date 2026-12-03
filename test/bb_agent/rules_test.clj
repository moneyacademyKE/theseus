(ns bb-agent.rules-test
  "Red/green TDD tests for v1.22.0 Glob-Scoped Repo Rules & Direction Enforcer."
  (:require [babashka.fs :as fs]
            [bb-agent.rules :as rules]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- tmp-dir [tag]
  (let [d (str (fs/temp-dir) "/theseus-rules-test-" tag "-" (random-uuid))]
    (fs/create-dirs d)
    d))

(deftest parses-mdc-frontmatter-and-scopes-by-globs
  (let [raw "---\ndescription: Web UI anti-slop rules\nglobs:\n  - web/**/*.js\n  - web/**/*.css\nalwaysApply: false\npriority: 90\nforbid:\n  - innerHTML\n---\nNever use innerHTML in DOM code."
        parsed (rules/parse-rule-file "ui.mdc" raw)]
    (is (= "Web UI anti-slop rules" (:description parsed)))
    (is (= ["web/**/*.js" "web/**/*.css"] (:globs parsed)))
    (is (false? (:always-apply? parsed)))
    (is (= 90 (:priority parsed)))
    (is (= ["innerHTML"] (:forbid parsed)))
    (is (str/includes? (:body parsed) "Never use innerHTML"))))

(deftest discovers-hierarchical-and-glob-scoped-rules-and-budgets-tokens
  (let [ws (tmp-dir "rules")]
    (fs/create-dirs (fs/path ws ".theseus" "rules"))
    (fs/create-dirs (fs/path ws ".cursor" "rules"))
    (fs/create-dirs (fs/path ws "web" "js"))
    (fs/create-dirs (fs/path ws "src" "bb_agent"))
    (spit (str (fs/path ws "DESIGN.md")) "# Design\nZero innerHTML. Keep modules cohesive.\n")
    (spit (str (fs/path ws "web" "AGENTS.md")) "Web subtree guideline: DOM helpers only.\n")
    (spit (str (fs/path ws ".theseus" "rules" "clojure.mdc"))
          "---\ndescription: Clojure discipline\nglobs: src/**/*.clj\npriority: 80\n---\nKeep fns under 50 lines.\n")
    (spit (str (fs/path ws ".cursor" "rules" "web.mdc"))
          "---\ndescription: Web rules\nglobs:\n  - web/**/*.js\nalwaysApply: false\npriority: 95\nforbid:\n  - innerHTML\n---\nUse createElement only.\n")
    (spit (str (fs/path ws ".theseus" "rules" "global.md"))
          "---\nalwaysApply: true\npriority: 100\n---\nZero new dependencies.\n")
    (testing "selecting rules for web/js/app.js excludes src/**/*.clj"
      (let [selected (rules/rules-for-files ws ["web/js/app.js"])
            ids (set (map :id selected))]
        (is (contains? ids "global.md"))
        (is (contains? ids "web.mdc"))
        (is (contains? ids "web/AGENTS.md"))
        (is (contains? ids "DESIGN.md"))
        (is (not (contains? ids "clojure.mdc")))))
    (testing "compile-rules-for-files respects priority order and token cap"
      (let [compiled (rules/compile-rules-for-files ws ["web/js/app.js"] {:max-tokens 60})]
        (is (<= (:tokens compiled) 60))
        (is (str/includes? (:text compiled) "Zero new dependencies"))
        (is (not (str/blank? (:fingerprint compiled))))))))

(deftest direction-enforcer-flags-forbidden-patterns-and-passes-clean-edits
  (let [ws (tmp-dir "dir")]
    (fs/create-dirs (fs/path ws ".theseus" "rules"))
    (spit (str (fs/path ws ".theseus" "rules" "ui.mdc"))
          "---\nglobs: web/**/*.js\nforbid:\n  - innerHTML\n  - document.write\n---\nClean DOM only.\n")
    (let [bad (rules/check-direction-compliance ws "web/js/widget.js" "el.innerHTML = '<b>hi</b>';")
          good (rules/check-direction-compliance ws "web/js/widget.js" "el.textContent = 'hi';")]
      (is (false? (:compliant? bad)))
      (is (= 1 (count (:violations bad))))
      (is (true? (:compliant? good)))
      (is (empty? (:violations good))))))
