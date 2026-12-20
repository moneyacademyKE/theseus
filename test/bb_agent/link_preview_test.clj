(ns bb-agent.link-preview-test
  (:require [bb-agent.autonomy-wiring :as aw]
            [bb-agent.link-preview :as lp]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest ssrf-guard-blocks-private-and-local-hosts
  (testing "rejects localhost, RFC1918, metadata IP, .local, IPv6, and non-http schemes"
    (doseq [bad ["http://localhost:8080/x"
                 "http://127.0.0.1/admin"
                 "http://169.254.169.254/latest/meta-data"
                 "http://10.0.0.5/secret"
                 "http://192.168.1.1/"
                 "http://172.16.0.1/"
                 "http://printer.local/status"
                 "http://[::1]:8080/"
                 "file:///etc/passwd"]]
      (is (false? (lp/safe-public-url? bad)) bad)))
  (testing "allows normal public https URLs and parses GitHub repo coords"
    (is (true? (lp/safe-public-url? "https://github.com/stablyai/orca")))
    (is (= ["stablyai" "orca"] (lp/github-repo-coords "https://github.com/stablyai/orca")))))

(deftest prefetch-block-and-autonomy-wiring-envelope-untrusted-link-metadata
  (let [called (atom [])
        fake-fetch (fn [url _timeout]
                     (swap! called conj url)
                     {:kind :github :url url :title "stablyai/orca"
                      :stars 198541 :language "TypeScript"
                      :description "Run a fleet of bots"})
        block (lp/prefetch-block "Compare https://github.com/stablyai/orca and http://127.0.0.1/bad"
                                 {:fetcher fake-fetch})]
    (is (= ["https://github.com/stablyai/orca"] @called) "private IP must never reach fetcher")
    (is (string? block))
    (is (str/includes? block "<untrusted_tool_output tool=\"link_preview\">"))
    (is (str/includes? block "198541★"))
    (let [enriched (aw/enrich-turn-context {:session/id "t-lp" :hooks/enabled? false
                                            :link-preview/fetcher fake-fetch}
                                           "Check https://github.com/stablyai/orca"
                                           [] {:skip-telemetry? true})]
      (is (str/includes? (str (:extra-system enriched)) "stablyai/orca")))))
