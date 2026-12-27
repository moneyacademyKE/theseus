(ns bb-agent.tool-blood-test
  (:require [bb-agent.tool.blood :as blood]
            [bb-agent.tool.common :as common]
            [clojure.test :refer [deftest is testing]]))

(def missing-bin "/nonexistent/dir/definitely-not-a-binary")

(defn- status [r] (:status r))

(deftest bankai-unknown-action-is-an-error-result
  (testing "unknown action string"
    (let [r (blood/run-blood-bankai-tool {:action "explode"})]
      (is (= :error (status r)))
      (is (= "blood_bankai" (:tool/name r)))
      (is (= "explode" (:action r)))
      (is (false? (:executed? r)))
      (is (re-find #"Unknown action" (:error/message r)))
      (is (some #{"prime" "create"} (:supported r)))))
  (testing "unknown action keyword"
    (let [r (blood/run-blood-bankai-tool {:action :frobnicate})]
      (is (= :error (status r)))
      (is (false? (:executed? r))))))

(deftest unison-unknown-action-is-an-error-result
  (testing "unknown action string"
    (let [r (blood/run-blood-unison-tool {:action "nope"})]
      (is (= :error (status r)))
      (is (= "blood_unison" (:tool/name r)))
      (is (= "nope" (:action r)))
      (is (false? (:executed? r)))
      (is (re-find #"Unknown action" (:error/message r)))
      (is (some #{"version" "eval"} (:supported r)))))
  (testing "unknown action keyword"
    (let [r (blood/run-blood-unison-tool {:action :zap})]
      (is (= :error (status r)))
      (is (false? (:executed? r))))))

(deftest missing-action-is-an-error-result
  (doseq [handler [blood/run-blood-bankai-tool blood/run-blood-unison-tool]]
    (doseq [args [{} nil {:action "  "}]]
      (let [r (handler args)]
        (is (= :error (status r)))
        (is (= :action (:missing r)))
        (is (false? (:executed? r)))
        (is (re-find #"requires :action" (:error/message r)))))))

(deftest bankai-missing-required-args
  (testing "show without :id"
    (let [r (blood/run-blood-bankai-tool {:action "show" :bin missing-bin})]
      (is (= :error (status r)))
      (is (= :id (:missing r)))
      (is (false? (:executed? r)))))
  (testing "create without :title"
    (let [r (blood/run-blood-bankai-tool {:action "create" :bin missing-bin})]
      (is (= :error (status r)))
      (is (= :title (:missing r)))))
  (testing "snapshot without :name"
    (let [r (blood/run-blood-bankai-tool {:action "snapshot" :bin missing-bin})]
      (is (= :error (status r)))
      (is (= :name (:missing r)))))
  (testing "blank required arg counts as missing"
    (let [r (blood/run-blood-bankai-tool {:action "show" :id "  "})]
      (is (= :error (status r)))
      (is (= :id (:missing r))))))

(deftest unison-missing-required-args
  (doseq [action ["eval" "type" "hash" "format"]]
    (testing (str action " without :expr")
      (let [r (blood/run-blood-unison-tool {:action action :bin missing-bin})]
        (is (= :error (status r)))
        (is (= :expr (:missing r)))
        (is (false? (:executed? r))))))
  (testing "lsp-diag without :file"
    (let [r (blood/run-blood-unison-tool {:action "lsp-diag" :bin missing-bin})]
      (is (= :error (status r)))
      (is (= :file (:missing r)))))
  (testing "verify without :name then without :source"
    (let [r1 (blood/run-blood-unison-tool {:action "verify" :source "x" :bin missing-bin})
          r2 (blood/run-blood-unison-tool {:action "verify" :name "n" :bin missing-bin})]
      (is (= :name (:missing r1)))
      (is (= :source (:missing r2))))))

(deftest bankai-missing-binary-is-graceful
  (doseq [action ["prime" "list" "ready" "pipeline" "formula-presets" "branch-list"]]
    (testing (str action " with absent binary")
      (let [r (blood/run-blood-bankai-tool {:action action :bin missing-bin})]
        (is (= :error (status r)))
        (is (= "blood_bankai" (:tool/name r)))
        (is (= :binary-missing (:error r)))
        (is (= action (:action r)))
        (is (false? (:executed? r)))
        (is (re-find #"binary not found" (:error/message r))))))
  (testing "arg-requiring actions still reach the binary check"
    (let [r1 (blood/run-blood-bankai-tool {:action "show" :id "bd-1" :bin missing-bin})
          r2 (blood/run-blood-bankai-tool {:action "create" :title "t" :bin missing-bin})
          r3 (blood/run-blood-bankai-tool {:action "snapshot" :name "snap" :bin missing-bin})]
      (doseq [r [r1 r2 r3]]
        (is (= :error (status r)))
        (is (= :binary-missing (:error r)))
        (is (false? (:executed? r))))))
  (testing "kernel-style action keys are accepted"
    (let [r (blood/run-blood-bankai-tool {:action "prime" :bin missing-bin})]
      (is (= :binary-missing (:error r))))))

(deftest unison-missing-binary-is-graceful
  (let [cases [{:action "version"}
               {:action "metrics"}
               {:action "metrics" :name "latency" :value 12}
               {:action "eval" :expr "(+ 1 2)"}
               {:action "type" :expr "42"}
               {:action "hash" :expr "abc"}
               {:action "format" :expr "abc"}
               {:action "lsp-diag" :file "src/main.blood"}
               {:action "verify" :name "n" :source "vendor/x"}]]
    (doseq [args cases]
      (testing (str "action " (:action args))
        (let [r (blood/run-blood-unison-tool (assoc args :bin missing-bin))]
          (is (= :error (status r)))
          (is (= "blood_unison" (:tool/name r)))
          (is (= :binary-missing (:error r)))
          (is (= (:action args) (:action r)))
          (is (false? (:executed? r)))
          (is (re-find #"binary not found" (:error/message r))))))))

(deftest keyword-actions-are-accepted
  (doseq [action blood/bankai-actions]
    (let [r (blood/run-blood-bankai-tool (cond-> {:action (keyword action) :bin missing-bin}
                                           (= action "show") (assoc :id "bd-1")
                                           (= action "create") (assoc :title "t")
                                           (= action "snapshot") (assoc :name "s")))]
      (is (= action (:action r)) (str action " normalized from a keyword"))))
  (let [r (blood/run-blood-unison-tool {:action :version :bin missing-bin})]
    (is (= "version" (:action r)))
    (is (= :binary-missing (:error r)))))

(deftest every-declared-action-is-dispatched-not-unknown
  (doseq [action blood/bankai-actions]
    (let [r (blood/run-blood-bankai-tool (cond-> {:action action :bin missing-bin}
                                           (= action "show") (assoc :id "bd-1")
                                           (= action "create") (assoc :title "t")
                                           (= action "snapshot") (assoc :name "s")))]
      (is (not (re-find #"Unknown action" (str (:error/message r)))) (str action " dispatched"))))
  (doseq [action blood/unison-actions]
    (let [r (blood/run-blood-unison-tool (cond-> {:action action :bin missing-bin}
                                           (#{"eval" "type" "hash" "format"} action) (assoc :expr "x")
                                           (= action "lsp-diag") (assoc :file "f")
                                           (= action "verify") (assoc :name "n" :source "s")))]
      (is (not (re-find #"Unknown action" (str (:error/message r)))) (str action " dispatched")))))

(deftest handler-map-wiring
  (testing "both tools are registered"
    (is (= #{"blood_bankai" "blood_unison"} (set (keys blood/handlers)))))
  (testing "entries are vars pointing at the public handlers"
    (is (var? (get blood/handlers "blood_bankai")))
    (is (var? (get blood/handlers "blood_unison")))
    (is (= #'blood/run-blood-bankai-tool (get blood/handlers "blood_bankai")))
    (is (= #'blood/run-blood-unison-tool (get blood/handlers "blood_unison"))))
  (testing "deref'd vars behave like the handlers"
    (let [h (deref (get blood/handlers "blood_unison"))
          r (h {:action "version" :bin missing-bin})]
      (is (= :error (:status r)))
      (is (= "blood_unison" (:tool/name r))) ))
  (testing "result shapes come from common"
    (let [ok (common/ok-result "blood_bankai" {:action "prime"})
          err (common/error-result "blood_bankai" "boom" {:executed? false})]
      (is (= :ok (:status ok)))
      (is (= :error (:status err)))
      (is (false? (:executed? err))))))
