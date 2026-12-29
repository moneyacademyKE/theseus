(ns bb-agent.blood-bench-scan-test
  (:require [bb-agent.test-support :refer [live]]
            [babashka.fs :as fs]
            [bb-agent.blood-bench :as bench]
            [bb-agent.blood-session-scan :as bscan]
            [clojure.string :as str]
            [clojure.test :as t :refer [deftest]]))

(def missing-bin "/nonexistent/definitely-not-here/blood-session-scan")

(defn- fake-scan-script
  "Write an executable sh script that records its argv into `args-file` and
  exits 0. Returns the script path."
  [dir args-file]
  (let [script (str (fs/path dir "fake-scan.sh"))]
    (spit script (str "#!/bin/sh\nprintf '%s\\n' \"$@\" > \"" args-file "\"\n"))
    (fs/set-posix-file-permissions script "rwxr-xr-x")
    script))

;; --- bench-session-scan! ----------------------------------------------------

(deftest bench-session-scan-missing-binary-is-graceful
  (let [r (bench/bench-session-scan! {:scan-bin missing-bin :n 2})]
    (t/is (= "blood-session-scan" (:label r)))
    (t/is (= missing-bin (:bin r)))
    (t/is (false? (:ok? r)))
    (t/is (nil? (:stats r)))
    (t/is (= :binary-missing (:error r)))))

(deftest bench-session-scan-zero-arity-never-throws
  (let [r (bench/bench-session-scan!)]
    (t/is (map? r))
    (t/is (= "blood-session-scan" (:label r)))
    (t/is (string? (:bin r)))
    (t/is (or (:ok? r) (some? (:error r))))))

(deftest bench-session-scan-default-bin-comes-from-session-scan-resolver
  (let [r (bench/bench-session-scan! {:n 1})]
    (t/is (= (bscan/resolve-bin {}) (:bin r)))
    (t/is (= "blood-session-scan" (:label r)))
    (if (bscan/available?)
      (do (t/is (true? (:ok? r)))
          (t/is (= 1 (:samples (:stats r)))))
      (t/is (= :binary-missing (:error r))))))

(deftest bench-session-scan-blank-scan-bin-falls-back-to-resolver
  (let [r (bench/bench-session-scan! {:scan-bin "   " :n 1})]
    (t/is (= (bscan/resolve-bin {}) (:bin r)))))

(deftest bench-session-scan-scan-bin-wins-over-resolver
  (live (bench/available? "/bin/echo")
    (let [r (bench/bench-session-scan! {:scan-bin "/bin/echo" :n 2})]
      (t/is (= "/bin/echo" (:bin r)))
      (t/is (= "blood-session-scan" (:label r))))))

(deftest bench-session-scan-times-a-real-binary
  ;; /bin/echo stands in for the scanner binary: a process-seam smoke test that
  ;; does not depend on the native Blood binary being installed.
  (live (bench/available? "/bin/echo")
    (let [r (bench/bench-session-scan! {:scan-bin "/bin/echo" :n 3})]
      (t/is (true? (:ok? r)))
      (t/is (nil? (:error r)))
      (t/is (= "blood-session-scan" (:label r)))
      (t/is (= "/bin/echo" (:bin r)))
      (t/is (= 3 (:samples (:stats r))))
      (t/is (pos? (:min (:stats r))))
      (t/is (<= (:min (:stats r)) (:max (:stats r)))))))

(deftest bench-session-scan-defaults-to-five-samples
  (live (bench/available? "/bin/echo")
    (let [r (bench/bench-session-scan! {:scan-bin "/bin/echo"})]
      (t/is (= 5 (:samples (:stats r)))))))

(deftest bench-session-scan-honors-samples-alias
  (live (bench/available? "/bin/echo")
    (let [r (bench/bench-session-scan! {:scan-bin "/bin/echo" :samples 2})]
      (t/is (= 2 (:samples (:stats r)))))))

(deftest bench-session-scan-default-args-are-version
  (let [dir (fs/create-temp-dir {:prefix "blood-bench-scan-"})
        args-file (str (fs/path dir "args.txt"))
        script (fake-scan-script dir args-file)]
    (try
      (let [r (bench/bench-session-scan! {:scan-bin script :n 1})]
        (t/is (true? (:ok? r)))
        (t/is (= "blood-session-scan" (:label r)))
        (t/is (= ["--version"] (str/split-lines (str/trim (slurp args-file))))))
      (finally (fs/delete-tree dir)))))

