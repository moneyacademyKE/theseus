(ns bb-agent.tool-blood-tier1-test
  "Tests for the four Tier-1 native Blood kernel tools:
  `blood_coords`, `blood_file_search`, `blood_usage_stats`, and
  `blood_shell_lexer` — schemas, handler dispatch, live execution, and
  optional-tool wiring under `:tools/enable-optional :all`."
  (:require [babashka.fs :as fs]
            [bb-agent.blood-coords :as blood-coords]
            [bb-agent.blood-file-search :as blood-file-search]
            [bb-agent.blood-shell-lexer :as blood-shell-lexer]
            [bb-agent.blood-usage-stats :as blood-usage-stats]
            [bb-agent.config :as config]
            [bb-agent.tool :as tool]
            [bb-agent.tool.blood :as blood]
            [bb-agent.tool.blood-schema :as schema]
            [bb-agent.tools :as tools]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private tier1-names
  #{"blood_coords" "blood_file_search" "blood_usage_stats"
    "blood_shell_lexer" "blood_unison_repl"})

(def ^:private missing-bin
  "/nonexistent/dir/definitely-not-a-blood-tier1-kernel")

(defn- with-tmp-dir [f]
  (let [dir (fs/create-temp-dir {:prefix "blood-tier1-tool-"})]
    (try (f (str dir))
         (finally (fs/delete-tree dir)))))

