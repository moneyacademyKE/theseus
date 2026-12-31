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

(deftest resolve-lib-precedence-test
  (is (= "/opt/libcg.dylib"
         (bcg/resolve-lib {:lib "/opt/libcg.dylib"} {bcg/lib-env-var "/env/libcg.dylib"})))
  (is (= "/env/libcg.dylib"
         (bcg/resolve-lib {:lib "  "} {bcg/lib-env-var "/env/libcg.dylib"})))
  (is (= bcg/default-lib (bcg/resolve-lib {} {bcg/lib-env-var "  "})))
  (is (false? (bcg/ffi-available? {:lib "/nonexistent/libblood_codegraph.dylib"}))))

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

(deftest live-blood-ffi-parity-and-speed-test
  (live (and (bcg/ffi-available?) (bcg/available?))
    (testing "in-process FFI, :no-ffi? CLI fallback, overflow retry, and exact parity on src/bb_agent"
      (let [dir "src/bb_agent"
            ffi-res (bcg/scan! [dir])
            cli-res (bcg/scan! [dir] {:no-ffi? true})
            retry-res (bcg/scan! [dir] {:capacity 16})]
        (is (:ok? ffi-res))
        (is (= :blood (:engine ffi-res)))
        (is (= :ffi (:transport ffi-res)))
        (is (:ok? cli-res))
        (is (= :blood (:engine cli-res)))
        (is (= :cli (:transport cli-res)))
        (is (:ok? retry-res))
        (is (= :ffi (:transport retry-res)))
        (is (pos? (get-in ffi-res [:data :files])))
        (is (pos? (get-in ffi-res [:data :edges])))
        (is (= (:data cli-res) (:data ffi-res)))
        (is (= (:data cli-res) (:data retry-res)))))
    (testing "exact parity with :callers and overflow retry on src/bb_agent"
      (let [dir "src/bb_agent"
            opts {:callers "resolve-bin"}
            ffi-res (bcg/scan! [dir] opts)
            cli-res (bcg/scan! [dir] (assoc opts :no-ffi? true))
            retry-res (bcg/scan! [dir] (assoc opts :capacity 16))]
        (is (:ok? ffi-res))
        (is (= :ffi (:transport ffi-res)))
        (is (:ok? cli-res))
        (is (= :cli (:transport cli-res)))
        (is (:ok? retry-res))
        (is (= :ffi (:transport retry-res)))
        (is (pos? (get-in ffi-res [:data :caller_hits])))
        (is (= (:data cli-res) (:data ffi-res)))
        (is (= (:data cli-res) (:data retry-res)))))
    (testing "FFI vs CLI speedup on src/bb_agent"
      (let [dir "src/bb_agent"
            _ (bcg/scan! [dir])
            _ (bcg/scan! [dir] {:no-ffi? true})
            time-ms (fn [f]
                      (let [t0 (System/nanoTime)]
                        (dotimes [_ 20] (f))
                        (/ (- (System/nanoTime) t0) 1e6)))
            ffi-ms (time-ms #(bcg/scan! [dir]))
            cli-ms (time-ms #(bcg/scan! [dir] {:no-ffi? true}))]
        (is (< ffi-ms cli-ms)
            (format "expected FFI (%.2fms) faster than CLI (%.2fms)" ffi-ms cli-ms))))))
