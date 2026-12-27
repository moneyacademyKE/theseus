(ns bb-agent.crystallizer-hygiene-test
  "Regression suite for the two recovery-hint pollution classes seen in live
   session logs:
     1. cross-project leakage — hints citing absolute paths from a different
        checkout (e.g. /Users/moe/Projects/infered-local/...,
        /Users/moe/bloodbankai/help.blood) injected while running inside
        /Users/moe/theseus/theseus;
     2. argument-less generic hints — `shell:`, `edit_file`, `read_file`,
        `run_workflow`, `bb_eval`, `discover_tools` — injected with hundreds
        of fake wins."
  (:require [babashka.fs :as fs]
            [bb-agent.action-receipts :as receipts]
            [bb-agent.config :as config]
            [bb-agent.crystallizer :as cryst]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private ws "/Users/moe/theseus/theseus")

(defn- with-tmp-home [f]
  (let [home (str (fs/create-temp-dir {:prefix "theseus-cryst-hygiene-"}))]
    (try
      (cryst/clear-pending!)
      (with-redefs [config/home (constantly home)]
        (f home))
      (finally
        (cryst/clear-pending!)
        (fs/delete-tree home)))))

(defn- recipe [hint]
  {:failed-tool "shell" :recovery-tool "read_file" :recovery-hint hint
   :wins 7 :hints-shown 0 :hints-helped 0})

(deftest out-of-scope-hint-rejects-foreign-absolute-paths
  (testing "the exact leak shapes from the live session logs"
    (is (true? (cryst/out-of-scope-hint?
                "edit_file /Users/moe/Projects/infered-local/.github/workflows/ci.yml" ws)))
    (is (true? (cryst/out-of-scope-hint?
                "read_file /Users/moe/bloodbankai/help.blood" ws))))
  (testing "every other host root is out of scope too"
    (doseq [p ["/home/moe/other/repo/src/a.clj" "/opt/tools/x.sh"
               "/etc/hosts" "/tmp/scratch.clj" "/var/log/x.log"]]
      (is (true? (cryst/out-of-scope-hint? (str "shell: cat " p) ws))
          (str "expected out of scope: " p))))
  (testing "paths under the current workspace are in scope"
    (is (false? (cryst/out-of-scope-hint?
                 "edit_file /Users/moe/theseus/theseus/src/bb_agent/core.clj" ws)))
    (is (false? (cryst/out-of-scope-hint? "search /Users/moe/theseus/theseus/test" ws))))
  (testing "a sibling checkout sharing a string prefix is NOT in scope"
    (is (true? (cryst/out-of-scope-hint?
                "read_file /Users/moe/theseus/theseus2/src/a.clj" ws)))
    (is (true? (cryst/out-of-scope-hint?
                "read_file /Users/moe/theseus/theseus-old/a.clj" ws))))
  (testing "no workspace known = nothing can be judged out of scope"
    (is (false? (cryst/out-of-scope-hint? "read_file /Users/moe/other/x.clj" nil)))
    (is (false? (cryst/out-of-scope-hint? "read_file /Users/moe/other/x.clj" "  "))))
  (testing "relative paths and path-free hints are untouched"
    (is (false? (cryst/out-of-scope-hint? "edit_file src/bb_agent/core.clj" ws)))
    (is (false? (cryst/out-of-scope-hint? "shell: bb test:fast" ws)))
    (is (false? (cryst/out-of-scope-hint? nil ws)))))

(deftest out-of-scope-paths-enumerates-foreign-paths-distinctly
  (is (= ["/opt/tools/x.sh" "/Users/moe/bloodbankai/help.blood"]
         (cryst/out-of-scope-paths
          "shell: cp /opt/tools/x.sh /opt/tools/x.sh; cat /Users/moe/bloodbankai/help.blood" ws)))
  (is (= [] (cryst/out-of-scope-paths "edit_file /Users/moe/theseus/theseus/src/a.clj" ws)))
  (is (= [] (cryst/out-of-scope-paths "edit_file /Users/moe/bloodbankai/help.blood" nil))))

(deftest generic-hint-rejects-argumentless-tool-names
  (testing "the exact no-op shapes from the live logs"
    (doseq [h ["shell:" "edit_file" "read_file" "run_workflow" "bb_eval" "discover_tools"]]
      (is (true? (cryst/generic-hint? h)) (str "expected generic: " (pr-str h)))))
  (testing "blank and nil are generic"
    (is (true? (cryst/generic-hint? nil)))
    (is (true? (cryst/generic-hint? "")))
    (is (true? (cryst/generic-hint? "   "))))
  (testing "dangling-colon forms with nothing after them are generic"
    (is (true? (cryst/generic-hint? "read_file:")))
    (is (true? (cryst/generic-hint? "shell: "))))
  (testing "concrete hints survive"
    (doseq [h ["shell: bb test:fast"
               "read_file src/bb_agent/core.clj"
               "edit_file src/bb_agent/core.clj"
               "repl_eval eval"
               "repl_eval eval bb-agent.core"
               "search crystallizer"
               "discover_tools memory"]]
      (is (false? (cryst/generic-hint? h)) (str "expected concrete: " (pr-str h))))))

(deftest lookup-hint-drops-polluted-recipes-and-keeps-concrete-in-scope-ones
  (testing "cross-project hint is not surfaced when the workspace is known"
    (let [recs {"shell:abc" (recipe "edit_file /Users/moe/Projects/infered-local/.github/workflows/ci.yml")}]
      (is (nil? (cryst/lookup-hint recs "shell:abc" ws)))
      (is (string? (cryst/lookup-hint recs "shell:abc"))
          "unknown cwd cannot judge scope, so the legacy path is untouched")))
  (testing "argument-less hint is never surfaced, even with 700 wins"
    (let [recs {"shell:abc" (assoc (recipe "shell:") :wins 700)}]
      (is (nil? (cryst/lookup-hint recs "shell:abc" ws)))
      (is (nil? (cryst/lookup-hint recs "shell:abc")))))
  (testing "concrete in-scope hint keeps the established wording"
    (let [recs {"shell:abc" (recipe "edit_file /Users/moe/theseus/theseus/src/bb_agent/core.clj")}
          hint (cryst/lookup-hint recs "shell:abc" ws)]
      (is (string? hint))
      (is (str/includes? hint "7 wins"))
      (is (str/includes? hint "read_file")))))

(deftest record-recovery-refuses-polluted-hints
  (with-tmp-home
    (fn [_home]
      (testing "generic hint is refused"
        (is (nil? (cryst/record-recovery!
                   {:failure/key "shell:abc" :failed-tool "shell"
                    :recovery-tool "edit_file" :recovery-hint "edit_file"})))
        (is (empty? (cryst/load-recipes))))
      (testing "cross-project hint is refused when the workspace is known"
        (is (nil? (cryst/record-recovery!
                   {:failure/key "shell:abc" :failed-tool "shell"
                    :recovery-tool "read_file"
                    :recovery-hint "read_file /Users/moe/bloodbankai/help.blood"
                    :cwd ws})))
        (is (empty? (cryst/load-recipes))))
      (testing "in-scope concrete hint is stored"
        (let [rec (cryst/record-recovery!
                   {:failure/key "shell:abc" :failed-tool "shell"
                    :recovery-tool "read_file"
                    :recovery-hint "read_file /Users/moe/theseus/theseus/src/bb_agent/core.clj"
                    :cwd ws})]
          (is (map? rec))
          (is (= 1 (count (cryst/load-recipes)))))))))

(deftest live-injection-filters-legacy-polluted-recipes-from-the-store
  (with-tmp-home
    (fn [_home]
      (let [fk (receipts/failure-key "shell" "Task not found: nope")
            polluted {fk (assoc (recipe "read_file /Users/moe/bloodbankai/help.blood")
                                :failure/key fk :wins 412 :hints-shown 0)}
            generic {fk (assoc (recipe "shell:") :failure/key fk :wins 733 :hints-shown 0)}
            inscope {fk (assoc (recipe "read_file /Users/moe/theseus/theseus/src/bb_agent/core.clj")
                               :failure/key fk :wins 3 :hints-shown 0)}]
        (testing "a cross-project recipe already in the store is not injected"
          (cryst/save-recipes! polluted)
          (cryst/clear-pending!)
          (let [r (cryst/observe-outcome! {:session-id "s-hyg" :tool "shell" :args {:cmd "bb nope"}
                                           :ok? false :error "Task not found: nope" :cwd ws})]
            (is (nil? (:hint r)))))
        (testing "an argument-less generic recipe already in the store is not injected"
          (cryst/save-recipes! generic)
          (cryst/clear-pending!)
          (let [r (cryst/observe-outcome! {:session-id "s-hyg" :tool "shell" :args {:cmd "bb nope"}
                                           :ok? false :error "Task not found: nope" :cwd ws})]
            (is (nil? (:hint r)))))
        (testing "an in-scope concrete recipe is still injected"
          (cryst/save-recipes! inscope)
          (cryst/clear-pending!)
          (let [r (cryst/observe-outcome! {:session-id "s-hyg" :tool "shell" :args {:cmd "bb nope"}
                                           :ok? false :error "Task not found: nope" :cwd ws})]
            (is (string? (:hint r)))
            (is (str/includes? (:hint r) "read_file"))))))))

(deftest maybe-observe-carries-cfg-cwd-into-the-scope-check
  (with-tmp-home
    (fn [_home]
      (let [fk (receipts/failure-key "shell" "boom 77")]
        (cryst/save-recipes! {fk (assoc (recipe "read_file /Users/moe/Projects/infered-local/.github/workflows/ci.yml")
                                        :failure/key fk :wins 5 :hints-shown 0)})
        (cryst/clear-pending!)
        (let [res (cryst/maybe-observe! "shell" {:cmd "bb boom"}
                                        {:status :error :error/message "boom 77"}
                                        {:cwd ws :session/id "s-maybe"} true)]
          (is (nil? (:hint res)) (pr-str res)))))))
