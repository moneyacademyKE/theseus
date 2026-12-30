(ns bb-agent.blood-codegraph-test
  (:require [bb-agent.test-support :refer [live]]
            [babashka.fs :as fs]
            [bb-agent.blood-codegraph :as bcg]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- with-tmp-dir [f]
  (let [dir (fs/create-temp-dir {:prefix "cg-test-"})]
    (try (f (str dir))
         (finally (fs/delete-tree dir)))))

(def ^:private sample-clj
  "(ns bb-agent.demo\n  (:require [bb-agent.config :as cfg]\n            [clojure.string :as str]))\n(defn foo [x] (cfg/home))\n(defn- bar [y] y)\n(deftest foo-test (is (= 1 1)))\n")

(deftest resolve-bin-precedence-test
  (is (= "/opt/cg" (bcg/resolve-bin {:bin "/opt/cg"} {bcg/bin-env-var "/opt/env"})))
  (is (= "/opt/env" (bcg/resolve-bin {:bin "  "} {bcg/bin-env-var "/opt/env"})))
  (is (= (bcg/default-bin) (bcg/resolve-bin {} {bcg/bin-env-var "  "}))))

(deftest fallback-counts-files-defs-tests-and-callers-test
  (with-tmp-dir
    (fn [dir]
      (spit (str (fs/path dir "demo.clj")) sample-clj)
      (let [r (bcg/scan! [dir] {:bin "/nonexistent/bcg" :callers "cfg/home"})]
        (is (:ok? r))
        (is (= :babashka (:engine r)))
        (is (= 1 (get-in r [:data :files])))
        (is (= 2 (get-in r [:data :defs])))
        (is (= 1 (get-in r [:data :tests])))
        (is (= 1 (get-in r [:data :caller_hits])))))))

(deftest fallback-never-claims-measured-zero-edges-test
  (with-tmp-dir
    (fn [dir]
      (spit (str (fs/path dir "demo.clj")) sample-clj)
      (let [r (bcg/scan! [dir] {:bin "/nonexistent/bcg"})]
        (is (:ok? r))
        (is (nil? (get-in r [:data :edges]))
            "the fallback does not resolve require edges; nil is unmeasured, 0 is a claim")
        (is (str/includes? (bcg/format-summary r) "unmeasured"))
        (is (not (str/includes? (bcg/format-summary r) "edges=0")))))))

(deftest no-fallback-returns-binary-missing-test
  (let [r (bcg/scan! ["src"] {:bin "/nonexistent/bcg" :no-fallback? true})]
    (is (false? (:ok? r)))
    (is (= :binary-missing (:error r)))
    (is (str/includes? (bcg/format-summary r) "failed"))))

(deftest native-and-fallback-agree-on-counts-and-callers-test
  (live (bcg/available?)
    (with-tmp-dir
      (fn [dir]
        (spit (str (fs/path dir "demo.clj")) sample-clj)
        (let [native (bcg/scan! [dir] {:callers "cfg/home"})
              fallback (bcg/scan! [dir] {:bin "/nonexistent/bcg" :callers "cfg/home"})]
          (testing "native Blood binary and Babashka fallback agree on files, defs, tests, and callers"
            (is (:ok? native))
            (is (= :blood (:engine native)))
            (is (= (get-in native [:data :files]) (get-in fallback [:data :files])))
            (is (= (get-in native [:data :defs]) (get-in fallback [:data :defs])))
            (is (= (get-in native [:data :tests]) (get-in fallback [:data :tests])))
            (is (= (get-in native [:data :caller_hits]) (get-in fallback [:data :caller_hits]))))
          (is (str/includes? (bcg/format-summary native) "[blood]")))))))
