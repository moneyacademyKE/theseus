(ns bb-agent.tool-blood-schema-test
  "Tests for the Blood tool schemas and the pure argument validator.

  The drift gate matters more than the shapes: the advertised action enum and
  the required-argument table must agree with what `bb-agent.tool.blood`
  actually dispatches, or the provider advertises a call the handler rejects
  (or hides one it accepts). Every parity assertion below compares the
  validator against the handler's real behaviour."
  (:require [bb-agent.tool.blood :as blood]
            [bb-agent.tool.blood-schema :as schema]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private missing-bin "/nonexistent/blood-binary-for-schema-tests")

(def ^:private bankai-minimal
  "Smallest argument set each blood_bankai action accepts."
  {"prime" {}
   "prime-query" {}
   "list" {}
   "ready" {}
   "show" {:id "bk-1"}
   "retrieve" {:id "bk-1"}
   "claim" {:id "bk-1"}
   "complete" {:id "bk-1"}
   "update" {:id "bk-1"}
   "add-dep" {:id "bk-1" :depends-on "bk-2"}
   "add_dep" {:id "bk-1" :depends-on "bk-2"}
   "history" {:id "bk-1"}
   "dep-tree" {:id "bk-1"}
   "create" {:title "T"}
   "pipeline" {}
   "formula-presets" {}
   "snapshot" {:name "baseline"}
   "branch-list" {}
   "blocked" {}
   "stale" {}
   "count" {}
   "search" {:query "audit"}
   "claim-next" {}
   "doctor" {}
   "health" {}
   "setup-check" {}
   "wisp-list" {}
   "integration-report" {}})

(def ^:private unison-minimal
  "Smallest argument set each blood_unison action accepts."
  {"version" {}
   "eval" {:expr "1 + 1"}
   "type" {:expr "1 + 1"}
   "hash" {:expr "1 + 1"}
   "format" {:expr "1 + 1"}
   "lsp-diag" {:file "main.blood"}
   "verify" {:name "item" :source "src"}
   "metrics" {}})

(def ^:private required-args
  "Every action that requires an argument: [tool action canonical-key]."
  [["blood_bankai" "show" :id]
   ["blood_bankai" "retrieve" :id]
   ["blood_bankai" "claim" :id]
   ["blood_bankai" "complete" :id]
   ["blood_bankai" "update" :id]
   ["blood_bankai" "history" :id]
   ["blood_bankai" "dep-tree" :id]
   ["blood_bankai" "add-dep" :id]
   ["blood_bankai" "add-dep" :depends-on]
   ["blood_bankai" "add_dep" :id]
   ["blood_bankai" "add_dep" :depends-on]
   ["blood_bankai" "search" :query]
   ["blood_bankai" "create" :title]
   ["blood_bankai" "snapshot" :name]
   ["blood_unison" "eval" :expr]
   ["blood_unison" "type" :expr]
   ["blood_unison" "hash" :expr]
   ["blood_unison" "format" :expr]
   ["blood_unison" "lsp-diag" :file]
   ["blood_unison" "verify" :name]
   ["blood_unison" "verify" :source]])

(defn- minimal-for [tool action]
  (get (if (= tool "blood_bankai") bankai-minimal unison-minimal) action))

(defn- run-handler [tool args]
  (if (= tool "blood_bankai")
    (blood/run-blood-bankai-tool args)
    (blood/run-blood-unison-tool args)))

;; --- schema shape -----------------------------------------------------------

(deftest definitions-are-openai-function-schema
  (testing "exactly two function definitions"
    (is (vector? schema/definitions))
    (is (= 2 (count schema/definitions))))
  (doseq [d schema/definitions]
    (let [f (:function d)]
      (testing (str "definition " (pr-str (:name f)) " is well formed")
        (is (= "function" (:type d)))
        (is (string? (:name f)))
        (is (seq (str/trim (str (:description f)))))
        (let [p (:parameters f)]
          (is (= "object" (:type p)))
          (is (map? (:properties p)))
          (is (sequential? (:required p)))
          (is (every? string? (:required p)))
          (is (some #{"action"} (:required p)))
          (is (contains? (:properties p) "action"))
          (is (map? (get-in p [:properties "action"])))
          (is (= "string" (get-in p [:properties "action" :type]))))))))

(deftest tool-names-match-the-advertised-definitions
  (is (= #{"blood_bankai" "blood_unison"} schema/tool-names))
  (is (= schema/tool-names
         (set (map #(get-in % [:function :name]) schema/definitions)))))

(deftest action-enums-match-the-dispatcher-action-sets
  (doseq [[tool actions] [["blood_bankai" blood/bankai-actions]
                           ["blood_unison" blood/unison-actions]]]
    (let [d (first (filter #(= tool (get-in % [:function :name])) schema/definitions))
          enum (get-in d [:function :parameters :properties "action" :enum])]
      (testing (str tool " advertises exactly the dispatcher's actions")
        (is (= (set enum) actions))
        (is (= (count enum) (count actions)) "no duplicates in the enum")
        (is (= enum (vec (sort enum))) "the enum is sorted for a stable wire shape")))))

(deftest required-arguments-are-advertised
  (doseq [[tool property action] [["blood_bankai" "title" "create"]
                                  ["blood_bankai" "id" "show"]
                                  ["blood_bankai" "id" "add-dep"]
                                  ["blood_bankai" "depends-on" "add-dep"]
                                  ["blood_bankai" "query" "search"]
                                  ["blood_bankai" "name" "snapshot"]
                                  ["blood_unison" "expr" "eval"]
                                  ["blood_unison" "file" "lsp-diag"]
                                  ["blood_unison" "source" "verify"]
                                  ["blood_unison" "name" "verify"]]]
    (let [d (first (filter #(= tool (get-in % [:function :name])) schema/definitions))
          prop (get-in d [:function :parameters :properties property])]
      (testing (str tool " advertises " property " for action " action)
        (is (map? prop))
        (is (string? (:description prop)))
        (is (str/includes? (:description prop) action))))))

;; --- validator vs dispatcher ------------------------------------------------

(deftest validator-accepts-every-action-the-dispatcher-accepts
  (doseq [[tool actions] [["blood_bankai" blood/bankai-actions]
                           ["blood_unison" blood/unison-actions]]]
    (doseq [action (sort actions)]
      (let [args (assoc (minimal-for tool action) :action action :bin missing-bin)
            v (schema/validate-args tool args)
            r (run-handler tool args)]
        (is (true? (:ok? v)) (str tool "/" action " should validate: " (:error v)))
        (is (nil? (:error v)))
        (is (not (contains? r :missing))
            (str tool "/" action " must not be rejected for a missing argument"))))))

(deftest validator-and-dispatcher-agree-on-missing-required-args
  (doseq [[tool action key] required-args]
    (let [args (assoc (dissoc (minimal-for tool action) key) :action action :bin missing-bin)
          v (schema/validate-args tool args)
          r (run-handler tool args)]
      (is (false? (:ok? v)) (str tool "/" action " without " key " must not validate"))
      (is (string? (:error v)))
      (is (str/includes? (:error v) (str ":" (name key))))
      (is (= key (:missing r)) (str tool "/" action " dispatcher names " key))
      (is (false? (:executed? r))))))

(deftest validator-accepts-the-dispatchers-argument-aliases
  (testing "blood_bankai aliases"
    (is (true? (:ok? (schema/validate-args "blood_bankai" {:action "show" :task "bk-1"}))))
    (is (true? (:ok? (schema/validate-args "blood_bankai" {:action "snapshot" :snapshot "base"})))))
  (testing "blood_unison aliases"
    (is (true? (:ok? (schema/validate-args "blood_unison" {:action "eval" :expression "1+1"}))))
    (is (true? (:ok? (schema/validate-args "blood_unison" {:action "eval" :code "1+1"}))))
    (is (true? (:ok? (schema/validate-args "blood_unison" {:action "lsp-diag" :path "main.blood"}))))
    (is (true? (:ok? (schema/validate-args "blood_unison" {:action "verify" :item "i" :src "s"})))))
  (testing "the dispatcher accepts the same aliases"
    (is (not (contains? (run-handler "blood_bankai" {:action "show" :task "bk-1" :bin missing-bin})
                         :missing)))
    (is (not (contains? (run-handler "blood_bankai" {:action "snapshot" :snapshot "base" :bin missing-bin})
                         :missing)))
    (is (not (contains? (run-handler "blood_unison" {:action "eval" :expression "1+1" :bin missing-bin})
                         :missing)))
    (is (not (contains? (run-handler "blood_unison" {:action "eval" :code "1+1" :bin missing-bin})
                         :missing)))
    (is (not (contains? (run-handler "blood_unison" {:action "lsp-diag" :path "main.blood" :bin missing-bin})
                         :missing)))
    (is (not (contains? (run-handler "blood_unison" {:action "verify" :item "i" :src "s" :bin missing-bin})
                         :missing)))))

(deftest action-normalization-matches-the-dispatcher
  (testing "a keyword action is accepted, like the handler"
    (is (true? (:ok? (schema/validate-args "blood_bankai" {:action :prime}))))
    (is (not (contains? (run-handler "blood_bankai" {:action :prime :bin missing-bin}) :missing))))
  (testing ":command is an accepted spelling of the action"
    (is (true? (:ok? (schema/validate-args "blood_bankai" {:command "prime"}))))
    (is (not (contains? (run-handler "blood_bankai" {:command "prime" :bin missing-bin}) :missing))))
  (testing "a padded action string is trimmed, like the handler"
    (is (true? (:ok? (schema/validate-args "blood_bankai" {:action " prime "}))))
    (is (not (contains? (run-handler "blood_bankai" {:action " prime " :bin missing-bin}) :missing))))
  (testing "a blank action is no action at all"
    (is (false? (:ok? (schema/validate-args "blood_bankai" {:action "   "}))))
    (is (contains? (run-handler "blood_bankai" {:action "   "}) :missing))))

(deftest blank-string-arguments-count-as-missing
  (is (false? (:ok? (schema/validate-args "blood_bankai" {:action "show" :id "   "}))))
  (is (contains? (run-handler "blood_bankai" {:action "show" :id "   "}) :missing))
  (is (false? (:ok? (schema/validate-args "blood_unison" {:action "eval" :expr ""})))))

;; --- rejections --------------------------------------------------------------

(deftest validator-rejects-unknown-tool-action-and-absence
  (testing "unknown tool"
    (let [v (schema/validate-args "blood_nonexistent" {:action "prime"})]
      (is (false? (:ok? v)))
      (is (str/includes? (:error v) "blood_nonexistent"))))
  (testing "unknown action"
    (doseq [tool ["blood_bankai" "blood_unison"]]
      (let [v (schema/validate-args tool {:action "explode"})]
        (is (false? (:ok? v)))
        (is (str/includes? (:error v) "explode")))))
  (testing "missing action"
    (doseq [tool ["blood_bankai" "blood_unison"]]
      (let [v (schema/validate-args tool {})]
        (is (false? (:ok? v)))
        (is (str/includes? (:error v) ":action"))))))

(deftest validator-is-pure-and-returns-a-fixed-shape
  (doseq [args [nil {} {:action "prime"} {:action "explode"} {:action "show"}]]
    (let [v (schema/validate-args "blood_bankai" args)]
      (is (= #{:ok? :error} (set (keys v))))
      (is (boolean? (:ok? v)))
      (is (or (nil? (:error v)) (string? (:error v))))))
  (testing "the same input gives the same answer"
    (is (= (schema/validate-args "blood_bankai" {:action "show"})
           (schema/validate-args "blood_bankai" {:action "show"}))))
  (testing "nil args are an empty arg map, not a crash"
    (is (false? (:ok? (schema/validate-args "blood_bankai" nil))))
    (is (false? (:ok? (schema/validate-args "blood_unison" nil))))))
