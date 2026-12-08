(ns bb-agent.v1102-lazy-tools-provenance-hybrid-gate-test
  "Red/green TDD for v1.102.0 (ADR 0118): opt-in :tools/lazy? schema deferral,
   provenance-tagged memory (:src, :conf) with confidence-weighted recall, and
   hybrid reversibility x confidence action gating."
  (:require [babashka.fs :as fs]
            [bb-agent.approval :as approval]
            [bb-agent.config :as config]
            [bb-agent.doctor :as doctor]
            [bb-agent.memory :as memory]
            [bb-agent.tools :as tools]
            [clojure.test :refer [deftest is testing]]))

(deftest lazy-tools-mode-ships-core-only-and-unlocks-extended-via-discover-tools
  (let [eager-defs (tools/active-definitions {})
        lazy-defs (tools/active-definitions {:tools/lazy? true})
        lazy-names (set (map #(get-in % [:function :name]) lazy-defs))]
    (testing "lazy mode cuts tool schemas significantly and includes discover_tools"
      (is (< (count lazy-defs) (count eager-defs)))
      (is (contains? lazy-names "read_file"))
      (is (contains? lazy-names "edit_file"))
      (is (contains? lazy-names "shell"))
      (is (contains? lazy-names "discover_tools"))
      (is (not (contains? lazy-names "beads_task")))
      (is (not (contains? lazy-names "run_workflow"))))
    (testing "search-deferred-tools finds extended tools in lazy mode and unlocks them"
      (let [hits (tools/search-deferred-tools {:tools/lazy? true} "workflow pipeline")
            hit-names (set (map #(get-in % [:function :name]) hits))
            unlocked (tools/active-definitions {:tools/lazy? true :tools/discovered #{"run_workflow"}})
            unlocked-names (set (map #(get-in % [:function :name]) unlocked))]
        (is (contains? hit-names "run_workflow"))
        (is (contains? unlocked-names "run_workflow"))
        (is (not (contains? unlocked-names "beads_task")))))
    (testing "doctor accepts :tools/lazy? as a known config key"
      (let [tmp (str (fs/create-temp-dir {:prefix "theseus-v1102-doc-"}))]
        (try
          (with-redefs [config/home (constantly tmp)]
            (spit (str (fs/path tmp "config.edn")) (pr-str {:provider :fake :tools/lazy? true}))
            (let [ck (first (filter #(= :config-keys (:check %)) (doctor/run-checks)))]
              (is (= :ok (:status ck)))))
          (finally (fs/delete-tree tmp)))))))

(deftest memory-provenance-tags-persist-and-rank-by-confidence
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-v1102-mem-"}))]
    (try
      (with-redefs [config/home (constantly tmp)]
        (let [m-low (memory/add-memory! "Deploy target uses port 8080" {:src :unverified :conf :low})
              m-high (memory/add-memory! "Deploy target uses port 9090" {:src "docs/deploy.md" :conf :high})]
          (is (= :unverified (:memory/src m-low)))
          (is (= :low (:memory/conf m-low)))
          (is (= "docs/deploy.md" (:memory/src m-high)))
          (is (= :high (:memory/conf m-high)))
          (let [hits (memory/search-memories "Deploy target port" 5)]
            (is (= 2 (count hits)))
            (is (= (:memory/id m-high) (:memory/id (first hits)))
                "high-confidence grounded memory must outrank low-confidence unverified memory"))))
      (finally (fs/delete-tree tmp)))))

(deftest hybrid-reversibility-x-confidence-action-gate
  (testing "classifies tools into reversible, costly-reversible, and irreversible"
    (is (= :reversible (approval/classify-reversibility "read_file" {:path "a.clj"})))
    (is (= :costly-reversible (approval/classify-reversibility "write_file" {:path "a.clj"})))
    (is (= :irreversible (approval/classify-reversibility "shell" {:cmd "git push origin main"})))
    (is (= :irreversible (approval/classify-reversibility "shell" {:cmd "rm -rf build"}))))
  (testing "irreversibles ALWAYS require confirmation; low-confidence costly actions also confirm"
    (is (= :allow (approval/hybrid-gate-decision {:tool-name "read_file" :args {} :confidence :low :autonomy-granted? false})))
    (is (= :allow (approval/hybrid-gate-decision {:tool-name "write_file" :args {} :confidence :high :autonomy-granted? true})))
    (is (= :confirm (approval/hybrid-gate-decision {:tool-name "write_file" :args {} :confidence :low :autonomy-granted? true})))
    (is (= :confirm (approval/hybrid-gate-decision {:tool-name "shell" :args {:cmd "git push origin main"} :confidence :high :autonomy-granted? true})))))
