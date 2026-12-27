(ns bb-agent.blood-codemode-scan-test
  "The scan-sessions! helper of bb-agent.blood-codemode: delegation to
  bb-agent.blood-session-scan/scan!, options forwarding, receipt passthrough,
  graceful failure, and exposure through helpers-doc and bindings-map."
  (:require [babashka.fs :as fs]
            [bb-agent.blood-codemode :as cm]
            [bb-agent.blood-session-scan :as scan]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private sample-edn
  (str "[{:turn/started-at-ms 1 :turn/ok false :turn/progress-halted? true"
       " :tool/results ["
       "{:tool/name \"shell\" :status :error :error/message \"cannot be cast to java.lang.CharSequence\"} "
       "{:tool/name \"edit_file\" :status :denied} "
       "{:tool/name \"edit_file\" :status :error :error/message \"old_text not found\"} "
       "{:tool/name \"write_file\" :status :error :error/message \"Refused: invalid Clojure syntax\"} "
       "{:tool/name \"telegram_send_file\" :status :error :error/message \"this turn has no chat binding\"}]"
       "}]"))

(defn- with-tmp-dir [f]
  (let [dir (fs/create-temp-dir {:prefix "blood-codemode-scan-"})]
    (try (f (str dir))
         (finally (fs/delete-tree dir)))))

;; ---------------------------------------------------------------------------
;; Delegation
;; ---------------------------------------------------------------------------

(deftest scan-sessions-delegates-test
  (testing "the one-arity form delegates with empty opts"
    (with-redefs [scan/scan! (fn [path opts] {:ok? true :path path :opts opts})]
      (is (= {:ok? true :path "/tmp/sessions" :opts {}}
             (cm/scan-sessions! "/tmp/sessions")))))
  (testing "the two-arity form forwards path and opts unchanged"
    (let [seen (atom nil)]
      (with-redefs [scan/scan! (fn [path opts] (reset! seen [path opts]) {:ok? true})]
        (cm/scan-sessions! "/tmp/sessions" {:no-fallback? true :timeout-ms 250})
        (is (= ["/tmp/sessions" {:no-fallback? true :timeout-ms 250}] @seen)))))
  (testing "the scanner receipt is handed back verbatim"
    (let [receipt {:ok? true :engine :blood :data {:files 2 :turns 7}}]
      (with-redefs [scan/scan! (fn [_ _] receipt)]
        (is (= receipt (cm/scan-sessions! "/tmp")))))))

(deftest scan-sessions-failure-receipt-passthrough-test
  (testing "a scanner failure receipt arrives intact, with no re-wrapping"
    (let [failure {:ok? false :engine :blood :error :binary-missing :bin "/nope"}]
      (with-redefs [scan/scan! (fn [_ _] failure)]
        (is (= failure (cm/scan-sessions! "/tmp" {:no-fallback? true})))))))

;; ---------------------------------------------------------------------------
;; Graceful degradation
;; ---------------------------------------------------------------------------

(deftest scan-sessions-throwing-adapter-test
  (testing "a throwing scanner becomes a failure receipt, not an exception"
    (with-redefs [scan/scan! (fn [_ _] (throw (ex-info "scan boom" {:why :test})))]
      (let [r (cm/scan-sessions! "/tmp")]
        (is (false? (:ok? r)))
        (is (= :exception (:error r)))
        (is (re-find #"scan boom" (:err r))))))
  (testing "the opts arity degrades the same way"
    (with-redefs [scan/scan! (fn [_ _] (throw (RuntimeException. "nope")))]
      (let [r (cm/scan-sessions! "/tmp" {:no-fallback? true})]
        (is (false? (:ok? r)))
        (is (= :exception (:error r)))
        (is (re-find #"nope" (:err r)))))))

;; ---------------------------------------------------------------------------
;; Exposure through bindings-map and helpers-doc
;; ---------------------------------------------------------------------------

(deftest scan-sessions-in-bindings-map-test
  (let [m (cm/bindings-map)]
    (testing "bindings-map injects scan-sessions! as a plain fn"
      (is (contains? m 'scan-sessions!))
      (is (fn? (get m 'scan-sessions!))))
    (testing "the injected fn forwards its arguments to the helper"
      (with-redefs [cm/scan-sessions! (fn [& args] (vec args))]
        (is (= ["/tmp/sessions" {:no-fallback? true}]
               ((get (cm/bindings-map) 'scan-sessions!) "/tmp/sessions" {:no-fallback? true})))))
    (testing "the injected fn is late-bound: a redefined adapter still takes effect"
      (with-redefs [scan/scan! (fn [path opts] {:ok? true :engine :blood :path path :opts opts})]
        (is (= {:ok? true :engine :blood :path "/tmp" :opts {}}
               ((get (cm/bindings-map) 'scan-sessions!) "/tmp")))))))

(deftest scan-sessions-in-helpers-doc-test
  (let [lines (str/split-lines cm/helpers-doc)]
    (testing "helpers-doc carries a described line for scan-sessions!"
      (is (some #(re-find #"^\s*scan-sessions!\s+\S" %) lines)))
    (testing "the doc names it as a scanner over session logs"
      (is (re-find #"scan-sessions!.*[Ss]ession" cm/helpers-doc)))))

;; ---------------------------------------------------------------------------
;; End to end: the helper reaches the real adapter (pure-Babashka fallback)
;; ---------------------------------------------------------------------------

(deftest scan-sessions-end-to-end-fallback-test
  (with-tmp-dir
    (fn [dir]
      (spit (str (fs/path dir "sample.edn")) sample-edn)
      (let [r (cm/scan-sessions! dir {:bin "/nonexistent/blood-session-scan"})]
        (testing "the helper returns the scanner's own receipt"
          (is (:ok? r))
          (is (= :babashka (:engine r))))
        (testing "the counts match the markers in the session file"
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

(deftest scan-sessions-missing-path-test
  (testing "a path that is neither an .edn file nor a directory is a value"
    (let [r (cm/scan-sessions! "/nonexistent/theseus/sessions"
                               {:bin "/nonexistent/blood-session-scan"})]
      (is (false? (:ok? r)))
      (is (= :not-found (:error r))))))
