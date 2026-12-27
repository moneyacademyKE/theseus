(ns bb-agent.tool-blood-schema-wiring-test
  "Wiring gate for the Blood tool schemas inside `bb-agent.tools`.

  `bb-agent.tool-blood-schema-test` gates the schemas THEMSELVES (action enums
  against the dispatcher, required arguments, aliases). THIS gate answers the
  wiring question those tests cannot see: are `blood_bankai` and
  `blood_unison` actually advertised to the provider (present in
  `tools/definitions`) and shipped dormant (listed in `tools/optional-tools`,
  so they stay out of the default prompt and reach the model through
  `discover_tools` once the owner opts in)?"
  (:require [bb-agent.tools :as tools]
            [bb-agent.tool.blood-schema :as blood-schema]
            [clojure.test :refer [deftest is testing]]))

(def ^:private blood-tool-names
  "The tool names the Blood schemas describe."
  ["blood_bankai" "blood_unison"])

(defn- advertised-names
  "The tool names `tools/definitions` advertises to the provider."
  []
  (set (map #(get-in % [:function :name]) tools/definitions)))

(defn- active-names
  "The tool names a turn actually advertises under `cfg`."
  [cfg]
  (set (map #(get-in % [:function :name]) (tools/active-definitions cfg))))

(deftest blood-tool-schemas-are-advertised-in-tools-definitions
  (doseq [n blood-tool-names]
    (testing (str n " is advertised in tools/definitions")
      (is (contains? (advertised-names) n)))))

(deftest advertised-blood-definitions-are-the-schema-modules-own
  (testing "the Blood definitions in tools/definitions are the schema module's"
    (is (= blood-schema/tool-names
           (set (map #(get-in % [:function :name]) blood-schema/definitions))))
    (is (every? (fn [d]
                  (contains? (advertised-names) (get-in d [:function :name])))
                blood-schema/definitions))))

(deftest blood-tools-are-listed-as-optional-tools
  (doseq [n blood-tool-names]
    (testing (str n " is an optional tool")
      (is (contains? tools/optional-tools n))))
  (testing "the pre-existing optional tools stay optional"
    (is (every? tools/optional-tools ["web_search" "browser_read" "a2a_task"]))))

(deftest blood-tools-stay-out-of-the-default-prompt
  (testing "not advertised when the owner has not opted in"
    (let [names (active-names {})]
      (is (not (contains? names "blood_bankai")))
      (is (not (contains? names "blood_unison")))))
  (testing "advertised once the owner opts in"
    (let [names (active-names {:tools/enable-optional ["blood_bankai" "blood_unison"]})]
      (is (contains? names "blood_bankai"))
      (is (contains? names "blood_unison")))))

(deftest discover-tools-finds-the-blood-tools-when-enabled
  (let [cfg {:tools/enable-optional ["blood_bankai" "blood_unison"]
             :tools/defer-optional true}
        found (set (map #(get-in % [:function :name]) (tools/search-deferred-tools cfg "blood")))]
    (is (contains? found "blood_bankai"))
    (is (contains? found "blood_unison"))))

(deftest blood-tools-are-dormant-until-opted-in
  (is (true? (tools/dormant? {} "blood_bankai")))
  (is (true? (tools/dormant? {} "blood_unison")))
  (is (false? (tools/dormant? {:tools/enable-optional ["blood_bankai"]} "blood_bankai")))
  (is (false? (tools/dormant? {:tools/enable-optional ["blood_unison"]} "blood_unison"))))