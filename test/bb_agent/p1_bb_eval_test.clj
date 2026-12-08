(ns bb-agent.p1-bb-eval-test
  "`bb_eval` (audit P1-3): code runs from a temp script file, so nested quotes
   never pass through a shell. Covers success, failure, cleanup, and the
   security wiring that makes it as gated as `shell`."
  (:require [babashka.fs :as fs]
            [bb-agent.approval :as approval]
            [bb-agent.config :as config]
            [bb-agent.policy :as policy]
            [bb-agent.tool :as tool]
            [bb-agent.tools :as tools]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- with-temp-home [f]
  (let [tmp (fs/create-temp-dir {:prefix "theseus-bbeval-"})]
    (try
      (with-redefs [config/home (fn [] tmp)]
        (f tmp))
      (finally
        (fs/delete-tree tmp)))))

(defn- cfg [home]
  {:session/id "bb-eval-test"
   :cwd (str home)
   :approval/mode :auto-all
   :repl/enforce false})

(defn- call [name args c]
  (tool/handle-tool-request {:tool/name name :tool/args args} c))

(deftest nested-quotes-survive-without-shell-escaping-test
  (with-temp-home
    (fn [home]
      (let [code (str "(require '[clojure.string :as s])\n"
                      "(def msg \"it's a \\\"quoted\\\" word\")\n"
                      "(println (s/upper-case msg))\n"
                      "(println (pr-str {:k \"x'y\"}))")
            r (call "bb_eval" {:code code} (cfg home))]
        (testing "double quotes, single quotes and apostrophes all reach bb intact"
          (is (= :ok (:status r)))
          (is (= 0 (get-in r [:exit/code])))
          (is (str/includes? (str (get-in r [:stdout])) "IT'S A \"QUOTED\" WORD"))
          (is (str/includes? (str (get-in r [:stdout])) "x'y"))
          (is (= "" (str (get-in r [:stderr])))))))))

(deftest multi-form-script-runs-top-to-bottom-test
  (with-temp-home
    (fn [home]
      (let [r (call "bb_eval"
                    {:code "(defn sq [x] (* x x))\n(println (mapv sq [1 2 3]))\n(println (count (range 5)))"}
                    (cfg home))]
        (is (= :ok (:status r)))
        (is (= "[1 4 9]\n5\n" (str (get-in r [:stdout]))))))))

(deftest failure-reports-exit-code-and-stderr-test
  (with-temp-home
    (fn [home]
      (let [r (call "bb_eval"
                    {:code "(println \"before\")\n(throw (ex-info \"boom\" {}))"}
                    (cfg home))]
        (is (= :error (:status r)))
        (is (= 1 (get-in r [:exit/code])))
        (is (str/includes? (str (get-in r [:stdout])) "before")
            "stdout produced before the throw is not lost")
        (is (str/includes? (str (get-in r [:stderr])) "boom"))))))

(deftest blank-code-is-refused-test
  (with-temp-home
    (fn [home]
      (let [r (call "bb_eval" {:code "  \n "} (cfg home))]
        (is (= :error (:status r)))
        (is (str/includes? (str (:error/message r)) "non-blank"))))))

(deftest temp-script-files-are-removed-test
  (with-temp-home
    (fn [home]
      (call "bb_eval" {:code "(println :once)"} (cfg home))
      (let [tmp (fs/path home "state" "tmp")
            leftovers (when (fs/exists? tmp)
                        (filter #(str/starts-with? (str (fs/file-name %)) "bbeval-")
                                (fs/list-dir tmp)))]
        (is (empty? leftovers)
            "a run must not leave its temp script behind")))))

(deftest bb-eval-is-as-gated-as-shell-test
  (testing "classified like write_file, never reversible"
    (is (= :costly-reversible (approval/classify-reversibility "bb_eval" {:code "(+ 1 2)"}))))
  (testing "strict-readonly denies it, exactly as it denies shell"
    (let [denied? (fn [profile tool]
                    (some #(and (= :deny (:decision %))
                                (let [t (:tool %)]
                                  (or (= t tool)
                                      (and (set? t) (contains? t tool)))))
                          (:rules profile)))]
      (is (denied? (get policy/sandbox-profiles :strict-readonly) "bb_eval"))
      (is (denied? (get policy/sandbox-profiles :strict-readonly) "shell"))))
  (testing "workspace-write asks for it, exactly as it asks for shell"
    (let [asks? (fn [profile tool]
                  (some #(and (= :ask (:decision %))
                              (let [t (:tool %)]
                                (or (= t tool)
                                    (and (set? t) (contains? t tool)))))
                        (:rules profile)))]
      (is (asks? (get policy/sandbox-profiles :workspace-write) "bb_eval"))))
  (testing "it is advertised to the model"
    (is (some #(= "bb_eval" (get-in % [:function :name])) (tools/active-definitions nil)))))
