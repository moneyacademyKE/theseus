(ns bb-agent.blood-brain-ops-test
  "Doctor and bench wiring for the native Blood `blood-brain-search` kernel.

  The kernel is opt-in in both tools, mirroring :include-scan?: the default
  three doctor probes and three bench rows stay exactly what they were, and the
  brain probe and brain row are reachable with no binary on disk."
  (:require [bb-agent.test-support :refer [live]]
            [babashka.fs :as fs]
            [bb-agent.blood-bench :as bench]
            [bb-agent.blood-brain-search :as bbrain]
            [bb-agent.blood-doctor :as doctor]
            [clojure.string :as str]
            [clojure.test :as t :refer [deftest testing]]))

(def missing-bin "/nonexistent/definitely-not-here/blood-brain-search")
(def brain-probe-label "blood-brain-search version")
(def brain-bench-label "blood-brain-search")

(defn- fake-brain-script
  "Write an executable sh script that echoes its argv into `args-file` and exits
  0. Returns the script path."
  [dir args-file]
  (let [script (str (fs/path dir "fake-brain.sh"))]
    (spit script (str "#!/bin/sh\nfor a in \"$@\"; do echo \"$a\"; done > '" args-file "'\n"))
    (fs/set-posix-file-permissions script "rwxr-xr-x")
    script))

;; --- doctor: the default probe set stays three ------------------------------