(deftest bench-session-scan-custom-scan-args-reach-the-binary
  (let [dir (fs/create-temp-dir {:prefix "blood-bench-scan-"})
        args-file (str (fs/path dir "args.txt"))
        script (fake-scan-script dir args-file)]
    (try
      (let [r (bench/bench-session-scan! {:scan-bin script
                                          :scan-args ["--json" "some/dir"]
                                          :n 1})]
        (t/is (true? (:ok? r)))
        (t/is (= ["--json" "some/dir"]
                 (str/split-lines (str/trim (slurp args-file))))))
      (finally (fs/delete-tree dir)))))

(deftest bench-session-scan-nonzero-exit-is-reported
  (live (bench/available? "/bin/false")
    (let [r (bench/bench-session-scan! {:scan-bin "/bin/false" :n 1})]
      (t/is (false? (:ok? r)))
      (t/is (= :nonzero-exit (:error r)))
      (t/is (some? (:stats r))))))

;; --- compare-hybrid! :include-scan? ----------------------------------------

(deftest compare-hybrid-default-stays-three-rows
  (let [results (bench/compare-hybrid! {:n 1})]
    (t/is (= 3 (count results)))
    (t/is (= ["theseus" "bloodbankai" "bloodunison"] (mapv :label results)))
    (t/is (not-any? #(= "blood-session-scan" (:label %)) results))))

(deftest compare-hybrid-include-scan-false-keeps-three-rows
  (let [results (bench/compare-hybrid! {:n 1 :include-scan? false})]
    (t/is (= 3 (count results)))
    (t/is (= ["theseus" "bloodbankai" "bloodunison"] (mapv :label results)))))

(deftest compare-hybrid-include-scan-appends-a-fourth-row
  (let [results (bench/compare-hybrid! {:n 1
                                        :include-scan? true
                                        :scan-bin missing-bin})]
    (t/is (= 4 (count results)))
    (t/is (= ["theseus" "bloodbankai" "bloodunison" "blood-session-scan"]
             (mapv :label results)))
    (t/is (= missing-bin (:bin (last results))))
    (t/is (false? (:ok? (last results))))
    (t/is (= :binary-missing (:error (last results))))))

(deftest compare-hybrid-include-scan-times-a-real-scan-binary
  (live (bench/available? "/bin/echo")
    (let [results (bench/compare-hybrid! {:n 2
                                          :include-scan? true
                                          :scan-bin "/bin/echo"})
          scan-row (last results)]
      (t/is (= 4 (count results)))
      (t/is (= "blood-session-scan" (:label scan-row)))
      (t/is (true? (:ok? scan-row)))
      (t/is (= "/bin/echo" (:bin scan-row)))
      (t/is (= 2 (:samples (:stats scan-row)))))))

(deftest compare-hybrid-include-scan-appends-after-a-custom-plan
  (let [results (bench/compare-hybrid! {:n 1
                                        :plan (array-map "theseus" {:bin "/bin/echo" :args []})
                                        :include-scan? true
                                        :scan-bin "/bin/echo"})]
    (live (bench/available? "/bin/echo")
      (t/is (= ["theseus" "blood-session-scan"] (mapv :label results)))
      (t/is (every? :ok? results)))))

(deftest compare-hybrid-include-scan-rows-render-through-format-comparison
  (live (bench/available? "/bin/echo")
    (let [out (bench/format-comparison
               (bench/compare-hybrid! {:n 1
                                       :include-scan? true
                                       :scan-bin "/bin/echo"}))]
      (t/is (str/includes? out "blood-session-scan"))
      ;; title + header + 3 default rows + the appended scan row
      (t/is (= 6 (count (str/split-lines out)))))))

;; --- format-comparison over scan rows --------------------------------------

(deftest format-comparison-renders-the-scan-row-with-speedup
  (let [out (bench/format-comparison
             [{:label "theseus" :bin "theseus" :ok? true
               :stats {:samples 3 :min 30.0 :p50 40.0 :p95 45.0 :max 50.0 :mean 41.0}
               :error nil}
              {:label "blood-session-scan" :bin "/x/blood-session-scan" :ok? true
               :stats {:samples 3 :min 2.0 :p50 4.0 :p95 5.0 :max 6.0 :mean 4.0}
               :error nil}])]
    (t/is (str/includes? out "blood-session-scan"))
    (t/is (str/includes? out "10.00x"))
    (t/is (= 4 (count (str/split-lines out))))))

(deftest format-comparison-shows-missing-scan-row-as-an-error
  (let [out (bench/format-comparison
             [{:label "theseus" :bin "theseus" :ok? true
               :stats {:samples 1 :min 1.0 :p50 1.0 :p95 1.0 :max 1.0 :mean 1.0}
               :error nil}
              (bench/bench-session-scan! {:scan-bin missing-bin :n 1})])]
    (t/is (str/includes? out "blood-session-scan"))
    (t/is (str/includes? out "error: binary-missing"))))
