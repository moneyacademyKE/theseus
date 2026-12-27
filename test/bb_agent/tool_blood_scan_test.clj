(ns bb-agent.tool-blood-scan-test
  "Tests for the `blood_session_scan` tool schema and handler.

  The schema and the handler are checked against each other and against the
  adapter they delegate to: which path gets scanned, which options reach the
  adapter, and what the result looks like. Nothing here runs a native binary
  - the pure Babashka fallback is the deterministic path, and the native path
  is stubbed wherever the receipt shape is what matters."
  (:require [babashka.fs :as fs]
            [bb-agent.blood-session-scan :as session-scan]
            [bb-agent.config :as config]
            [bb-agent.tool.blood :as blood]
            [bb-agent.tool.blood-schema :as schema]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private missing-bin "/nonexistent/dir/definitely-not-a-blood-session-scan")

(def ^:private sample-edn
  "[{:turn/started-at-ms 1 :turn/ok false :turn/progress-halted? true :tool/results [{:tool/name \"shell\" :status :error :error/message \"cannot be cast to java.lang.CharSequence\"} {:tool/name \"edit_file\" :status :denied}]}]")

(defn- with-tmp-dir [f]
  (let [dir (fs/create-temp-dir {:prefix "blood-scan-tool-"})]
    (try (f (str dir))
         (finally (fs/delete-tree dir)))))

(defn- ok-receipt []
  {:ok? true :engine :babashka :data {:files 0}})

(defn- capture-opts
  "Call the handler with `args` while `session-scan/scan!` is stubbed, and
  return the `[path opts]` the stub was called with."
  [args]
  (let [seen (atom nil)]
    (with-redefs [session-scan/scan! (fn [path opts]
                                       (reset! seen [path opts])
                                       (ok-receipt))]
      (blood/run-blood-session-scan-tool args)
      @seen)))

;; --- schema -----------------------------------------------------------------

(deftest scan-schema-declares-optional-arguments
  (let [d schema/session-scan-definition
        p (get-in d [:function :parameters])]
    (testing "it is a function schema the provider can read"
      (is (= "function" (:type d)))
      (is (= "blood_session_scan" (get-in d [:function :name])))
      (is (seq (str/trim (str (get-in d [:function :description])))))
      (is (= "object" (:type p)))
      (is (map? (:properties p))))
    (testing "neither argument is required"
      (is (empty? (:required p)))
      (is (= "string" (get-in p [:properties "path" :type])))
      (is (= "boolean" (get-in p [:properties "no-fallback" :type]))))
    (testing "every argument says what it does"
      (doseq [k ["path" "no-fallback" "bin" "timeout"]]
        (is (seq (str/trim (str (get-in p [:properties k :description]))))
            (str k " has no description"))))))

(deftest scan-schema-ships-beside-the-advertised-store-tools
  (testing "the two store tools still own the advertised set"
    (is (= #{"blood_bankai" "blood_unison"} schema/tool-names))
    (is (= 2 (count schema/definitions))))
  (testing "the scan schema is its own seam, not an advertised store tool"
    (is (not-any? #(= "blood_session_scan" (get-in % [:function :name]))
                  schema/definitions))
    (is (= "blood_session_scan"
           (get-in schema/session-scan-definition [:function :name])))))

;; --- handler: which path gets scanned ---------------------------------------

(deftest scan-handler-uses-the-default-session-path
  (with-redefs [config/home (constantly "/tmp/theseus-home")]
    (testing "no :path means the Theseus session-log directory"
      (let [[path _opts] (capture-opts {})]
        (is (= "/tmp/theseus-home/state/sessions" path))))
    (testing "a blank :path is no path at all"
      (let [[path _opts] (capture-opts {:path "   "})]
        (is (= "/tmp/theseus-home/state/sessions" path))))
    (testing "the result carries the path it scanned"
      (let [r (with-redefs [session-scan/scan! (constantly (ok-receipt))]
                (blood/run-blood-session-scan-tool {}))]
        (is (= "/tmp/theseus-home/state/sessions" (:path r)))))))

(deftest scan-handler-prefers-an-explicit-path
  (let [[path _opts] (capture-opts {:path "/tmp/sessions"})]
    (is (= "/tmp/sessions" path)))
  (let [r (with-redefs [session-scan/scan! (constantly (ok-receipt))]
            (blood/run-blood-session-scan-tool {:path "/tmp/sessions"}))]
    (is (= "/tmp/sessions" (:path r)))))

;; --- handler: the no-fallback flag ------------------------------------------

(deftest scan-handler-reads-the-no-fallback-flag-under-every-spelling
  (doseq [k [:no-fallback :no_fallback :no-fallback?]]
    (let [[_path opts] (capture-opts {k true})]
      (is (true? (:no-fallback? opts))
          (str k " should disable the Babashka fallback")))))

(deftest scan-handler-leaves-the-flag-off-by-default
  (is (nil? (:no-fallback? (second (capture-opts {})))))
  (is (nil? (:no-fallback? (second (capture-opts {:no-fallback false}))))))

(deftest scan-handler-reads-a-text-spelled-flag-honestly
  (testing "a truthy spelling turns the fallback off"
    (doseq [v ["true" "1" "yes" "on"]]
      (let [[_path opts] (capture-opts {:no_fallback v})]
        (is (true? (:no-fallback? opts)) (str "flag " (pr-str v))))))
  (testing "a falsey spelling stays off, never inverted"
    (doseq [v ["false" "0" "no" ""]]
      (let [[_path opts] (capture-opts {:no_fallback v})]
        (is (nil? (:no-fallback? opts)) (str "flag " (pr-str v)))))))

;; --- handler: run opts ------------------------------------------------------

(deftest scan-handler-passes-the-run-opts-through
  (let [[_path opts] (capture-opts {:bin missing-bin :timeout 1234})]
    (is (= missing-bin (:bin opts)))
    (is (= 1234 (:timeout-ms opts))
        "the adapter calls the timeout :timeout-ms")))

;; --- handler: result shapes -------------------------------------------------

(deftest scan-handler-returns-an-ok-result-with-the-counts
  (let [r (with-redefs [session-scan/scan! (constantly {:ok? true
                                                        :engine :babashka
                                                        :data {:files 2 :turns 7 :errors 1}})]
            (blood/run-blood-session-scan-tool {:path "/tmp/sessions"}))]
    (is (= :ok (:status r)))
    (is (= "blood_session_scan" (:tool/name r)))
    (is (true? (:executed? r)))
    (is (= :babashka (:engine r)))
    (is (= {:files 2 :turns 7 :errors 1} (:data r)))
    (is (= "/tmp/sessions" (:path r)))
    (is (string? (:summary r)))
    (is (str/includes? (:summary r) "blood-session-scan"))))

(deftest scan-handler-returns-an-error-result-for-a-failed-scan
  (let [r (with-redefs [session-scan/scan! (constantly {:ok? false
                                                        :engine :babashka
                                                        :error :not-found
                                                        :err "cannot read /tmp/nope"})]
            (blood/run-blood-session-scan-tool {:path "/tmp/nope"}))]
    (is (= :error (:status r)))
    (is (= "blood_session_scan" (:tool/name r)))
    (is (re-find #"cannot read /tmp/nope" (:error/message r)))
    (is (= :not-found (:error r)))
    (is (= "/tmp/nope" (:path r)))))

(deftest scan-handler-reports-a-missing-binary-without-the-fallback
  (let [r (with-redefs [session-scan/scan! (constantly {:ok? false :engine :blood
                                                        :error :binary-missing
                                                        :bin missing-bin
                                                        :err (str "binary not found: " missing-bin)})]
            (blood/run-blood-session-scan-tool {:path "/tmp/sessions" :no-fallback true}))]
    (is (= :error (:status r)))
    (is (= :binary-missing (:error r)))
    (is (false? (:executed? r)))
    (is (re-find #"binary not found" (:error/message r)))))

(deftest scan-handler-never-throws
  (let [r (with-redefs [session-scan/scan! (fn [_ _] (throw (ex-info "scanner died" {})))]
            (blood/run-blood-session-scan-tool {:path "/tmp/sessions"}))]
    (is (= :error (:status r)))
    (is (= "blood_session_scan" (:tool/name r)))
    (is (false? (:executed? r)))
    (is (re-find #"scanner died" (:error/message r)))))

;; --- handler: the real fallback path ----------------------------------------

(deftest scan-handler-counts-real-session-logs-through-the-fallback
  (with-tmp-dir
    (fn [dir]
      (spit (str (fs/path dir "session.edn")) sample-edn)
      (let [r (blood/run-blood-session-scan-tool {:path dir :bin missing-bin})]
        (is (= :ok (:status r)))
        (is (= :babashka (:engine r)))
        (is (= dir (:path r)))
        (is (= 1 (get-in r [:data :files])))
        (is (= 1 (get-in r [:data :turns])))
        (is (= 1 (get-in r [:data :halted_turns])))
        (is (= 1 (get-in r [:data :progress_halted])))
        (is (= 2 (get-in r [:data :tool_results])))
        (is (= 1 (get-in r [:data :errors])))
        (is (= 1 (get-in r [:data :denied])))
        (is (str/includes? (:summary r) "files"))))))

;; --- registry ---------------------------------------------------------------

(deftest scan-handler-registers-itself-beside-the-store-tools
  (testing "its own registry entry points at the public handler"
    (is (= {"blood_session_scan" #'blood/run-blood-session-scan-tool}
           blood/session-scan-handlers)))
  (testing "the name is stated once"
    (is (= "blood_session_scan" blood/scan-tool-name))
    (is (= blood/scan-tool-name
           (get-in schema/session-scan-definition [:function :name]))))
  (testing "the store tools' registry is untouched"
    (is (= #{"blood_bankai" "blood_unison"} (set (keys blood/handlers))))))
