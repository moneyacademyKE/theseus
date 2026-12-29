(ns bb-agent.blood-session-scan-test
  (:require [bb-agent.test-support :refer [live]]
            [babashka.fs :as fs]
            [bb-agent.blood-session-scan :as scan]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- with-tmp-dir [f]
  (let [dir (fs/create-temp-dir {:prefix "blood-session-scan-"})]
    (try (f (str dir))
         (finally (fs/delete-tree dir)))))

(def ^:private sample-edn
  "[{:turn/started-at-ms 1 :turn/ok false :turn/progress-halted? true :tool/results [{:tool/name \"shell\" :status :error :error/message \"cannot be cast to java.lang.CharSequence\"} {:tool/name \"edit_file\" :status :denied} {:tool/name \"edit_file\" :status :error :error/message \"old_text not found\"} {:tool/name \"write_file\" :status :error :error/message \"Refused: invalid Clojure syntax\"} {:tool/name \"telegram_send_file\" :status :error :error/message \"this turn has no chat binding\"}]}]")

(deftest resolve-bin-precedence-test
  (is (= "/opt/custom"
         (scan/resolve-bin {:bin "/opt/custom"} {scan/bin-env-var "/opt/env"})))
  (is (= "/opt/env"
         (scan/resolve-bin {:bin "  "} {scan/bin-env-var "/opt/env"})))
  (is (= (scan/default-bin)
         (scan/resolve-bin {} {scan/bin-env-var "  "}))))

(deftest fallback-scan-counts-markers-test
  (with-tmp-dir
    (fn [dir]
      (let [f (str (fs/path dir "sample.edn"))]
        (spit f sample-edn)
        (let [r (scan/scan! dir {:bin "/nonexistent/blood-session-scan"})]
          (is (:ok? r))
          (is (= :babashka (:engine r)))
          (is (= 1 (get-in r [:data :files])))
          (is (= 1 (get-in r [:data :turns])))
          (is (= 1 (get-in r [:data :halted_turns])))
          (is (= 1 (get-in r [:data :progress_halted])))
          (is (= 5 (get-in r [:data :tool_results])))
          (is (= 4 (get-in r [:data :errors])))
          (is (= 1 (get-in r [:data :denied])))
          (is (= 1 (get-in r [:data :cce])))
          (is (= 1 (get-in r [:data :old_text_not_found])))
          (is (= 1 (get-in r [:data :syntax_refused])))
          (is (= 1 (get-in r [:data :telegram_no_chat]))))))))

(deftest no-fallback-returns-binary-missing-test
  (let [r (scan/scan! "/tmp" {:bin "/nonexistent/blood-session-scan" :no-fallback? true})]
    (is (false? (:ok? r)))
    (is (= :binary-missing (:error r)))
    (is (str/includes? (scan/format-summary r) "failed"))))

(deftest native-and-fallback-agree-exact-counts-test
  (live (scan/available?)
    (with-tmp-dir
      (fn [dir]
        (spit (str (fs/path dir "a.edn")) sample-edn)
        (let [native (scan/scan! dir)
              fallback (scan/scan! dir {:bin "/nonexistent/blood-session-scan"})]
          (testing "native Blood binary and Babashka fallback return identical counts"
            (is (:ok? native))
            (is (= :blood (:engine native)))
            (is (= (:data native) (:data fallback))))
          (is (str/includes? (scan/format-summary native) "[blood]")))))))
