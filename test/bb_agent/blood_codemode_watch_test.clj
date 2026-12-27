(ns bb-agent.blood-codemode-watch-test
  "Tests for the health-watch helper on the Code Mode surface.

  Every test stubs the seam it exercises with `with-redefs`, so no real
  binary is ever invoked. The one round-trip test writes its baseline into a
  temp directory and deletes it again."
  (:require [babashka.fs :as fs]
            [bb-agent.blood-bench :as bench]
            [bb-agent.blood-codemode :as cm]
            [bb-agent.blood-health-watch :as watch]
            [clojure.string :as string]
            [clojure.test :refer [deftest is testing]]))

(def ^:private baseline-path "/tmp/blood-codemode-watch-baseline.edn")

(defn- bench-row
  "One bench row carrying a fixed p50."
  ([label p50] (bench-row label p50 true))
  ([label p50 ok?]
   {:label label
    :bin label
    :ok? ok?
    :stats (when ok? {:samples 5 :min p50 :p50 p50 :p95 p50 :max p50 :mean p50})
    :error (when-not ok? :binary-missing)}))

;; ---------------------------------------------------------------------------
;; watch! delegation
;; ---------------------------------------------------------------------------

(deftest watch!-delegates-to-check-test
  (testing "the one-arity form forwards an empty opts map"
    (let [seen (atom nil)]
      (with-redefs [watch/check! (fn [p o] (reset! seen [p o]) {:ok? true :stub 'check})]
        (is (= {:ok? true :stub 'check} (cm/watch! baseline-path)))
        (is (= [baseline-path {}] @seen)))))
  (testing "the two-arity form forwards the opts untouched"
    (let [seen (atom nil)
          opts {:n 2 :max-regression-pct 10.0}]
      (with-redefs [watch/check! (fn [p o] (reset! seen [p o]) {:ok? true :stub 'check})]
        (is (= {:ok? true :stub 'check} (cm/watch! baseline-path opts)))
        (is (= [baseline-path opts] @seen))))))

(deftest watch!-hands-back-the-check-receipt-test
  (let [result {:ok? false
                :regressions [{:label "theseus" :regression-pct 900.0}]
                :missing []
                :improved []
                :summary "drift: 1 regressions, 0 missing, 0 improved, 0 new labels (max regression 25.0%)"}]
    (with-redefs [watch/check! (fn [_ _] result)]
      (is (= result (cm/watch! baseline-path)))
      (testing "the receipt keeps the watcher's own shape"
        (is (false? (:ok? (cm/watch! baseline-path))))
        (is (= 1 (count (:regressions (cm/watch! baseline-path)))))))))

(deftest watch!-wraps-exceptions-test
  (testing "a throwing checker becomes a failure receipt"
    (with-redefs [watch/check! (fn [_ _] (throw (ex-info "boom" {:why "test"})))]
      (let [r (cm/watch! baseline-path)]
        (is (false? (:ok? r)))
        (is (= :exception (:error r)))
        (is (re-find #"boom" (:err r)))))))

;; ---------------------------------------------------------------------------
;; watch! against a real saved baseline (the bench itself is stubbed)
;; ---------------------------------------------------------------------------

(deftest watch!-reads-a-saved-baseline-test
  (let [dir (str (fs/create-temp-dir {:prefix "blood-codemode-watch"}))]
    (try
      (let [path (str (fs/path dir "baseline.edn"))
            rows [(bench-row "theseus" 10.0)]]
        (watch/save-baseline! path rows)
        (testing "a healthy report against the baseline reads healthy"
          (with-redefs [bench/compare-hybrid! (fn [_] rows)]
            (let [r (cm/watch! path)]
              (is (true? (:ok? r)))
              (is (empty? (:regressions r)))
              (is (empty? (:missing r)))
              (is (= path (:baseline-path r))))))
        (testing "a report slower than the threshold reads as drift"
          (let [slow [(bench-row "theseus" 100.0)]]
            (with-redefs [bench/compare-hybrid! (fn [_] slow)]
              (let [r (cm/watch! path)]
                (is (false? (:ok? r)))
                (is (= 1 (count (:regressions r))))
                (is (= "theseus" (:label (first (:regressions r)))))
                (is (= 10.0 (:baseline-ms (first (:regressions r)))))
                (is (= 100.0 (:current-ms (first (:regressions r)))))))))
        (testing "a binary that stops answering reads as missing"
          (let [gone [(bench-row "theseus" 10.0 false)]]
            (with-redefs [bench/compare-hybrid! (fn [_] gone)]
              (let [r (cm/watch! path)]
                (is (false? (:ok? r)))
                (is (= 1 (count (:missing r))))
                (is (= "theseus" (:label (first (:missing r))))))))))
      (finally
        (fs/delete-tree dir)))))

(deftest watch!-without-a-baseline-reads-healthy-test
  (let [dir (str (fs/create-temp-dir {:prefix "blood-codemode-watch-empty"}))
        path (str (fs/path dir "never-written.edn"))]
    (try
      (with-redefs [bench/compare-hybrid! (fn [_] [(bench-row "theseus" 10.0)])]
        (let [r (cm/watch! path)]
          (is (true? (:ok? r)))
          (is (re-find #"no baseline" (:summary r)))))
      (finally
        (fs/delete-tree dir)))))

;; ---------------------------------------------------------------------------
;; helpers-doc
;; ---------------------------------------------------------------------------

(deftest helpers-doc-covers-watch-test
  (let [doc cm/helpers-doc
        lines (string/split-lines doc)]
    (testing "watch! has its own described line"
      (is (some #(re-find #"^\s*watch!\s+\S" %) lines)
          "no description line for watch!"))
    (testing "the doc names watch!"
      (is (re-find #"watch!" doc)))))

;; ---------------------------------------------------------------------------
;; bindings-map
;; ---------------------------------------------------------------------------

(deftest bindings-map-exposes-watch-test
  (let [m (cm/bindings-map)]
    (testing "watch! is injected"
      (is (contains? m 'watch!))
      (is (fn? (get m 'watch!))))
    (testing "the injected watch! reaches the checker"
      (with-redefs [watch/check! (fn [p _] {:baseline p})]
        (is (= {:baseline baseline-path} ((get m 'watch!) baseline-path)))))
    (testing "the injected watch! forwards both arguments"
      (let [seen (atom nil)]
        (with-redefs [watch/check! (fn [p o] (reset! seen [p o]) {:ok? true})]
          ((get m 'watch!) baseline-path {:n 3})
          (is (= [baseline-path {:n 3}] @seen)))))
    (testing "an injected watch! degrades instead of throwing"
      (with-redefs [watch/check! (fn [_ _] (throw (ex-info "boom" {})))]
        (let [r ((get m 'watch!) baseline-path)]
          (is (false? (:ok? r)))
          (is (= :exception (:error r))))))))
