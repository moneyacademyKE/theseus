(ns bb-agent.skill-readiness-test
  (:require [bb-agent.skill :as skill]
            [bb-agent.telegram-intake :as intake]
            [clojure.test :refer [deftest is testing]]))

(defn- sample [fields]
  (skill/parse-skill (str "---\nname: integration\ndescription: test skill\n" fields
                          "---\nPrivate instructions.")))

(deftest declared-prerequisites-are-checked-before-prompt-expansion
  (let [sk (sample "requires-bins: fixture, other\nrequires-env: TEST_SERVICE_TOKEN\n")]
    (is (= {:bins ["fixture" "other"] :env ["TEST_SERVICE_TOKEN"]} (:requires sk)))
    (with-redefs [skill/executable? #{"fixture"} skill/env-value (constantly "   ")
                  skill/discover-all-skills (constantly [sk])]
      (is (= {:bins ["other"] :env ["TEST_SERVICE_TOKEN"]} (skill/missing-prerequisites sk)))
      (let [failure (try (intake/skill-command "/integration hello")
                         (catch clojure.lang.ExceptionInfo e e))]
        (is (= :skill/not-ready (:type (ex-data failure))))
        (is (= "Skill /integration is not ready. Missing executables on PATH: other. Unset or blank environment variables: TEST_SERVICE_TOKEN."
               (ex-message failure)))))
    (with-redefs [skill/executable? (constantly true) skill/env-value (constantly "secret-sentinel")]
      (let [prompt (skill/compose-prompt sk "hello")]
        (is (.contains prompt "Private instructions."))
        (is (.contains prompt "hello"))
        (is (not (.contains prompt "secret-sentinel")))))
    (testing "plain legacy skills never consult the environment"
      (with-redefs [skill/executable? (fn [_] (throw (Exception. "unexpected PATH probe")))
                    skill/env-value (fn [_] (throw (Exception. "unexpected env probe")))]
        (is (string? (skill/compose-prompt (sample "") nil)))))
    (testing "requirement values are names, not commands or assignments"
      (is (thrown? clojure.lang.ExceptionInfo (sample "requires-bins: ./fixture\n")))
      (is (thrown? clojure.lang.ExceptionInfo (sample "requires-env: TEST_SERVICE_TOKEN=value\n"))))))
