(ns bb-agent.social-video-module-test
  (:require [babashka.fs :as fs]
            [bb-agent.social-video-module :as module]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(deftest every-implementation-is-external
  (doseq [n module/namespaces]
    (let [shim (module/namespace-file "." n)
          source (module/namespace-file (module/source-root) n)]
      (is (fs/regular-file? source))
      (is (str/includes? (slurp shim) "module/load-namespace!"))
      (is (not (str/includes? (slurp shim) "(defn"))))))

(deftest arbitrary-namespace-loading-is-rejected
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Not a social-video namespace"
                        (module/namespace-file "." 'bb-agent.config))))

(deftest implementation-can-change-without-changing-entrypoint
  (let [root (fs/create-temp-dir {:prefix "social-module-test-"})
        path (str (fs/path root "probe.clj"))]
    (try
      (with-redefs [module/namespace-file (fn [_ _] path)]
        ;; Probe namespace keeps live worker state untouched.
        (spit path "(ns social-video-module-probe) (def answer :first)")
        (module/load-namespace! 'bb-agent.instagram-subscriptions)
        (is (= :first @(ns-resolve 'social-video-module-probe 'answer)))
        (spit path "(ns social-video-module-probe) (def answer :second)")
        (module/load-namespace! 'bb-agent.instagram-subscriptions)
        (is (= :second @(ns-resolve 'social-video-module-probe 'answer))))
      (finally
        (remove-ns 'social-video-module-probe)
        (fs/delete-tree root)))))

(deftest missing-implementation-fails-explicitly
  (with-redefs [module/namespace-file (fn [_ _] "/nonexistent/social-video/probe.clj")]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"module is incomplete"
                          (module/load-namespace! 'bb-agent.social-video)))))
