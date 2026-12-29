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

(deftest available-checks-executable-test
  (is (false? (bc/available? {:bin "/nonexistent/blood-coords"})))
  (is (boolean? (bc/available?))))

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
          (testing "native Blood binary passes fixture and matches Babashka fallback"
            (is (:ok? native))
            (is (= :blood (:engine native)))
            (is (= 1 (get-in native [:data :files_scanned])))
            (is (= 4 (get-in native [:data :refs_checked])))
            (is (= 2 (get-in native [:data :ok_count])))
            (is (= 2 (get-in native [:data :unsupported_count])))
            (is (= (:data native) (:data fallback))))
          (is (str/includes? (bc/format-report native) "[blood]")))))))
