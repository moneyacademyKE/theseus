(ns bb-agent.blood-doctor-scan-test
  (:require [bb-agent.test-support :refer [live]]
            [bb-agent.blood-doctor :as doctor]
            [bb-agent.blood-session-scan :as session-scan]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest default-probes-keeps-three-without-include-scan
  (is (= 3 (count (doctor/default-probes {}))))
  (is (= 3 (count (doctor/default-probes {:include-scan? false})))))

(deftest include-scan-appends-fourth-probe
  (let [probes (doctor/default-probes {:include-scan? true})]
    (is (= 4 (count probes)))
    (is (= "blood-session-scan version" (:label (last probes))))))

(deftest include-scan-reports-missing-gracefully
  (let [rep (doctor/doctor! {:include-scan? true
                             :bankai {:bin "/nonexistent/bbk"}
                             :unison {:bin "/nonexistent/bu"}
                             :scan {:bin "/nonexistent/bss"}})
        scan-row (last (:checks rep))]
    (is (= 4 (:total rep)))
    (is (= "blood-session-scan version" (:label scan-row)))
    (is (= :missing (:status scan-row)))
    (is (nil? (:latency-ms scan-row)))))

(deftest include-scan-live-probe-passes-when-available
  (live (session-scan/available?)
    (testing "live blood-session-scan version probe succeeds"
      (let [rep (doctor/doctor! {:include-scan? true})
            scan-row (last (:checks rep))]
        (is (= 4 (:total rep)))
        (is (= :ok (:status scan-row)))
        (is (number? (:latency-ms scan-row)))
        (is (str/includes? (:detail scan-row) "blood-session-scan"))))))
