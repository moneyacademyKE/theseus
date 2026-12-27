(ns bb-agent.blood-scan-tool-wiring-test
  "Wiring gate for the `blood_session_scan` tool.

  `bb-agent.tool-blood-scan-test` gates the schema and the handler IN
  ISOLATION. This gate answers the wiring question those tests cannot see:
  is the scan tool actually ADVERTISED to the provider (present in
  `tools/definitions`), shipped DORMANT (listed in `tools/optional-tools`, so
  it stays out of the default prompt and reaches the model through
  `discover_tools` once the owner opts in), and EXECUTABLE through
  `tool/handle-tool-request`?

  The store tools' seam is the model to follow: `blood_bankai` and
  `blood_unison` are advertised, optional, dormant by default, and refused at
  dispatch until the owner names them in `:tools/enable-optional`."
  (:require [bb-agent.blood-session-scan :as session-scan]
            [bb-agent.tool :as tool]
            [bb-agent.tool.blood :as blood]
            [bb-agent.tool.blood-schema :as blood-schema]
            [bb-agent.tool.common :as common]
            [bb-agent.tools :as tools]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private scan-tool-name
  "The tool name under test — stated once, and checked against both seams."
  "blood_session_scan")

(defn- advertised-names
  "The tool names `tools/definitions` advertises to the provider."
  []
  (set (map #(get-in % [:function :name]) tools/definitions)))

(defn- active-names
  "The tool names a turn actually advertises under `cfg`."
  [cfg]
  (set (map #(get-in % [:function :name]) (tools/active-definitions cfg))))

(defn- advertised-definition
  "The `tools/definitions` entry for one tool name, or nil."
  [name]
  (some #(when (= name (get-in % [:function :name])) %) tools/definitions))

(defn- enabled-cfg
  "A config where the owner has opted into the scan tool."
  []
  {:tools/enable-optional [scan-tool-name]})

;; ---------------------------------------------------------------------------
;; 1. Advertised: the provider is offered the tool
;; ---------------------------------------------------------------------------

(deftest scan-tool-is-advertised-in-tools-definitions
  (testing "the provider is offered the scan tool"
    (is (contains? (advertised-names) scan-tool-name)))
  (testing "the advertised schema IS the schema module's own"
    (is (= blood-schema/session-scan-definition
           (advertised-definition scan-tool-name))))
  (testing "it is a well-formed function definition"
    (let [d (advertised-definition scan-tool-name)]
      (is (= "function" (:type d)))
      (is (string? (get-in d [:function :description])))
      (is (= "object" (get-in d [:function :parameters :type])))
      (is (map? (get-in d [:function :parameters :properties])))))
  (testing "the store tools' advertised set is untouched"
    (is (contains? (advertised-names) "blood_bankai"))
    (is (contains? (advertised-names) "blood_unison"))))

;; ---------------------------------------------------------------------------
;; 2. Dormant by default: the owner opts in
;; ---------------------------------------------------------------------------

(deftest scan-tool-is-an-optional-tool-and-stays-dormant-by-default
  (testing "it ships dormant, like its Blood siblings"
    (is (contains? tools/optional-tools scan-tool-name)))
  (testing "it is absent from the default prompt"
    (is (not (contains? (active-names {}) scan-tool-name))))
  (testing "it is refused at dispatch until the owner opts in"
    (is (true? (tools/dormant? {} scan-tool-name)))
    (is (false? (tools/dormant? (enabled-cfg) scan-tool-name)))))

(deftest scan-tool-appears-once-the-owner-opts-in
  (testing "opted in, it joins the advertised tool list"
    (is (contains? (active-names (enabled-cfg)) scan-tool-name)))
  (testing "opting into the scan tool does not enable the store tools"
    (let [names (active-names (enabled-cfg))]
      (is (not (contains? names "blood_bankai")))
      (is (not (contains? names "blood_unison"))))))

;; ---------------------------------------------------------------------------
;; 3. Discoverable: discover_tools finds it
;; ---------------------------------------------------------------------------

(deftest discover-tools-finds-the-scan-tool-when-it-is-enabled
  (let [cfg {:tools/enable-optional [scan-tool-name]
             :tools/defer-optional true}
        found (set (map #(get-in % [:function :name])
                        (tools/search-deferred-tools cfg "blood")))]
    (is (contains? found scan-tool-name)
        "a keyword search names the deferred scan tool"))
  (testing "a query naming the tool finds it too"
    (let [cfg {:tools/enable-optional [scan-tool-name]
               :tools/defer-optional true}
          found (set (map #(get-in % [:function :name])
                          (tools/search-deferred-tools cfg "session scan")))]
      (is (contains? found scan-tool-name))))
  (testing "the discover_tools handler reports it to the model"
    (let [r (tool/handle-tool-request {:tool/name "discover_tools"
                                        :tool/args {:query "blood"}
                                        :approval/policy :auto-all}
                                       {:tools/enable-optional [scan-tool-name]
                                        :tools/defer-optional true})]
      (is (= :ok (:status r)))
      (is (str/includes? (str (:discovered r)) scan-tool-name)))))

;; ---------------------------------------------------------------------------
;; 4. Executable: handle-tool-request runs it
;; ---------------------------------------------------------------------------

(deftest handle-tool-request-executes-the-scan-tool
  (let [seen (atom nil)
        r (with-redefs [session-scan/scan! (fn [path opts]
                                             (reset! seen [path opts])
                                             {:ok? true
                                              :engine :babashka
                                              :data {:files 1 :turns 2}})]
              (tool/handle-tool-request
               {:tool/name scan-tool-name
                :tool/args {:path "/tmp/scan-fixture" :no-fallback true}
                :approval/policy :auto-all}
               (enabled-cfg)))]
    (testing "the request executes — the handler is registered"
      (is (= :ok (:status r)))
      (is (= scan-tool-name (:tool/name r)))
      (is (true? (:executed? r)))
      (is (not (re-find #"Unknown tool" (str (:error/message r))))))
    (testing "the args reach the adapter"
      (is (= "/tmp/scan-fixture" (first @seen)))
      (is (true? (:no-fallback? (second @seen)))))))

(deftest handle-tool-request-refuses-the-dormant-scan-tool
  (let [r (tool/handle-tool-request {:tool/name scan-tool-name
                                      :tool/args {:path "/tmp/scan-fixture"}
                                      :approval/policy :auto-all}
                                     {})]
    (is (= :denied (:status r)))
    (is (= :dormant (:denial/source r)))
    (is (false? (:executed? r)))))

;; ---------------------------------------------------------------------------
;; 5. The name and the handler are stated once
;; ---------------------------------------------------------------------------

(deftest the-scan-tool-name-and-handler-are-stated-once
  (testing "the schema module, the handler module and this test agree"
    (is (= scan-tool-name blood-schema/session-scan-tool-name))
    (is (= scan-tool-name blood/scan-tool-name)))
  (testing "the registry entry points at the public handler"
    (is (= #'blood/run-blood-session-scan-tool
           (get blood/session-scan-handlers scan-tool-name))))
  (testing "the store tools' registry is untouched"
    (is (= #{"blood_bankai" "blood_unison"} (set (keys blood/handlers))))))

(deftest the-advertised-schema-heals-a-text-spelled-flag
  (testing "now that the tool is advertised, the registry heal reaches it"
    (is (false? (:no-fallback (common/heal-args scan-tool-name {:no-fallback "false"}))))
    (is (true? (:no-fallback (common/heal-args scan-tool-name {:no-fallback "true"}))))))
