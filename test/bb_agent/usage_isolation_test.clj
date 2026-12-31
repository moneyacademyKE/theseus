(ns bb-agent.usage-isolation-test
  "Regression gate: chaos harness (and `bb certify`) must run inside an isolated
   disposable `config/home` so synthetic probe events (`c-stale-*`, `gate-s`,
   `s-detached`, etc.) never pollute the live `THESEUS_HOME/state/usage.edn`."
  (:require [babashka.fs :as fs]
            [bb-agent.chaos-harness :as chaos]
            [bb-agent.config :as config]
            [bb-agent.usage :as usage]
            [clojure.test :refer [deftest is testing]]))

(deftest chaos-run-all-probes-does-not-pollute-caller-usage-edn
  (let [canary-home (str (fs/create-temp-dir {:prefix "theseus-canary-home-"}))
        canary-usage (fs/path canary-home "state" "usage.edn")]
    (try
      (usage/flush-pending!)
      (with-redefs [config/home (constantly canary-home)]
        (let [res (chaos/run-all-probes)]
          (usage/flush-pending!)
          (testing "chaos suite passes inside isolated home"
            (is (pos? (:passed res)))
            (is (zero? (:failed res))))
          (testing "caller's live usage.edn receives zero synthetic probe events"
            (is (not (fs/exists? canary-usage))
                "chaos/run-all-probes must not write into the caller's config/home/state/usage.edn"))))
      (finally
        (fs/delete-tree canary-home)))))
