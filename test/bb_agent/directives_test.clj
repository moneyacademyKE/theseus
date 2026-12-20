(ns bb-agent.directives-test
  "Verification suite for v2.35.0 (ADR 0236):
   Pure Data Directives house pattern (`bb-agent.directives`) and live wiring
   into `bb-agent.self-heal`."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.directives :as dir]
            [bb-agent.self-heal :as heal]
            [clojure.test :refer [deftest is]]))

(deftest directives-validates-fail-closed-dry-runs-and-executes-with-receipts
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-v2350-dir-"}))
        f1 (str (fs/path tmp "sub" "a.edn"))]
    (try
      (let [plan [(dir/directive :fs/mkdir {:path (str (fs/path tmp "sub"))})
                  (dir/directive :fs/write-private {:path f1 :content "{:ok true}"})]
            bad-plan (conj plan (dir/directive :bogus/op {:x 1}))
            handlers (dir/default-fs-handlers)
            fail-v (dir/execute! bad-plan handlers {:dry-run? false})
            _ (is (false? (:ok? fail-v)))
            _ (is (= 0 (:executed fail-v)))
            _ (is (not (fs/exists? f1)) "fail-closed validation must execute zero side effects")
            dry-r (dir/execute! plan handlers {:dry-run? true})
            _ (is (true? (:ok? dry-r)))
            _ (is (true? (:dry-run? dry-r)))
            _ (is (= 0 (:executed dry-r)))
            _ (is (not (fs/exists? f1)) "dry-run must execute zero side effects")
            real-r (dir/execute! plan handlers {:dry-run? false})]
        (is (true? (:ok? real-r)))
        (is (= 2 (:executed real-r)))
        (is (= "{:ok true}" (slurp f1))))
      (finally (fs/delete-tree tmp)))))

(deftest directives-halts-on-first-error-when-stop-on-error-enabled
  (let [ran (atom [])
        handlers {:t/ok (fn [d] (swap! ran conj (:id d)) :ok)
                  :t/boom (fn [_] (throw (ex-info "kaboom" {})))}
        plan [(dir/directive :t/ok {:id 1})
              (dir/directive :t/boom {:id 2})
              (dir/directive :t/ok {:id 3})]
        res (dir/execute! plan handlers {:stop-on-error? true})]
    (is (false? (:ok? res)))
    (is (= 1 (:halted-at res)))
    (is (= [1] @ran))))

(deftest self-heal-exposes-pure-directives-on-dry-run-and-executes-same-plan-on-apply
  (let [home (str (fs/create-temp-dir {:prefix "theseus-v2350-sh-"}))]
    (try
      (with-redefs [config/home (constantly home)]
        (fs/create-dirs (fs/path home "state"))
        (spit (str (fs/path home "state" "episodic.edn")) "{:corrupt")
        (let [dry (heal/heal! {:apply? false})
              ops (set (map :directive/op (:directives dry)))
              applied (heal/heal! {:apply? true})]
          (is (true? (:dry-run? dry)))
          (is (contains? ops :fs/quarantine-and-init))
          (is (contains? ops :fs/mkdir))
          (is (true? (:applied? applied)))
          (is (= 1 (count (:quarantined applied))))
          (is (= "[]" (slurp (str (fs/path home "state" "episodic.edn")))))))
      (finally (fs/delete-tree home)))))
