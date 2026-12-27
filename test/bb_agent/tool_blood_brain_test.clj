(ns bb-agent.tool-blood-brain-test
  "Tests for the `blood_brain_search` tool: its schema, its handler, and how it
  is wired into the advertised tool registry.

  The schema and the handler are checked against each other and against the
  adapter they delegate to: which directory gets searched, which options reach
  the adapter, and what the result looks like. No native binary is required —
  the pure Babashka fallback is the deterministic path, and the native path is
  stubbed wherever the receipt shape is what matters."
  (:require [babashka.fs :as fs]
            [bb-agent.blood-brain-search :as brain-search]
            [bb-agent.config :as config]
            [bb-agent.tool :as tool]
            [bb-agent.tool.blood :as blood]
            [bb-agent.tool.blood-schema :as schema]
            [bb-agent.tools :as tools]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private brain-tool-name "blood_brain_search")

(def ^:private missing-bin
  "/nonexistent/dir/definitely-not-a-blood-brain-search")

(defn- with-tmp-dir [f]
  (let [dir (fs/create-temp-dir {:prefix "blood-brain-tool-"})]
    (try (f (str dir))
         (finally (fs/delete-tree dir)))))

(defn- ok-receipt []
  {:ok? true
   :engine :babashka
   :data {:files_scanned 1 :total_hits 0 :hits []}})

(defn- capture-call
  "Call the handler with `args` while `brain-search/search!` is stubbed, and
  return the `[dir query opts]` the stub was called with."
  [args]
  (let [seen (atom nil)]
    (with-redefs [brain-search/search! (fn [dir query opts]
                                         (reset! seen [dir query opts])
                                         (ok-receipt))]
      (blood/run-blood-brain-search-tool args)
      @seen)))

;; --- schema -----------------------------------------------------------------

(deftest brain-search-schema-declares-its-arguments
  (let [d schema/brain-search-definition
        p (get-in d [:function :parameters])]
    (testing "it is a function schema the provider can read"
      (is (= "function" (:type d)))
      (is (= brain-tool-name (get-in d [:function :name])))
      (is (seq (str/trim (str (get-in d [:function :description])))))
      (is (= "object" (:type p)))
      (is (map? (:properties p))))
    (testing "only the query is required"
      (is (= ["query"] (vec (:required p))))
      (is (= "string" (get-in p [:properties "query" :type]))))
    (testing "the optional arguments carry their declared types"
      (is (= "string" (get-in p [:properties "dir" :type])))
      (is (= "integer" (get-in p [:properties "limit" :type])))
      (is (= "boolean" (get-in p [:properties "no_fallback" :type]))))
    (testing "every argument says what it does"
      (doseq [k ["query" "dir" "limit" "no_fallback" "bin" "timeout"]]
        (is (seq (str/trim (str (get-in p [:properties k :description]))))
            (str k " has no description"))))))

(deftest brain-search-schema-ships-beside-the-advertised-store-tools
  (testing "the two store tools still own the advertised set"
    (is (= #{"blood_bankai" "blood_unison"} schema/tool-names))
    (is (= 2 (count schema/definitions))))
  (testing "the brain-search schema is its own seam, not an advertised store tool"
    (is (not-any? #(= brain-tool-name (get-in % [:function :name]))
                  schema/definitions))
    (is (= brain-tool-name
           (get-in schema/brain-search-definition [:function :name])))))

;; --- handler: which directory gets searched ---------------------------------

(deftest brain-search-handler-uses-the-default-brain-dir
  (with-redefs [config/home (constantly "/tmp/theseus-home")]
    (testing "no :dir means the Theseus brain directory"
      (let [[dir _q _opts] (capture-call {:query "wombat"})]
        (is (= "/tmp/theseus-home/brain" dir))))
    (testing "a blank :dir is no dir at all"
      (let [[dir _q _opts] (capture-call {:query "wombat" :dir "   "})]
        (is (= "/tmp/theseus-home/brain" dir))))
    (testing "the result carries the dir it searched"
      (let [r (with-redefs [brain-search/search! (constantly (ok-receipt))]
                (blood/run-blood-brain-search-tool {:query "wombat"}))]
        (is (= "/tmp/theseus-home/brain" (:dir r)))))))

(deftest brain-search-handler-prefers-an-explicit-dir
  (let [[dir _q _opts] (capture-call {:query "wombat" :dir "/tmp/brain-fixture"})]
    (is (= "/tmp/brain-fixture" dir)))
  (let [r (with-redefs [brain-search/search! (constantly (ok-receipt))]
            (blood/run-blood-brain-search-tool {:query "wombat" :dir "/tmp/brain-fixture"}))]
    (is (= "/tmp/brain-fixture" (:dir r)))))

;; --- handler: the required query --------------------------------------------

(deftest brain-search-handler-requires-a-query
  (testing "a missing query is refused before the adapter is called"
    (doseq [args [{} {:dir "/tmp/brain-fixture"}]]
      (let [r (with-redefs [brain-search/search! (fn [& _] (throw (ex-info "should not run" {})))]
                (blood/run-blood-brain-search-tool args))]
        (is (= :error (:status r)))
        (is (= brain-tool-name (:tool/name r)))
        (is (= :query (:missing r)))
        (is (false? (:executed? r)))
        (is (re-find #"requires :query" (:error/message r))))))
  (testing "a blank query is no query"
    (doseq [q ["" "   " nil]]
      (let [r (with-redefs [brain-search/search! (fn [& _] (throw (ex-info "should not run" {})))]
                (blood/run-blood-brain-search-tool {:query q}))]
        (is (= :error (:status r)))
        (is (false? (:executed? r)))))))

;; --- handler: the no-fallback flag ------------------------------------------

(deftest brain-search-handler-reads-the-no-fallback-flag-under-every-spelling
  (doseq [k [:no-fallback :no_fallback :no-fallback?]]
    (let [[_dir _q opts] (capture-call {:query "wombat" k true})]
      (is (true? (:no-fallback? opts))
          (str k " should disable the Babashka fallback")))))

(deftest brain-search-handler-leaves-the-flag-off-by-default
  (is (nil? (:no-fallback? (nth (capture-call {:query "wombat"}) 2))))
  (is (nil? (:no-fallback? (nth (capture-call {:query "wombat" :no_fallback false}) 2)))))

(deftest brain-search-handler-reads-a-text-spelled-flag-honestly
  (testing "a truthy spelling turns the fallback off"
    (doseq [v ["true" "1" "yes" "on"]]
      (let [opts (nth (capture-call {:query "wombat" :no_fallback v}) 2)]
        (is (true? (:no-fallback? opts)) (str "flag " (pr-str v))))))
  (testing "a falsey spelling stays off, never inverted"
    (doseq [v ["false" "0" "no" ""]]
      (let [opts (nth (capture-call {:query "wombat" :no_fallback v}) 2)]
        (is (nil? (:no-fallback? opts)) (str "flag " (pr-str v)))))))

;; --- handler: run opts ------------------------------------------------------

(deftest brain-search-handler-passes-the-run-opts-through
  (let [[_dir _q opts] (capture-call {:query "wombat"
                                      :bin missing-bin
                                      :timeout 1234
                                      :limit 3})]
    (is (= missing-bin (:bin opts)))
    (is (= 1234 (:timeout-ms opts))
        "the adapter calls the timeout :timeout-ms")
    (is (= 3 (:limit opts)))))

(deftest brain-search-handler-omits-opts-the-request-did-not-name
  (let [[_dir _q opts] (capture-call {:query "wombat"})]
    (is (not (contains? opts :bin)))
    (is (not (contains? opts :timeout-ms)))
    (is (not (contains? opts :limit))
        "an unnamed limit leaves the adapter's own default in place")))

(deftest brain-search-handler-ignores-a-nonsense-limit
  (doseq [v [0 -5 "abc" nil :nope]]
    (let [opts (nth (capture-call {:query "wombat" :limit v}) 2)]
      (is (not (contains? opts :limit)) (str "limit " (pr-str v))))))

;; --- handler: result shapes -------------------------------------------------

(deftest brain-search-handler-returns-an-ok-result-with-the-hits
  (let [hits [{:path "/brain/a.md" :score 9 :matched_terms 2 :line 3 :snippet "wombat lore"}]
        r (with-redefs [brain-search/search! (constantly {:ok? true
                                                          :engine :babashka
                                                          :data {:files_scanned 4
                                                                 :total_hits 1
                                                                 :hits hits}})]
            (blood/run-blood-brain-search-tool {:query "wombat" :dir "/brain"}))]
    (is (= :ok (:status r)))
    (is (= brain-tool-name (:tool/name r)))
    (is (true? (:executed? r)))
    (is (= :babashka (:engine r)))
    (is (= "/brain" (:dir r)))
    (is (= "wombat" (:query r)))
    (is (= hits (get-in r [:data :hits])))
    (is (string? (:summary r)))
    (is (str/includes? (:summary r) "blood-brain-search"))
    (is (str/includes? (:summary r) "/brain/a.md"))))

(deftest brain-search-handler-returns-an-error-result-for-a-failed-search
  (let [r (with-redefs [brain-search/search! (constantly {:ok? false
                                                          :engine :babashka
                                                          :error :not-found
                                                          :err "not a directory: /tmp/nope"})]
            (blood/run-blood-brain-search-tool {:query "wombat" :dir "/tmp/nope"}))]
    (is (= :error (:status r)))
    (is (= brain-tool-name (:tool/name r)))
    (is (re-find #"not a directory: /tmp/nope" (:error/message r)))
    (is (= :not-found (:error r)))
    (is (= "/tmp/nope" (:dir r)))
    (is (= "wombat" (:query r)))))

(deftest brain-search-handler-reports-a-missing-binary-without-the-fallback
  (let [r (with-redefs [brain-search/search! (constantly {:ok? false
                                                          :engine :blood
                                                          :error :binary-missing
                                                          :bin missing-bin
                                                          :err (str "binary not found: " missing-bin)})]
            (blood/run-blood-brain-search-tool {:query "wombat"
                                                :dir "/brain"
                                                :no_fallback true}))]
    (is (= :error (:status r)))
    (is (= :binary-missing (:error r)))
    (is (false? (:executed? r)))
    (is (re-find #"binary not found" (:error/message r)))))

(deftest brain-search-handler-never-throws
  (let [r (with-redefs [brain-search/search! (fn [& _] (throw (ex-info "searcher died" {})))]
            (blood/run-blood-brain-search-tool {:query "wombat" :dir "/brain"}))]
    (is (= :error (:status r)))
    (is (= brain-tool-name (:tool/name r)))
    (is (false? (:executed? r)))
    (is (re-find #"searcher died" (:error/message r)))))

;; --- handler: the real fallback path ----------------------------------------

(deftest brain-search-handler-ranks-real-brain-files-through-the-fallback
  (with-tmp-dir
    (fn [dir]
      (spit (str (fs/path dir "wombat.md"))
            (str "# Wombat lore\n"
                 "A wombat burrows. The wombat is sturdy.\n"
                 "Nothing else here.\n"))
      (spit (str (fs/path dir "unrelated.md")) "# Recipes\nno marsupials of interest.\n")
      (let [r (blood/run-blood-brain-search-tool {:query "wombat"
                                                 :dir dir
                                                 :bin missing-bin
                                                 :limit 5})]
        (is (= :ok (:status r)))
        (is (= :babashka (:engine r)))
        (is (= dir (:dir r)))
        (is (= 2 (get-in r [:data :files_scanned])))
        (is (= 1 (get-in r [:data :total_hits])))
        (is (= 1 (count (get-in r [:data :hits]))))
        (is (str/includes? (get-in r [:data :hits 0 :path]) "wombat.md"))
        (is (str/includes? (:summary r) "wombat.md"))))))

(deftest brain-search-handler-fails-rather-than-falling-back-when-asked
  (with-tmp-dir
    (fn [dir]
      (spit (str (fs/path dir "wombat.md")) "a wombat burrows\n")
      (let [r (blood/run-blood-brain-search-tool {:query "wombat"
                                                 :dir dir
                                                 :bin missing-bin
                                                 :no-fallback true})]
        (is (= :error (:status r)))
        (is (= :binary-missing (:error r)))
        (is (false? (:executed? r)))))))

;; --- registry ---------------------------------------------------------------

(deftest brain-search-handler-registers-itself-beside-the-store-tools
  (testing "its own registry entry points at the public handler"
    (is (= {brain-tool-name #'blood/run-blood-brain-search-tool}
           blood/brain-search-handlers)))
  (testing "the name is stated once"
    (is (= brain-tool-name blood/brain-search-tool-name))
    (is (= blood/brain-search-tool-name
           (get-in schema/brain-search-definition [:function :name]))))
  (testing "the store tools' registry is untouched"
    (is (= #{"blood_bankai" "blood_unison"} (set (keys blood/handlers))))))

;; --- wiring: advertised, dormant, discoverable, executable ------------------

(defn- advertised-names []
  (set (map #(get-in % [:function :name]) tools/definitions)))

(defn- active-names [cfg]
  (set (map #(get-in % [:function :name]) (tools/active-definitions cfg))))

(defn- advertised-definition [name]
  (some #(when (= name (get-in % [:function :name])) %) tools/definitions))

(def ^:private enabled-cfg {:tools/enable-optional [brain-tool-name]})

(deftest brain-search-tool-is-advertised-in-tools-definitions
  (testing "the provider is offered the brain-search tool"
    (is (contains? (advertised-names) brain-tool-name)))
  (testing "the advertised schema IS the schema module's own"
    (is (= schema/brain-search-definition (advertised-definition brain-tool-name))))
  (testing "the session-scan seam beside it is untouched"
    (is (contains? (advertised-names) "blood_session_scan")))
  (testing "the store tools' advertised set is untouched"
    (is (contains? (advertised-names) "blood_bankai"))
    (is (contains? (advertised-names) "blood_unison"))))

(deftest brain-search-tool-is-optional-and-dormant-by-default
  (testing "it ships dormant, like its Blood siblings"
    (is (contains? tools/optional-tools brain-tool-name)))
  (testing "it is absent from the default prompt"
    (is (not (contains? (active-names {}) brain-tool-name)))
    (is (not-any? (active-names {}) tools/optional-tools)))
  (testing "it is refused at dispatch until the owner opts in"
    (is (true? (tools/dormant? {} brain-tool-name)))
    (is (false? (tools/dormant? enabled-cfg brain-tool-name))))
  (testing "opted in, it joins the advertised tool list"
    (is (contains? (active-names enabled-cfg) brain-tool-name))))

(deftest discover-tools-finds-the-brain-search-tool-when-enabled
  (let [cfg (assoc enabled-cfg :tools/defer-optional true)
        found (set (map #(get-in % [:function :name])
                        (tools/search-deferred-tools cfg "blood")))]
    (is (contains? found brain-tool-name)
        "a keyword search names the deferred brain-search tool")))

(deftest handle-tool-request-executes-the-brain-search-tool
  (let [seen (atom nil)
        r (with-redefs [brain-search/search! (fn [dir query opts]
                                               (reset! seen [dir query opts])
                                               {:ok? true
                                                :engine :babashka
                                                :data {:files_scanned 1
                                                       :total_hits 1
                                                       :hits [{:path "/brain/x.md" :score 5}]}})]
            (tool/handle-tool-request
             {:tool/name brain-tool-name
              :tool/args {:query "wombat" :dir "/tmp/brain-fixture" :limit 2 :no_fallback true}
              :approval/policy :auto-all}
             enabled-cfg))]
    (testing "the request executes — the handler is registered"
      (is (= :ok (:status r)))
      (is (= brain-tool-name (:tool/name r)))
      (is (true? (:executed? r)))
      (is (not (re-find #"Unknown tool" (str (:error/message r))))))
    (testing "the args reach the adapter"
      (is (= "/tmp/brain-fixture" (first @seen)))
      (is (= "wombat" (second @seen)))
      (is (= 2 (:limit (nth @seen 2))))
      (is (true? (:no-fallback? (nth @seen 2)))))))

(deftest handle-tool-request-refuses-the-dormant-brain-search-tool
  (let [r (tool/handle-tool-request {:tool/name brain-tool-name
                                      :tool/args {:query "wombat"}
                                      :approval/policy :auto-all}
                                     {})]
    (is (= :denied (:status r)))
    (is (= :dormant (:denial/source r)))
    (is (false? (:executed? r)))))
