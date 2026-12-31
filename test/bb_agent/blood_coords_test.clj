(ns bb-agent.blood-coords-test
  (:require [bb-agent.test-support :refer [live]]
            [babashka.fs :as fs]
            [bb-agent.blood-coords :as bc]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- with-tmp-dirs [f]
  (let [root (fs/create-temp-dir {:prefix "blood-coords-test-"})
        brain (fs/path root "brain")
        repo (fs/path root "repo")]
    (fs/create-dirs brain)
    (fs/create-dirs (fs/path repo "src"))
    (try (f (str brain) (str repo))
         (finally (fs/delete-tree root)))))

(defn- seed-fixture! [brain repo]
  (spit (str (fs/path repo "src" "core.clj"))
        "(ns core)\n(defn hi [] :ok)\n(defn bye [] :done)\n")
  (spit (str (fs/path brain "notes.md"))
        (str "# Coordinate checks\n"
             "Valid single ref: `src/core.clj:2`\n"
             "Valid range ref: `src/core.clj:L1-L3`\n"
             "Missing file ref: `src/missing.clj:10`\n"
             "Out of bounds ref: `src/core.clj:99`\n"
             "```clojure\n"
             "; ignored inside fence: src/also_missing.clj:42\n"
             "```\n")))

(deftest resolve-bin-precedence-test
  (is (= "/opt/custom-coords"
         (bc/resolve-bin {:bin "/opt/custom-coords"} {bc/bin-env-var "/opt/env-coords"})))
  (is (= "/opt/env-coords"
         (bc/resolve-bin {:bin "  "} {bc/bin-env-var "/opt/env-coords"})))
  (is (= (bc/default-bin)
         (bc/resolve-bin {} {bc/bin-env-var "  "}))))

(deftest resolve-lib-precedence-test
  (is (= "/opt/custom-coords.dylib"
         (bc/resolve-lib {:lib "/opt/custom-coords.dylib"} {bc/lib-env-var "/opt/env-coords.dylib"})))
  (is (= "/opt/env-coords.dylib"
         (bc/resolve-lib {:lib "  "} {bc/lib-env-var "/opt/env-coords.dylib"})))
  (is (= bc/default-lib
         (bc/resolve-lib {} {bc/lib-env-var "  "}))))

(deftest available-checks-executable-and-lib-test
  (is (false? (bc/available? {:bin "/nonexistent/blood-coords"})))
  (is (boolean? (bc/available?)))
  (is (false? (bc/ffi-available? {:lib "/nonexistent/libblood_coords.dylib"})))
  (is (boolean? (bc/ffi-available?))))

(deftest no-fallback-returns-binary-missing-test
  (let [r (bc/audit! "/tmp" "/tmp" {:bin "/nonexistent/blood-coords" :no-fallback? true})]
    (is (false? (:ok? r)))
    (is (= :binary-missing (:error r)))
    (is (str/includes? (bc/format-report r) "failed"))))

(deftest fallback-audit-classifies-valid-missing-and-oob-test
  (with-tmp-dirs
    (fn [brain repo]
      (seed-fixture! brain repo)
      (let [r (bc/audit! brain repo {:bin "/nonexistent/blood-coords"})
            d (:data r)]
        (is (:ok? r))
        (is (= :babashka (:engine r)))
        (is (= 1 (:files_scanned d)))
        (is (= 4 (:refs_checked d)))
        (is (= 2 (:ok_count d)))
        (is (= 2 (:unsupported_count d)))
        (is (= #{"file_not_found" "line_out_of_bounds"}
               (set (map :reason (:unsupported d)))))
        (is (str/includes? (bc/format-report r) "[babashka]"))
        (is (str/includes? (bc/format-report r) "file_not_found"))
        (is (str/includes? (bc/format-report r) "line_out_of_bounds"))))))

(deftest native-audit-and-fallback-agree-on-fixture-test
  (live (bc/available?)
    (with-tmp-dirs
      (fn [brain repo]
        (seed-fixture! brain repo)
        (let [native (bc/audit! brain repo)
              fallback (bc/audit! brain repo {:bin "/nonexistent/blood-coords"})]
          (testing "native Blood engine passes fixture and matches Babashka fallback"
            (is (:ok? native))
            (is (= :blood (:engine native)))
            (is (= 1 (get-in native [:data :files_scanned])))
            (is (= 4 (get-in native [:data :refs_checked])))
            (is (= 2 (get-in native [:data :ok_count])))
            (is (= 2 (get-in native [:data :unsupported_count])))
            (is (= (:data native) (:data fallback))))
          (is (str/includes? (bc/format-report native) "[blood]")))))))

(deftest ffi-transport-parity-overflow-and-speedup-test
  (is (bc/ffi-available?) "expected libblood_coords.dylib to be installed")
  (live (and (bc/ffi-available?) (bc/available?))
    (with-tmp-dirs
      (fn [brain repo]
        (seed-fixture! brain repo)
        (testing "default audit! uses :transport :ffi and :no-ffi? true uses :transport :cli"
          (let [ffi-r (bc/audit! brain repo)
                cli-r (bc/audit! brain repo {:no-ffi? true})]
            (is (:ok? ffi-r))
            (is (= :blood (:engine ffi-r)))
            (is (= :ffi (:transport ffi-r)))
            (is (:ok? cli-r))
            (is (= :blood (:engine cli-r)))
            (is (= :cli (:transport cli-r)))
            (is (= (:data ffi-r) (:data cli-r)))))
        (testing "FFI handles overflow retry via small :capacity 16"
          (let [ffi-r (bc/audit! brain repo {:capacity 16})
                cli-r (bc/audit! brain repo {:no-ffi? true})]
            (is (:ok? ffi-r))
            (is (= :ffi (:transport ffi-r)))
            (is (= (:data ffi-r) (:data cli-r)))))
        (testing "FFI handles missing directory with :not-found"
          (let [r (bc/audit! "/nonexistent/blood-coords-brain" repo)]
            (is (false? (:ok? r)))
            (is (= :blood (:engine r)))
            (is (= :ffi (:transport r)))
            (is (= :not-found (:error r)))))
        (testing "FFI is at least 20x faster than CLI subprocess"
          (dotimes [_ 5]
            (bc/audit! brain repo)
            (bc/audit! brain repo {:no-ffi? true}))
          (let [iters 30
                t0 (System/nanoTime)
                _ (dotimes [_ iters] (bc/audit! brain repo))
                ffi-ns (- (System/nanoTime) t0)
                t1 (System/nanoTime)
                _ (dotimes [_ iters] (bc/audit! brain repo {:no-ffi? true}))
                cli-ns (- (System/nanoTime) t1)
                speedup (/ (double cli-ns) (double (max 1 ffi-ns)))]
            (is (>= speedup 20.0)
                (format "expected >=20x FFI speedup over CLI, got %.2fx (ffi=%.3fms cli=%.3fms)"
                        speedup (/ ffi-ns 1e6 iters) (/ cli-ns 1e6 iters)))))))))