(deftest doctor-default-probes-stay-three-without-include-brain
  (doseq [opts [{} {:include-brain? false} {:include-brain? nil}]]
    (let [probes (doctor/default-probes opts)]
      (t/is (= 3 (count probes)) (pr-str opts))
      (t/is (= ["bloodbankai help" "bloodbankai presets" "bloodunison version"]
               (mapv :label probes))
            (pr-str opts))
      (t/is (not-any? #(= brain-probe-label (:label %)) probes) (pr-str opts)))))

(deftest doctor-default-probes-unchanged-with-missing-bins
  (let [r (doctor/doctor! {:bankai {:bin "/nonexistent/bbk"}
                           :unison {:bin "/nonexistent/bu"}})]
    (t/is (= 3 (:total r)))
    (t/is (= 3 (:missing r)))
    (t/is (not-any? #(= brain-probe-label (:label %)) (:checks r)))))

(deftest doctor-include-brain-appends-a-fourth-probe
  (let [probes (doctor/default-probes {:include-brain? true})]
    (t/is (= 4 (count probes)))
    (t/is (= ["bloodbankai help" "bloodbankai presets" "bloodunison version"
              brain-probe-label]
             (mapv :label probes)))
    (t/is (every? #(every? fn? [(:available %) (:probe %)]) probes))))

(deftest doctor-include-scan-and-brain-append-in-order
  (let [probes (doctor/default-probes {:include-scan? true :include-brain? true})]
    (t/is (= 5 (count probes)))
    (t/is (= ["blood-session-scan version" brain-probe-label]
             (mapv :label (take-last 2 probes))))))

(deftest doctor-brain-probe-availability-is-closed-over-brain-opts
  (let [probe (last (doctor/default-probes {:include-brain? true
                                            :brain {:bin missing-bin}}))]
    (t/is (false? ((:available probe)))))
  (testing "with no :brain override it agrees with the adapter"
    (let [probe (last (doctor/default-probes {:include-brain? true}))]
      (t/is (= (boolean (bbrain/available? {})) (boolean ((:available probe))))))))

(deftest doctor-brain-probe-invokes-the-version-verb
  (live (bench/available? "/bin/echo")
    (let [probe (last (doctor/default-probes {:include-brain? true
                                              :brain {:bin "/bin/echo"}}))
          r ((:probe probe))]
      (t/is (true? (:ok? r)))
      (t/is (zero? (:exit r))))))

(deftest doctor-brain-probe-reports-a-nonzero-exit
  (live (bench/available? "/bin/false")
    (let [probe (last (doctor/default-probes {:include-brain? true
                                              :brain {:bin "/bin/false"}}))
          r ((:probe probe))]
      (t/is (false? (:ok? r)))
      (t/is (not (zero? (:exit r)))))))

(deftest doctor-include-brain-reports-missing-gracefully
  (let [rep (doctor/doctor! {:include-brain? true
                             :bankai {:bin "/nonexistent/bbk"}
                             :unison {:bin "/nonexistent/bu"}
                             :brain {:bin missing-bin}})
        row (last (:checks rep))]
    (t/is (= 4 (:total rep)))
    (t/is (= brain-probe-label (:label row)))
    (t/is (= :missing (:status row)))
    (t/is (nil? (:latency-ms row)))
    (t/is (re-find #"binary not found" (:detail row)))))

(deftest doctor-include-brain-live-probe-passes-when-available
  (live (bbrain/available? {})
    (testing "the installed blood-brain-search answers the version probe"
      (let [rep (doctor/doctor! {:include-brain? true})
            row (last (:checks rep))]
        (t/is (= 4 (:total rep)))
        (t/is (= :ok (:status row)))
        (t/is (number? (:latency-ms row)))
        (t/is (str/includes? (:detail row) "blood-brain-search"))))))

(deftest doctor-report-renders-the-brain-row
  (let [rows [{:label "bloodunison version" :ok? true :status :ok
               :latency-ms 1.0 :detail "bloodunison 0.1.0"}
              {:label brain-probe-label :ok? true :status :ok
               :latency-ms 2.5 :detail "blood-brain-search 0.1.0"}]
        text (doctor/format-report {:checks rows})]
    (t/is (re-find #"blood-brain-search version\s+OK\s+2\.50" text) text)
    (t/is (str/includes? text "blood-brain-search 0.1.0"))
    (t/is (= 6 (count (str/split-lines text))))))

;; --- bench: bench-brain-search! ---------------------------------------------

(deftest bench-brain-search-missing-binary-is-graceful
  (let [r (bench/bench-brain-search! {:brain-bin missing-bin :n 2})]
    (t/is (= brain-bench-label (:label r)))
    (t/is (= missing-bin (:bin r)))
    (t/is (false? (:ok? r)))
    (t/is (nil? (:stats r)))
    (t/is (= :binary-missing (:error r)))))

(deftest bench-brain-search-zero-arity-never-throws
  (let [r (bench/bench-brain-search!)]
    (t/is (map? r))
    (t/is (= brain-bench-label (:label r)))
    (t/is (string? (:bin r)))
    (t/is (or (:ok? r) (some? (:error r))))))

(deftest bench-brain-search-default-bin-comes-from-brain-search-resolver
  (let [r (bench/bench-brain-search! {:n 1})]
    (t/is (= (bbrain/resolve-bin {}) (:bin r)))
    (t/is (= brain-bench-label (:label r)))
    (if (bbrain/available? {})
      (do (t/is (true? (:ok? r)))
          (t/is (= 1 (:samples (:stats r)))))
      (t/is (= :binary-missing (:error r))))))

(deftest bench-brain-search-blank-brain-bin-falls-back-to-resolver
  (let [r (bench/bench-brain-search! {:brain-bin "   " :n 1})]
    (t/is (= (bbrain/resolve-bin {}) (:bin r)))))

(deftest bench-brain-search-brain-bin-wins-over-resolver
  (live (bench/available? "/bin/echo")
    (let [r (bench/bench-brain-search! {:brain-bin "/bin/echo" :n 2})]
      (t/is (= "/bin/echo" (:bin r)))
      (t/is (= brain-bench-label (:label r))))))

(deftest bench-brain-search-times-a-real-binary
  ;; /bin/echo stands in for the kernel: a process-seam smoke test that does not
  ;; depend on the native Blood binary being installed.
  (live (bench/available? "/bin/echo")
    (let [r (bench/bench-brain-search! {:brain-bin "/bin/echo" :n 3})]
      (t/is (true? (:ok? r)))
      (t/is (nil? (:error r)))
      (t/is (= brain-bench-label (:label r)))
      (t/is (= "/bin/echo" (:bin r)))
      (t/is (= 3 (:samples (:stats r))))
      (t/is (pos? (:min (:stats r))))
      (t/is (<= (:min (:stats r)) (:max (:stats r)))))))

(deftest bench-brain-search-defaults-to-five-samples
  (live (bench/available? "/bin/echo")
    (t/is (= 5 (:samples (:stats (bench/bench-brain-search! {:brain-bin "/bin/echo"})))))))

(deftest bench-brain-search-honors-the-samples-alias
  (live (bench/available? "/bin/echo")
    (t/is (= 2 (:samples (:stats (bench/bench-brain-search! {:brain-bin "/bin/echo"
                                                             :samples 2})))))))

(deftest bench-brain-search-default-args-are-version
  (let [dir (fs/create-temp-dir {:prefix "blood-bench-brain-"})
        args-file (str (fs/path dir "args.txt"))
        script (fake-brain-script dir args-file)]
    (try
      (let [r (bench/bench-brain-search! {:brain-bin script :n 1})]
        (t/is (true? (:ok? r)))
        (t/is (= brain-bench-label (:label r)))
        (t/is (= ["--version"] (str/split-lines (str/trim (slurp args-file))))))
      (finally (fs/delete-tree dir)))))

(deftest bench-brain-search-custom-brain-args-reach-the-binary
  (let [dir (fs/create-temp-dir {:prefix "blood-bench-brain-"})
        args-file (str (fs/path dir "args.txt"))
        script (fake-brain-script dir args-file)]
    (try
      (let [r (bench/bench-brain-search! {:brain-bin script
                                          :brain-args ["--json" "--limit" "3"]
                                          :n 1})]
        (t/is (true? (:ok? r)))
        (t/is (= ["--json" "--limit" "3"]
                 (str/split-lines (str/trim (slurp args-file))))))
      (finally (fs/delete-tree dir)))))

(deftest bench-brain-search-nonzero-exit-is-reported
  (live (bench/available? "/bin/false")
    (let [r (bench/bench-brain-search! {:brain-bin "/bin/false" :n 1})]
      (t/is (false? (:ok? r)))
      (t/is (= :nonzero-exit (:error r)))
      (t/is (some? (:stats r))))))

;; --- compare-hybrid! :include-brain? -----------------------------------------

(deftest compare-hybrid-default-stays-three-rows
  (let [results (bench/compare-hybrid! {:n 1})]
    (t/is (= 3 (count results)))
    (t/is (= ["theseus" "bloodbankai" "bloodunison"] (mapv :label results)))
    (t/is (not-any? #(= brain-bench-label (:label %)) results))))

(deftest compare-hybrid-include-brain-false-keeps-three-rows
  (let [results (bench/compare-hybrid! {:n 1 :include-brain? false})]
    (t/is (= 3 (count results)))
    (t/is (= ["theseus" "bloodbankai" "bloodunison"] (mapv :label results)))))

(deftest compare-hybrid-include-brain-appends-a-fourth-row
  (let [results (bench/compare-hybrid! {:n 1
                                        :include-brain? true
                                        :brain-bin missing-bin})]
    (t/is (= 4 (count results)))
    (t/is (= ["theseus" "bloodbankai" "bloodunison" brain-bench-label]
             (mapv :label results)))
    (t/is (= missing-bin (:bin (last results))))
    (t/is (false? (:ok? (last results))))
    (t/is (= :binary-missing (:error (last results))))))

(deftest compare-hybrid-include-brain-times-a-real-binary
  (live (bench/available? "/bin/echo")
    (let [results (bench/compare-hybrid! {:n 2
                                          :include-brain? true
                                          :brain-bin "/bin/echo"})
          row (last results)]
      (t/is (= 4 (count results)))
      (t/is (= brain-bench-label (:label row)))
      (t/is (true? (:ok? row)))
      (t/is (= "/bin/echo" (:bin row)))
      (t/is (= 2 (:samples (:stats row)))))))

(deftest compare-hybrid-include-scan-and-brain-append-in-order
  (live (bench/available? "/bin/echo")
    (let [results (bench/compare-hybrid! {:n 1
                                          :include-scan? true
                                          :include-brain? true
                                          :scan-bin "/bin/echo"
                                          :brain-bin missing-bin})]
      (t/is (= 5 (count results)))
      (t/is (= ["blood-session-scan" brain-bench-label]
               (mapv :label (take-last 2 results))))
      (t/is (= :binary-missing (:error (last results)))))))

(deftest compare-hybrid-include-brain-appends-after-a-custom-plan
  (live (bench/available? "/bin/echo")
    (let [results (bench/compare-hybrid! {:n 1
                                          :plan (array-map "theseus" {:bin "/bin/echo" :args []})
                                          :include-brain? true
                                          :brain-bin "/bin/echo"})]
      (t/is (= ["theseus" brain-bench-label] (mapv :label results)))
      (t/is (every? :ok? results)))))

(deftest compare-hybrid-include-brain-row-renders-through-format-comparison
  (live (bench/available? "/bin/echo")
    (let [out (bench/format-comparison
               (bench/compare-hybrid! {:n 1 :include-brain? true :brain-bin "/bin/echo"}))]
      (t/is (str/includes? out brain-bench-label))
      ;; title + header + 3 default rows + the appended brain row
      (t/is (= 6 (count (str/split-lines out)))))))

;; --- format-comparison over brain rows --------------------------------------

(deftest format-comparison-renders-the-brain-row-with-speedup
  (let [out (bench/format-comparison
             [{:label "theseus" :bin "theseus" :ok? true
               :stats {:samples 3 :min 30.0 :p50 40.0 :p95 45.0 :max 50.0 :mean 41.0}
               :error nil}
              {:label brain-bench-label :bin "/x/blood-brain-search" :ok? true
               :stats {:samples 3 :min 2.0 :p50 4.0 :p95 5.0 :max 6.0 :mean 4.0}
               :error nil}])]
    (t/is (str/includes? out "blood-brain-search"))
    (t/is (str/includes? out "10.00x"))
    (t/is (= 4 (count (str/split-lines out))))))

(deftest format-comparison-shows-missing-brain-row-as-an-error
  (let [out (bench/format-comparison
             [{:label "theseus" :bin "theseus" :ok? true
               :stats {:samples 1 :min 1.0 :p50 1.0 :p95 1.0 :max 1.0 :mean 1.0}
               :error nil}
              (bench/bench-brain-search! {:brain-bin missing-bin :n 1})])]
    (t/is (str/includes? out brain-bench-label))
    (t/is (str/includes? out "error: binary-missing"))))
