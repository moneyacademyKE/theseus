(ns bb-agent.path-lock-test
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.path-lock :as pl]
            [bb-agent.recovered-failure :as recovered]
            [bb-agent.workflow-helpers :as wh]
            [clojure.test :refer [deftest is testing]]))

(deftest advisory-path-lock-lives-under-home-and-serializes-test
  (let [home (fs/create-temp-dir {:prefix "theseus-lock-home-"})
        repo (fs/create-temp-dir {:prefix "theseus-lock-repo-"})
        target (str (fs/path repo "file.txt"))]
    (try
      (with-redefs [config/home (constantly (str home))]
        (testing "lockfile is placed under <home>/locks/paths/, never inside the repo tree"
          (let [lp (pl/lock-path target)]
            (is (string? lp))
            (is (.startsWith ^String lp (str (fs/path home "locks" "paths"))))
            (is (empty? (fs/list-dir repo)))))

        (testing "with-path-lock executes thunk cleanly and releases lock afterward"
          (let [ran (atom nil)]
            (is (= :done (pl/with-path-lock target
                           (fn [{:keys [held?]}]
                             (reset! ran held?)
                             :done))))
            (is (true? @ran)))
          ;; Re-acquiring immediately proves the prior lock was released
          (let [re-held (atom nil)
                errs (atom [])]
            (with-redefs [recovered/report! (fn [k e] (swap! errs conj [k e]) nil)]
              (pl/with-path-lock target (fn [{:keys [held?]}] (reset! re-held held?))))
            (is (true? @re-held))
            (is (empty? @errs) "type-hinted FileLock/.release must never throw NoSuchFieldException"))))
      (finally
        (fs/delete-tree home)
        (fs/delete-tree repo)))))

(deftest workflow-static-str-and-set-aliases-include-trimr-and-full-stdlib
  (doseq [sym ['trim 'triml 'trimr 'trim-newline 'capitalize 'reverse 'replace-first 'index-of 'last-index-of]]
    (is (fn? (get wh/static-str-ns sym)) (str "missing str/" sym)))
  (doseq [sym ['union 'intersection 'difference 'subset? 'superset? 'select 'rename-keys 'map-invert]]
    (is (fn? (get wh/static-set-ns sym)) (str "missing set/" sym))))
