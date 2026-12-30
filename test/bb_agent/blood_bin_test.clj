(ns bb-agent.blood-bin-test
  "The shared Blood-binary resolver, and the doctor provenance lever it feeds.

  One seam, one precedence rule: (:bin opts) > env var > default. The reason
  this namespace exists at all is provenance - a deploy-time env toggle is only
  an A/B lever if the receipt names the lever that was pulled, so the doctor
  report must call out exactly the binaries an env var picked and stay silent
  about the ones nobody touched."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [bb-agent.blood-bin :as blood-bin]
            [bb-agent.blood-doctor :as doctor]))

(deftest resolve-precedence
  (testing "(:bin opts) beats env, env beats default, and each rung is named"
    (is (= {:bin "/opt" :source :opt :env-var "X_BIN" :overridden? true}
           (blood-bin/resolve {:bin "/opt"} {"X_BIN" "/env"} "X_BIN" "/default")))
    (is (= {:bin "/env" :source :env :env-var "X_BIN" :overridden? true}
           (blood-bin/resolve {} {"X_BIN" "/env"} "X_BIN" "/default")))
    (is (= {:bin "/default" :source :default :env-var "X_BIN" :overridden? false}
           (blood-bin/resolve {} {} "X_BIN" "/default")))))

(deftest blank-values-are-not-levers
  (testing "a blank :bin or env var falls through rather than exec'ing nothing"
    (is (= :default
           (:source (blood-bin/resolve {:bin "  "} {"X_BIN" "   "} "X_BIN" "/default"))))))

(deftest default-may-be-a-thunk
  (is (= "/lazy" (:bin (blood-bin/resolve {} {} "X" (fn [] "/lazy"))))))

(deftest resolve-bin-is-the-path-alone
  (is (= "/env" (blood-bin/resolve-bin {} {"X" "/env"} "X" "/default"))))

(deftest provenance-subset-is-stampable
  (let [p (blood-bin/provenance (blood-bin/resolve {} {"X" "/env"} "X" "/default"))]
    (is (= {:bin "/env" :bin-source :env :bin-env-var "X" :bin-overridden? true} p))
    (is (= "/env" (:bin (blood-bin/stamp {:ok? true} (blood-bin/resolve {} {"X" "/env"} "X" "/default")))))))

(defn- probe [label source bin env-var]
  {:label label
   :available (constantly true)
   :probe (constantly {:ok? true :out (str label " 1.0")})
   :resolve-info (constantly {:bin bin :source source :env-var env-var :overridden? (not= :default source)})})

(deftest doctor-names-the-env-lever-and-only-that
  (let [report (doctor/doctor! {:probes [(probe "k version" :env "/from/env" "K_BIN")
                                         (probe "d version" :default "/default" "D_BIN")]})
        lines (str/split-lines (doctor/format-report report))]
    (is (= {"k version" {:bin "/from/env" :source :env :env-var "K_BIN" :overridden? true}}
           (:provenance report))
        "only the env-picked binary is called out")
    (is (= ["bin-override  k version  <- $K_BIN = /from/env"]
           (filterv #(str/starts-with? % "bin-override") lines)))))

(deftest doctor-stays-silent-without-an-env-lever
  (let [report (doctor/doctor! {:probes [(probe "d version" :default "/default" "D_BIN")]})]
    (is (nil? (:provenance report)))
    (is (not-any? #(str/starts-with? % "bin-override")
                  (str/split-lines (doctor/format-report report))))))
