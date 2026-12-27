(ns bb-agent.blood-codemode-brain-test
  "Tests for `search-brain!`, the brain-corpus search helper on the Code Mode
  surface.

  Every adapter call is stubbed with `with-redefs`, so nothing here reads the
  real brain corpus or shells out to the native binary."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as str]
            [bb-agent.blood-brain-search :as brain-search]
            [bb-agent.blood-codemode :as cm]
            [bb-agent.config :as config]))

;; ---------------------------------------------------------------------------
;; Delegation to the search adapter
;; ---------------------------------------------------------------------------

(deftest search-brain-delegation-test
  (testing "the three-arity form hands dir, query and opts over unchanged"
    (let [calls (atom [])
          receipt {:ok? true :engine :babashka
                   :data {:files_scanned 2 :total_hits 1
                          :hits [{:path "/corpus/a.md" :score 12}]}}]
      (with-redefs [brain-search/search! (fn [dir query opts]
                                            (swap! calls conj [dir query opts])
                                            receipt)]
        (let [r (cm/search-brain! "/corpus" "class of defect" {:limit 3})]
          (testing "the adapter receipt comes back untouched"
            (is (identical? receipt r)))
          (testing "the adapter saw exactly what the caller passed"
            (is (= [["/corpus" "class of defect" {:limit 3}]] @calls)))))))
  (testing "the two-arity form searches the named directory with empty opts"
    (let [calls (atom [])]
      (with-redefs [brain-search/search! (fn [dir query opts]
                                           (swap! calls conj [dir query opts])
                                           {:ok? true})]
        (cm/search-brain! "/corpus" "repl")
        (is (= [["/corpus" "repl" {}]] @calls)))))
  (testing "an adapter failure receipt is handed back verbatim"
    (let [receipt {:ok? false :engine :blood :error :binary-missing :err "no binary"}]
      (with-redefs [brain-search/search! (fn [& _] receipt)]
        (is (identical? receipt (cm/search-brain! "/corpus" "q")))))))

(deftest search-brain-default-dir-test
  (testing "the one-arity form searches the brain directory under the home"
    (let [calls (atom [])]
      (with-redefs [config/home (fn [] "/data/home")
                    brain-search/search! (fn [dir query opts]
                                           (swap! calls conj [dir query opts])
                                           {:ok? true})]
        (cm/search-brain! "brain query")
        (is (= [["/data/home/brain" "brain query" {}]] @calls)))))
  (testing "the default directory is read per call, not captured at load time"
    (let [calls (atom [])]
      (with-redefs [brain-search/search! (fn [dir query opts]
                                           (swap! calls conj [dir query opts])
                                           {:ok? true})]
        (cm/search-brain! "q")
        (is (= [(str (config/home) "/brain") "q" {}] (first @calls))))))
  (testing "an explicit directory wins over the default"
    (let [calls (atom [])]
      (with-redefs [config/home (fn [] "/data/home")
                    brain-search/search! (fn [dir query opts]
                                           (swap! calls conj [dir query opts])
                                           {:ok? true})]
        (cm/search-brain! "/elsewhere" "q")
        (is (= [["/elsewhere" "q" {}]] @calls))))))

;; ---------------------------------------------------------------------------
;; Graceful degradation: a throwing adapter is a value, not an exception
;; ---------------------------------------------------------------------------

(deftest search-brain-failure-is-a-value-test
  (testing "a throwing search adapter becomes a failure receipt"
    (with-redefs [brain-search/search! (fn [& _] (throw (ex-info "boom" {:why "test"})))]
      (let [r (cm/search-brain! "/corpus" "q")]
        (is (false? (:ok? r)))
        (is (= :exception (:error r)))
        (is (re-find #"boom" (:err r))))))
  (testing "the one-arity form is guarded too"
    (with-redefs [brain-search/search! (fn [& _] (throw (ex-info "boom" {})))]
      (let [r (cm/search-brain! "q")]
        (is (false? (:ok? r)))
        (is (= :exception (:error r)))
        (is (re-find #"boom" (:err r))))))
  (testing "a non-string throwable still becomes a receipt"
    (with-redefs [brain-search/search! (fn [& _] (throw (RuntimeException. "kaput")))]
      (let [r (cm/search-brain! "/corpus" "q")]
        (is (false? (:ok? r)))
        (is (= :exception (:error r)))
        (is (re-find #"kaput" (:err r)))))))

;; ---------------------------------------------------------------------------
;; The helper is part of the injected surface
;; ---------------------------------------------------------------------------

(deftest search-brain-injection-test
  (testing "the bindings map exposes search-brain!"
    (is (contains? (cm/bindings-map) 'search-brain!)))
  (testing "the injected fn calls the helper it names"
    (with-redefs [cm/search-brain! (fn [& args] (vec args))]
      (is (= ["/corpus" "q" {:limit 2}]
             ((get (cm/bindings-map) 'search-brain!) "/corpus" "q" {:limit 2})))))
  (testing "the injected fn forwards a one-argument call"
    (with-redefs [cm/search-brain! (fn [& args] (vec args))]
      (is (= ["q"] ((get (cm/bindings-map) 'search-brain!) "q")))))
  (testing "helpers-doc names the helper"
    (is (re-find #"search-brain!" cm/helpers-doc))
    (is (some #(re-find #"^\s*search-brain!\s+\S" %)
              (str/split-lines cm/helpers-doc)))))
