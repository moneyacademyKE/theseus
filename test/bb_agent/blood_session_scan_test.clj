(ns bb-agent.blood-session-scan-test
  (:require [babashka.fs :as fs]
            [bb-agent.blood-session-scan :as scan]
            [bb-agent.test-support :refer [live]]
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

(deftest resolve-lib-precedence-test
  (is (= "/opt/custom.dylib"
         (scan/resolve-lib {:lib "/opt/custom.dylib"} {scan/lib-env-var "/opt/env.dylib"})))
  (is (= "/opt/env.dylib"
         (scan/resolve-lib {:lib "  "} {scan/lib-env-var "/opt/env.dylib"})))
  (is (= scan/default-lib
         (scan/resolve-lib {} {scan/lib-env-var "  "})))
  (is (false? (scan/ffi-available? {:lib "/nonexistent/libblood_session_scan.dylib"})))
  (is (boolean? (scan/ffi-available?))))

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

(deftest ffi-transport-parity-overflow-and-speedup-test
  (is (scan/ffi-available?) "expected libblood_session_scan.dylib to be installed")
  (live (and (scan/ffi-available?) (scan/available?))
    (with-tmp-dir
      (fn [dir]
        (fs/create-dirs (fs/path dir "nested"))
        (fs/create-dirs (fs/path dir ".hidden"))
        (let [top-file (str (fs/path dir "a.edn"))]
          (spit top-file sample-edn)
          (spit (str (fs/path dir "nested" "b.edn")) sample-edn)
          (spit (str (fs/path dir ".hidden" "ignored.edn")) sample-edn)
          (testing "default scan! uses :transport :ffi and :no-ffi? true uses :transport :cli"
            (let [ffi-r (scan/scan! dir)
                  cli-r (scan/scan! dir {:no-ffi? true})
                  bb-r  (scan/scan! dir {:bin "/nonexistent/blood-session-scan"})]
              (is (:ok? ffi-r))
              (is (= :blood (:engine ffi-r)))
              (is (= :ffi (:transport ffi-r)))
              (is (:ok? cli-r))
              (is (= :blood (:engine cli-r)))
              (is (= :cli (:transport cli-r)))
              (is (= 2 (get-in ffi-r [:data :files])))
              (is (= (:data ffi-r) (:data cli-r) (:data bb-r)))))
          (testing "FFI matches CLI & Babashka on :flat? true, single file, and overflow retry"
            (doseq [[target opts]
                    [[dir {:flat? true}]
                     [top-file {}]
                     [dir {:capacity 16}]]]
              (let [ffi-r (scan/scan! target opts)
                    cli-r (scan/scan! target (assoc opts :no-ffi? true))
                    bb-r  (scan/scan! target (assoc opts :bin "/nonexistent/blood-session-scan"))]
                (is (:ok? ffi-r))
                (is (= :ffi (:transport ffi-r)))
                (is (= (:data ffi-r) (:data cli-r) (:data bb-r))))))
          (testing "FFI handles missing path with :not-found"
            (let [r (scan/scan! "/nonexistent/blood-session-scan-path")]
              (is (false? (:ok? r)))
              (is (= :blood (:engine r)))
              (is (= :ffi (:transport r)))
              (is (= :not-found (:error r)))))
          (testing "FFI is at least 20x faster than CLI per call"
            ;; Warm up dylib loading and caches
            (is (:ok? (scan/scan! dir)))
            (is (:ok? (scan/scan! dir {:no-ffi? true})))
            (let [ffi-iters 50
                  cli-iters 10
                  t0 (System/nanoTime)
                  _ (dotimes [_ ffi-iters] (scan/scan! dir))
                  ffi-ns (/ (double (- (System/nanoTime) t0)) ffi-iters)
                  t1 (System/nanoTime)
                  _ (dotimes [_ cli-iters] (scan/scan! dir {:no-ffi? true}))
                  cli-ns (/ (double (- (System/nanoTime) t1)) cli-iters)
                  speedup (/ cli-ns (max 1.0 ffi-ns))]
              (is (>= speedup 20.0)
                  (format "expected >=20x FFI speedup over CLI, got %.1fx (ffi=%.3fms cli=%.3fms)"
                          speedup (/ ffi-ns 1e6) (/ cli-ns 1e6))))))))))
