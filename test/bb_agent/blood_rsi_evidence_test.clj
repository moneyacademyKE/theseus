(ns bb-agent.blood-rsi-evidence-test
  (:require [babashka.fs :as fs]
            [bb-agent.blood-rsi-evidence :as bre]
            [bb-agent.rsi-evidence :as ev]
            [bb-agent.test-support :as sup]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]])
  (:import [java.time Instant]
           [java.time.temporal ChronoUnit]))

(defn- aggregate-tools-stub [rows]
  (->> rows
       (group-by :tool/name)
       (map (fn [[t xs]]
              [t {:calls (count xs)
                  :ok (count (filter :ok xs))
                  :fail (count (filter #(and (= :error (:tool/status %))
                                             (not (:tool/recoverable? %)))
                                       xs))
                  :recoverable 0
                  :denied (count (filter #(= :denied (:tool/status %)) xs))}]))
       (into {})))

(deftest resolve-bin-precedence-and-provenance
  (testing ":bin opt overrides env and default"
    (let [info (bre/resolve-info {:bin "/custom/blood-rsi-evidence"}
                                 {bre/bin-env-var "/env/blood-rsi-evidence"})]
      (is (= "/custom/blood-rsi-evidence" (:bin info)))
      (is (= :opt (:source info)))
      (is (true? (:overridden? info)))))
  (testing "env var overrides default when :bin opt absent"
    (let [info (bre/resolve-info {} {bre/bin-env-var "/env/blood-rsi-evidence"})]
      (is (= "/env/blood-rsi-evidence" (:bin info)))
      (is (= :env (:source info)))
      (is (true? (:overridden? info)))))
  (testing "falls back to ~/.local/bin/blood-rsi-evidence"
    (let [info (bre/resolve-info {} {})]
      (is (str/ends-with? (:bin info) "/.local/bin/blood-rsi-evidence"))
      (is (= :default (:source info)))
      (is (false? (:overridden? info))))))

(deftest resolve-lib-precedence-test
  (is (= "/opt/custom.dylib"
         (bre/resolve-lib {:lib "/opt/custom.dylib"} {bre/lib-env-var "/opt/env.dylib"})))
  (is (= "/opt/env.dylib"
         (bre/resolve-lib {:lib "  "} {bre/lib-env-var "/opt/env.dylib"})))
  (is (= bre/default-lib
         (bre/resolve-lib {} {bre/lib-env-var "  "})))
  (is (false? (bre/ffi-available? {:lib "/nonexistent/libblood_rsi_evidence.dylib"})))
  (is (boolean? (bre/ffi-available?))))

(deftest missing-binary-returns-structured-error-and-rsi-evidence-falls-back
  (let [dir (str (fs/create-temp-dir {:prefix "theseus-bre-miss-"}))
        missing "/nonexistent/path/blood-rsi-evidence"
        t0 (.toEpochMilli (Instant/parse "2026-01-01T12:00:00Z"))
        t1 (.toEpochMilli (Instant/parse "2026-01-02T12:00:00Z"))
        t2 (.toEpochMilli (Instant/parse "2026-01-03T12:00:00Z"))]
    (try
      (spit (str (fs/path dir "2026-01.jsonl"))
            (str (json/generate-string {:session/id "tg-1" :tool "shell" :ok? false
                                        :at t0 :failure/key "shell:old" :failure/label "exit 1"})
                 "\n"
                 (json/generate-string {:session/id "tg-1" :tool "shell" :ok? true :at t1})
                 "\n"))
      (testing "adapter reports :binary-missing cleanly"
        (is (false? (bre/available? {:bin missing})))
        (let [r (bre/scan-windows! dir [[t0 t1] [t1 t2]] {:bin missing})]
          (is (false? (:ok? r)))
          (is (= :cli (:transport r)))
          (is (= :binary-missing (:error r)))
          (is (= missing (:bin r)))
          (is (= :opt (:bin-source r)))))
      (testing "rsi-evidence transparently falls back to pure Babashka when binary absent"
        (let [r (ev/scan-receipt-windows dir [[t0 t1] [t1 t2]]
                                         {:blood-opts {:bin missing}})]
          (is (= :babashka (:engine r)))
          (is (true? (:complete? r)))
          (is (= [1 1] (mapv :total-receipts (:windows r))))
          (is (= 1 (get-in r [:windows 0 :signature-sample :counts "shell:old" :count])))))
      (testing "activation-report with :receipts-dir falls back cleanly when binary absent"
        (let [tool-rows [{:created/at "2026-01-01T12:00:00Z" :session/id "tg-1"
                          :tool/name "shell" :tool/status :error :ok false}
                         {:created/at "2026-01-02T12:00:00Z" :session/id "tg-1"
                          :tool/name "shell" :tool/status :ok :ok true}]
              rep (ev/activation-report "2026-01-02T12:00:00Z"
                                        {:now (Instant/parse "2026-01-03T12:00:00Z")
                                         :tool-rows tool-rows
                                         :receipts-dir dir
                                         :aggregate-tools aggregate-tools-stub
                                         :blood-opts {:bin missing}})]
          (is (= :measured-window (:status rep)))
          (is (= ["shell:old"] (get-in rep [:comparison :signature-deltas :resolved])))))
      (finally
        (fs/delete-tree dir)))))

(deftest temp-fixture-parity-blood-vs-babashka
  (sup/live (bre/available?)
    (let [root (str (fs/create-temp-dir {:prefix "theseus-bre-parity-"}))
          rdir (str (fs/path root "receipts"))
          sdir (str (fs/path root "rsi"))
          d0 "2026-01-01T12:00:00Z"
          d1 "2026-01-02T12:00:00Z"
          d2 "2026-01-03T12:00:00Z"
          d3 "2026-01-04T12:00:00Z"
          m0 (.toEpochMilli (Instant/parse d0))
          m1 (.toEpochMilli (Instant/parse d1))
          m2 (.toEpochMilli (Instant/parse d2))
          m3 (.toEpochMilli (Instant/parse d3))
          windows [[m0 m1] [m1 m2] [m2 m3]]
          prefixes ["chaos" "probe-"]]
      (try
        (fs/create-dirs rdir)
        ;; File 1: multi-tool failures, incomplete receipt (missing failure/key), excluded probe row
        (spit (str (fs/path rdir "2026-01-a.jsonl"))
              (str/join "\n"
                        [(json/generate-string {:session/id "tg-1" :tool "shell" :ok? false
                                                :at m0 :failure/key "shell:timeout" :failure/label "timed out"})
                         (json/generate-string {:session/id "tg-1" :tool "shell" :ok? true :at (+ m0 1000)})
                         (json/generate-string {:session/id "chaos-42" :tool "shell" :ok? false
                                                :at (+ m0 2000) :failure/key "shell:noise"})
                         (json/generate-string {:session/id "tg-2" :tool "edit_file" :ok? false
                                                :at (+ m0 3000) :failure/key "shared:io" :failure/label "io err 1"})
                         (json/generate-string {:session/id "tg-2" :tool "read_file" :ok? false
                                                :at (+ m0 4000)})]))
        ;; File 2: later month / second chunk, multi-tool shared signature owner, blank session
        (spit (str (fs/path rdir "2026-01-b.jsonl"))
              (str/join "\n"
                        [(json/generate-string {:session/id "tg-1" :tool "shell" :ok? true :at m1})
                         (json/generate-string {:session/id "tg-2" :tool "read_file" :ok? false
                                                :at (+ m1 500) :failure/key "shared:io" :failure/label "io err 2"})
                         (json/generate-string {:session/id "   " :tool "shell" :ok? true :at (+ m1 1500)})
                         (json/generate-string {:session/id "probe-9" :tool "shell" :ok? false
                                                :at (+ m2 100) :failure/key "shell:probe"})]))
        ;; Hidden dotfile must be ignored by both engines
        (spit (str (fs/path rdir ".hidden.jsonl"))
              (str (json/generate-string {:session/id "tg-1" :tool "shell" :ok? true :at (+ m0 500)}) "\n"))

        (testing "scan-receipt-windows Blood vs Babashka 100% deep equality on clean fixture"
          (let [b (ev/scan-receipt-windows rdir windows {:exclude-prefixes prefixes :use-blood? true})
                bb (ev/scan-receipt-windows rdir windows {:exclude-prefixes prefixes :use-blood? false})]
            (is (= :blood (:engine b)))
            (is (= :babashka (:engine bb)))
            (is (= (dissoc bb :engine) (dissoc b :engine)))
            (is (true? (:complete? b)))
            (is (= 2 (:files-scanned b)))
            (is (= 2 (:excluded-rows b)))))

        (testing "activation-report, activation-series, and collect! Blood vs Babashka parity"
          (let [tool-rows [{:created/at d0 :session/id "tg-1" :tool/name "shell" :tool/status :error :ok false}
                           {:created/at d0 :session/id "tg-1" :tool/name "shell" :tool/status :ok :ok true}
                           {:created/at d1 :session/id "tg-1" :tool/name "shell" :tool/status :ok :ok true}
                           {:created/at d1 :session/id "   " :tool/name "shell" :tool/status :ok :ok true}]
                base {:now (Instant/parse d3)
                      :tool-rows tool-rows
                      :receipts-dir rdir
                      :exclude-prefixes prefixes
                      :aggregate-tools aggregate-tools-stub
                      :persist? false}]
            (is (= (ev/activation-report d1 (assoc base :use-blood? false))
                   (ev/activation-report d1 (assoc base :use-blood? true))))
            (is (= (ev/activation-series d1 2 (assoc base :use-blood? false))
                   (ev/activation-series d1 2 (assoc base :use-blood? true))))
            (is (= (ev/collect! sdir (assoc base :use-blood? false))
                   (ev/collect! sdir (assoc base :use-blood? true))))))

        (testing "corrupt JSONL line and undated row mark both engines incomplete identically"
          (spit (str (fs/path rdir "2026-01-b.jsonl"))
                "\n{broken json\n{\"session/id\":\"tg-1\",\"tool\":\"shell\",\"ok?\":true}\n"
                :append true)
          (let [b (ev/scan-receipt-windows rdir windows {:exclude-prefixes prefixes :use-blood? true})
                bb (ev/scan-receipt-windows rdir windows {:exclude-prefixes prefixes :use-blood? false})]
            (is (false? (:complete? b)))
            (is (= 1 (:corrupt-lines b)))
            (is (= 1 (:undated-rows b)))
            (is (= (dissoc bb :engine) (dissoc b :engine)))))
        (finally
          (fs/delete-tree root))))))

(deftest ffi-transport-parity-overflow-and-speedup-test
  (is (bre/ffi-available?) "expected libblood_rsi_evidence.dylib to be installed")
  (sup/live (and (bre/ffi-available?) (bre/available?))
    (let [dir (str (fs/create-temp-dir {:prefix "theseus-bre-ffi-"}))
          m0 (.toEpochMilli (Instant/parse "2026-01-01T12:00:00Z"))
          m1 (.toEpochMilli (Instant/parse "2026-01-02T12:00:00Z"))
          m2 (.toEpochMilli (Instant/parse "2026-01-03T12:00:00Z"))
          windows [[m0 m1] [m1 m2]]
          prefixes ["chaos" "probe-"]]
      (try
        (spit (str (fs/path dir "2026-01.jsonl"))
              (str/join "\n"
                        [(json/generate-string {:session/id "tg-1" :tool "shell" :ok? false
                                                :at m0 :failure/key "shell:timeout" :failure/label "timed out"})
                         (json/generate-string {:session/id "tg-1" :tool "shell" :ok? true :at (+ m0 1000)})
                         (json/generate-string {:session/id "chaos-42" :tool "shell" :ok? false
                                                :at (+ m0 2000) :failure/key "shell:noise"})
                         (json/generate-string {:session/id "tg-2" :tool "edit_file" :ok? false
                                                :at (+ m1 500) :failure/key "shared:io" :failure/label "io err"})
                         (json/generate-string {:session/id "probe-1" :tool "shell" :ok? false
                                                :at (+ m1 900) :failure/key "shell:probe"})]))

        (testing "default scan-windows! uses :transport :ffi and :no-ffi? true uses :transport :cli"
          (let [ffi-r (bre/scan-windows! dir windows {:exclude-prefixes prefixes})
                cli-r (bre/scan-windows! dir windows {:exclude-prefixes prefixes :no-ffi? true})
                bb-r (ev/scan-receipt-windows dir windows {:exclude-prefixes prefixes :use-blood? false})]
            (is (true? (:ok? ffi-r)))
            (is (= :blood (:engine ffi-r)))
            (is (= :ffi (:transport ffi-r)))
            (is (true? (:ok? cli-r)))
            (is (= :blood (:engine cli-r)))
            (is (= :cli (:transport cli-r)))
            (is (= (:data cli-r) (:data ffi-r)))
            (is (= (dissoc bb-r :engine) (:data ffi-r)))))

        (testing "overflow retry (:capacity 16) matches CLI and Babashka identically"
          (let [ffi-r (bre/scan-windows! dir windows {:exclude-prefixes prefixes :capacity 16})
                cli-r (bre/scan-windows! dir windows {:exclude-prefixes prefixes :no-ffi? true})]
            (is (true? (:ok? ffi-r)))
            (is (= :ffi (:transport ffi-r)))
            (is (= (:data cli-r) (:data ffi-r)))))

        (testing "FFI is significantly faster than CLI per call"
          ;; Warm up dylib loading and OS page caches
          (is (true? (:ok? (bre/scan-windows! dir windows {:exclude-prefixes prefixes}))))
          (is (true? (:ok? (bre/scan-windows! dir windows {:exclude-prefixes prefixes :no-ffi? true}))))
          (let [ffi-iters 50
                cli-iters 10
                t0 (System/nanoTime)
                _ (dotimes [_ ffi-iters]
                    (bre/scan-windows! dir windows {:exclude-prefixes prefixes}))
                ffi-ns (/ (double (- (System/nanoTime) t0)) ffi-iters)
                t1 (System/nanoTime)
                _ (dotimes [_ cli-iters]
                    (bre/scan-windows! dir windows {:exclude-prefixes prefixes :no-ffi? true}))
                cli-ns (/ (double (- (System/nanoTime) t1)) cli-iters)
                speedup (/ cli-ns (max 1.0 ffi-ns))]
            (println (format "[blood-rsi-evidence FFI vs CLI] ffi=%.3f ms vs cli=%.3f ms (speedup=%.1fx)"
                             (/ ffi-ns 1e6) (/ cli-ns 1e6) speedup))
            (is (>= speedup 15.0)
                (format "expected >=15x FFI speedup over CLI, got %.1fx (ffi=%.3fms cli=%.3fms)"
                        speedup (/ ffi-ns 1e6) (/ cli-ns 1e6)))))
        (finally
          (fs/delete-tree dir))))))

(deftest real-home-parity-and-benchmark
  (let [real-dir "/Users/moe/theseus/state/receipts"]
    (sup/live (and (bre/available?) (fs/directory? real-dir))
      (let [cut (Instant/parse "2026-12-20T00:00:00Z")
            windows (vec (mapcat (fn [d]
                                   (let [be (.minus cut d ChronoUnit/DAYS)
                                         as (.plus cut d ChronoUnit/DAYS)]
                                     [[(.toEpochMilli (.minus be 1 ChronoUnit/DAYS)) (.toEpochMilli be)]
                                      [(.toEpochMilli as) (.toEpochMilli (.plus as 1 ChronoUnit/DAYS))]]))
                                 (range 7)))
            prefixes ["chaos" "c-stale-" "c-staleed-" "c-mt-" "c-pag-" "s-" "sess-" "probe-" "dogfood-"]
            t0 (System/nanoTime)
            blood-res (ev/scan-receipt-windows real-dir windows {:exclude-prefixes prefixes :use-blood? true})
            blood-ms (/ (- (System/nanoTime) t0) 1e6)
            t1 (System/nanoTime)
            bb-res (ev/scan-receipt-windows real-dir windows {:exclude-prefixes prefixes :use-blood? false})
            bb-ms (/ (- (System/nanoTime) t1) 1e6)]
        (println (format "[blood-rsi-evidence real-home 14-window benchmark] blood=%.1f ms vs babashka=%.1f ms (speedup=%.1fx, rows=%d)"
                         blood-ms bb-ms (if (pos? blood-ms) (/ bb-ms blood-ms) 0.0) (:valid-rows blood-res)))
        (is (= :blood (:engine blood-res)))
        (is (= :babashka (:engine bb-res)))
        ;; Live daemon may append new receipts at the end of the file between runs,
        ;; so historical 2026-12-13..2026-12-27 windows must match 100% identically!
        (is (= (:files-scanned bb-res) (:files-scanned blood-res)))
        (is (= (:windows bb-res) (:windows blood-res)))))))