(defn- advertised-names []
  (set (map #(get-in % [:function :name]) tools/definitions)))

(defn- active-names [cfg]
  (set (map #(get-in % [:function :name]) (tools/active-definitions cfg))))

;; --- schemas ----------------------------------------------------------------

(deftest tier1-schemas-are-well-formed-and-isolated-from-store-tools
  (testing "store tool schema set is untouched"
    (is (= #{"blood_bankai" "blood_unison"} schema/tool-names))
    (is (= 2 (count schema/definitions))))
  (testing "all five tier-1 definitions are present and well-formed"
    (is (= tier1-names schema/tier1-tool-names))
    (is (= 5 (count schema/tier1-definitions)))
    (is (= tier1-names
           (set (map #(get-in % [:function :name]) schema/tier1-definitions))))
    (doseq [d schema/tier1-definitions]
      (let [f (:function d)
            p (:parameters f)]
        (is (= "function" (:type d)))
        (is (seq (str/trim (str (:description f)))))
        (is (= "object" (:type p)))
        (is (map? (:properties p)))
        (doseq [[k prop] (:properties p)]
          (is (string? (:type prop)) (str (:name f) "/" k " needs :type"))
          (is (seq (str/trim (str (:description prop))))
              (str (:name f) "/" k " needs :description"))))))
  (testing "required parameters match each kernel's contract"
    (is (= ["brain_dir" "repo_root"]
           (get-in schema/coords-definition [:function :parameters :required])))
    (is (= ["dir" "pattern"]
           (get-in schema/file-search-definition [:function :parameters :required])))
    (is (= []
           (get-in schema/usage-stats-definition [:function :parameters :required])))
    (is (= ["command"]
           (get-in schema/shell-lexer-definition [:function :parameters :required])))
    (is (= []
           (get-in schema/unison-repl-definition [:function :parameters :required])))))

;; --- registry & tools.clj wiring --------------------------------------------

(deftest tier1-tools-are-registered-optional-dormant-and-enabled-by-all
  (testing "tier1-handlers registers all 5 public vars without altering blood/handlers"
    (is (= #{"blood_bankai" "blood_unison"} (set (keys blood/handlers))))
    (is (= {"blood_coords" #'blood/run-blood-coords-tool
            "blood_file_search" #'blood/run-blood-file-search-tool
            "blood_usage_stats" #'blood/run-blood-usage-stats-tool
            "blood_shell_lexer" #'blood/run-blood-shell-lexer-tool
            "blood_unison_repl" #'blood/run-blood-unison-repl-tool}
           blood/tier1-handlers)))
  (testing "all 4 are advertised in tools/definitions and listed in tools/optional-tools"
    (doseq [n tier1-names]
      (is (contains? (advertised-names) n))
      (is (contains? tools/optional-tools n))))
  (testing "all 4 stay dormant by default"
    (let [default-active (active-names {})]
      (doseq [n tier1-names]
        (is (not (contains? default-active n)))
        (is (true? (tools/dormant? {} n))))))
  (testing "tools/active-definitions {:tools/enable-optional :all} exposes all 4"
    (let [cfg {:tools/enable-optional :all}
          active (active-names cfg)]
      (doseq [n tier1-names]
        (is (contains? active n) (str n " must appear under :tools/enable-optional :all"))
        (is (false? (tools/dormant? cfg n))))))
  (testing "discover_tools finds all 4 when deferred"
    (let [cfg {:tools/enable-optional :all :tools/defer-optional true}
          found (set (map #(get-in % [:function :name])
                          (tools/search-deferred-tools cfg "blood")))]
      (doseq [n tier1-names]
        (is (contains? found n))))))

;; --- blood_coords -----------------------------------------------------------

(deftest blood-coords-handler-validates-and-executes-live
  (testing "missing required arguments are refused before running"
    (let [r1 (blood/run-blood-coords-tool {:repo_root "/tmp"})
          r2 (blood/run-blood-coords-tool {:brain_dir "/tmp"})]
      (is (= :error (:status r1)))
      (is (= :brain_dir (:missing r1)))
      (is (false? (:executed? r1)))
      (is (= :error (:status r2)))
      (is (= :repo_root (:missing r2)))
      (is (false? (:executed? r2)))))
  (testing "live audit over a temp brain + repo via fallback"
    (with-tmp-dir
      (fn [root]
        (let [brain (str (fs/path root "brain"))
              repo (str (fs/path root "repo"))]
          (fs/create-dirs brain)
          (fs/create-dirs (str (fs/path repo "src")))
          (spit (str (fs/path repo "src" "core.clj")) "(ns core)\n(defn hi [] :ok)\n")
          (spit (str (fs/path brain "note.md"))
                "See src/core.clj:L2 and src/core.clj:L99 and src/missing.clj:L1.\n")
          (let [r (blood/run-blood-coords-tool {:brain_dir brain
                                                :repo_root repo
                                                :bin missing-bin})]
            (is (= :ok (:status r)))
            (is (= "blood_coords" (:tool/name r)))
            (is (= :babashka (:engine r)))
            (is (= 1 (get-in r [:data :files_scanned])))
            (is (= 3 (get-in r [:data :refs_checked])))
            (is (= 1 (get-in r [:data :ok_count])))
            (is (= 2 (get-in r [:data :unsupported_count])))
            (is (str/includes? (:summary r) "blood-coords")))))))
  (testing "no_fallback reports :binary-missing and exceptions never escape"
    (let [r1 (blood/run-blood-coords-tool {:brain_dir "/tmp" :repo_root "/tmp"
                                           :bin missing-bin :no_fallback true})
          r2 (with-redefs [blood-coords/audit! (fn [& _] (throw (ex-info "boom" {})))]
               (blood/run-blood-coords-tool {:brain_dir "/tmp" :repo_root "/tmp"}))]
      (is (= :error (:status r1)))
      (is (= :binary-missing (:error r1)))
      (is (false? (:executed? r1)))
      (is (= :error (:status r2)))
      (is (re-find #"boom" (:error/message r2))))))

;; --- blood_file_search ------------------------------------------------------

(deftest blood-file-search-handler-validates-and-executes-live
  (testing "missing required arguments are refused"
    (let [r1 (blood/run-blood-file-search-tool {:pattern "foo"})
          r2 (blood/run-blood-file-search-tool {:dir "/tmp"})]
      (is (= :error (:status r1)))
      (is (= :dir (:missing r1)))
      (is (= :error (:status r2)))
      (is (= :pattern (:missing r2)))))
  (testing "options forward cleanly to adapter"
    (let [seen (atom nil)]
      (with-redefs [blood-file-search/search!
                    (fn [dir pat opts]
                      (reset! seen [dir pat opts])
                      {:ok? true :engine :babashka
                       :data {:files_scanned 1 :total_matches 0 :truncated false :matches []}})]
        (blood/run-blood-file-search-tool {:dir "/tmp/w" :pattern "needle"
                                           :ignore_case "true" :ext "clj" :limit 7
                                           :bin missing-bin :timeout 999 :no_fallback true}))
      (is (= "/tmp/w" (first @seen)))
      (is (= "needle" (second @seen)))
      (is (= {:bin missing-bin :timeout-ms 999 :no-fallback? true
              :ignore-case? true :ext "clj" :limit 7}
             (nth @seen 2)))))
  (testing "live search with ignore_case, ext, and limit"
    (with-tmp-dir
      (fn [dir]
        (spit (str (fs/path dir "a.clj")) "alpha\nBETA\nbeta\n")
        (spit (str (fs/path dir "b.txt")) "beta in txt\n")
        (let [r (blood/run-blood-file-search-tool {:dir dir
                                                   :pattern "beta"
                                                   :ignore_case true
                                                   :ext "clj"
                                                   :limit 1
                                                   :bin missing-bin})]
          (is (= :ok (:status r)))
          (is (= "blood_file_search" (:tool/name r)))
          (is (= :babashka (:engine r)))
          (is (= 1 (get-in r [:data :files_scanned])))
          (is (= 2 (get-in r [:data :total_matches])))
          (is (true? (get-in r [:data :truncated])))
          (is (= 1 (count (get-in r [:data :matches]))))
          (is (str/includes? (:summary r) "blood-file-search")))))))

;; --- blood_usage_stats ------------------------------------------------------

(deftest blood-usage-stats-handler-defaults-path-and-executes-live
  (testing "defaults to <config/home>/state/usage.edn when :path is omitted"
    (let [seen (atom nil)]
      (with-redefs [config/home (constantly "/tmp/theseus-home")
                    blood-usage-stats/aggregate!
                    (fn [path opts]
                      (reset! seen [path opts])
                      {:ok? true :engine :babashka :data {:records 0 :by_provider {} :by_model {}}})]
        (let [r (blood/run-blood-usage-stats-tool {})]
          (is (= :ok (:status r)))
          (is (= "/tmp/theseus-home/state/usage.edn" (first @seen)))
          (is (= "/tmp/theseus-home/state/usage.edn" (:path r)))))))
  (testing "live aggregation of a real usage.edn file"
    (with-tmp-dir
      (fn [dir]
        (let [p (str (fs/path dir "usage.edn"))]
          (spit p (pr-str [{:provider :anthropic :model "claude-sonnet"
                            :tokens/input 100 :tokens/output 50
                            :cost/estimate-usd 0.002 :elapsed-ms 400}
                           {:usage/event :tool :tool/ms 25}]))
          (let [r (blood/run-blood-usage-stats-tool {:path p :bin missing-bin})]
            (is (= :ok (:status r)))
            (is (= "blood_usage_stats" (:tool/name r)))
            (is (= :babashka (:engine r)))
            (is (= 2 (get-in r [:data :records])))
            (is (= 1 (get-in r [:data :turn_records])))
            (is (= 1 (get-in r [:data :tool_records])))
            (is (= 150 (get-in r [:data :total_tokens])))
            (is (str/includes? (:summary r) "blood-usage-stats"))))))))

;; --- blood_shell_lexer ------------------------------------------------------

(deftest blood-shell-lexer-handler-validates-and-executes-live
  (testing "missing :command is refused"
    (let [r (blood/run-blood-shell-lexer-tool {})]
      (is (= :error (:status r)))
      (is (= :command (:missing r)))
      (is (false? (:executed? r)))))
  (testing "live lexing of a pipeline command"
    (let [r (blood/run-blood-shell-lexer-tool {:command "echo hi | wc -l > out.txt"
                                               :bin missing-bin})]
      (is (= :ok (:status r)))
      (is (= "blood_shell_lexer" (:tool/name r)))
      (is (= :babashka (:engine r)))
      (is (true? (get-in r [:data :has_pipe])))
      (is (true? (get-in r [:data :has_redirect])))
      (is (= 2 (get-in r [:data :segment_count])))
      (is (str/includes? (:summary r) "blood-shell-lexer"))))
  (testing "exceptions from adapter are caught cleanly"
    (let [r (with-redefs [blood-shell-lexer/lex! (fn [& _] (throw (ex-info "lex fail" {})))]
              (blood/run-blood-shell-lexer-tool {:command "ls"}))]
      (is (= :error (:status r)))
      (is (false? (:executed? r)))
      (is (re-find #"lex fail" (:error/message r))))))

;; --- end-to-end tool/handle-tool-request dispatch ---------------------------

(deftest handle-tool-request-dispatches-all-four-when-enabled-and-denies-when-dormant
  (testing "all four are denied as :dormant when not opted in"
    (doseq [[tname args] [["blood_coords" {:brain_dir "/tmp" :repo_root "/tmp"}]
                          ["blood_file_search" {:dir "/tmp" :pattern "x"}]
                          ["blood_usage_stats" {}]
                          ["blood_shell_lexer" {:command "echo ok"}]
                          ["blood_unison_repl" {:code "(+ 40 2)"}]]]
      (let [r (tool/handle-tool-request {:tool/name tname
                                         :tool/args args
                                         :approval/policy :auto-all}
                                        {})]
        (is (= :denied (:status r)) (str tname " must be denied when dormant"))
        (is (= :dormant (:denial/source r)))
        (is (false? (:executed? r))))))
  (testing "all four execute via tool/handle-tool-request under :tools/enable-optional :all"
    (let [cfg {:tools/enable-optional :all}]
      (with-tmp-dir
        (fn [dir]
          (let [brain (str (fs/path dir "brain"))
                repo (str (fs/path dir "repo"))
                usage-p (str (fs/path dir "usage.edn"))]
            (fs/create-dirs brain)
            (fs/create-dirs repo)
            (spit (str (fs/path repo "a.clj")) "(ns a)\n")
            (spit (str (fs/path brain "b.md")) "ref a.clj:L1\n")
            (spit usage-p (pr-str [{:provider :openai :model "gpt" :tokens/input 10 :tokens/output 5}]))
            (doseq [[tname args]
                    [["blood_coords" {:brain_dir brain :repo_root repo}]
                     ["blood_file_search" {:dir repo :pattern "ns a"}]
                     ["blood_usage_stats" {:path usage-p}]
                     ["blood_shell_lexer" {:command "ls -la | head -n 5"}]]]
              (let [r (tool/handle-tool-request {:tool/name tname
                                                 :tool/args args
                                                 :approval/policy :auto-all}
                                                cfg)]
                (is (= :ok (:status r)) (str tname " dispatch failed: " (pr-str r)))
                (is (= tname (:tool/name r)))
                (is (true? (:executed? r)))))))))))
