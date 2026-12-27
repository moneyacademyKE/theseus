(ns bb-agent.shell-cce-guard-test
  "Absence-gate for the live ClassCastException recorded in shell:
     \"clojure.lang.PersistentArrayMap cannot be cast to java.lang.CharSequence\"

   A model emits tool arguments as the wrong JSON type. A map where `:cmd`
   belongs reaches a `clojure.string` fn hinted `CharSequence` (`str/trim`,
   `str/blank?`, `str/replace`) and the JVM throws a cast error instead of the
   tool returning `{:status :error ...}`. These tests prove the class is gone at
   every string-typed entry point: a map/vector/number/keyword/nil in `:cmd`, in
   a `:commands` element, or in `:cwd` returns a structured error naming the
   argument and the type that arrived — and spawns nothing."
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is testing]]
            [bb-agent.tool.process :as proc]))

(defn- call
  "Invoke a tool handler through the same map the dispatcher uses."
  [tool args]
  ((get proc/handlers tool) args))

(defn- structured-error?
  "A real tool error — and never a Java cast message."
  [r]
  (and (map? r)
       (= :error (:status r))
       (string? (:error/message r))
       (not (re-find #"ClassCastException|cannot be cast" (str (:error/message r))))))

(def ^:private user-dir (System/getProperty "user.dir"))

(deftest map-in-cmd-returns-structured-error-not-a-throw
  (testing "the exact recorded shape: a map where :cmd belongs"
    (let [r (call "shell" {:cmd {:command "ls"} :cwd user-dir})]
      (is (structured-error? r))
      (is (= "shell" (:tool/name r)))
      (is (false? (:executed? r)))
      (is (= :cmd (:arg r)))
      (is (= "map" (:arg/type r)))
      (is (re-find #":cmd" (:error/message r)))
      (is (re-find #"map" (:error/message r))))))

(deftest non-string-cmd-types-all-return-error
  (doseq [[v t] [[["ls"] "vector"]
                 [42 "number"]
                 [:ls "keyword"]
                 [true "boolean"]
                 [nil "nil"]]]
    (testing (str ":cmd as " t)
      (let [r (call "shell" {:cmd v :cwd user-dir})]
        (is (structured-error? r))
        (is (= :cmd (:arg r)))
        (is (= t (:arg/type r)))
        (is (re-find (re-pattern (str "got " t)) (:error/message r)))))))

(deftest map-inside-commands-returns-error-and-runs-nothing
  (let [dir (fs/create-temp-dir {:prefix "cce-guard-"})
        marker (str (fs/path dir "executed"))]
    (try
      (testing "a map inside :commands names the index and the type"
        (let [r (call "shell" {:commands [(str "touch " marker) {:command "ls"}]
                                :cwd (str dir)})]
          (is (structured-error? r))
          (is (= :commands (:arg r)))
          (is (= ":commands[1]" (:arg/path r)))
          (is (= "map" (:arg/type r)))
          (is (re-find #"commands\[1\]" (:error/message r)))
          (is (re-find #"map" (:error/message r)))))
      (testing "absence gate: no element of the batch executes"
        (is (not (fs/exists? marker))))
      (finally (fs/delete-tree dir)))))

(deftest vector-inside-commands-is-rejected-too
  (let [r (call "shell" {:commands ["echo ok" ["echo" "nested"]] :cwd user-dir})]
    (is (structured-error? r))
    (is (= ":commands[1]" (:arg/path r)))
    (is (= "vector" (:arg/type r)))))

(deftest non-sequential-commands-container-returns-error
  (doseq [[v t] [[{:a 1} "map"]
                 [42 "number"]
                 ["echo hi" "string"]]]
    (testing (str ":commands as " t)
      (let [r (call "shell" {:commands v :cwd user-dir})]
        (is (structured-error? r))
        (is (= :commands (:arg r)))
        (is (= t (:arg/type r)))
        (is (re-find #":commands" (:error/message r)))))))

(deftest non-string-cwd-returns-error
  (doseq [[v t] [[{:path "/tmp"} "map"]
                 [42 "number"]
                 [["/tmp"] "vector"]]]
    (testing (str ":cwd as " t)
      (let [r (call "shell" {:cmd "true" :cwd v})]
        (is (structured-error? r))
        (is (= :cwd (:arg r)))
        (is (= t (:arg/type r)))
        (is (re-find #":cwd" (:error/message r)))))))

(deftest non-map-shell-args-returns-error
  (doseq [args ["ls" 42 [:cmd "ls"]]]
    (testing (str "args as " (type args))
      (let [r (call "shell" args)]
        (is (structured-error? r))
        (is (= :args (:arg r)))))))

(deftest run-verify-cmd-guards-cmd-and-cwd
  (testing "a map where verify_cmd belongs"
    (let [r (proc/run-verify-cmd! {:cmd "ls"} user-dir 1000)]
      (is (false? (:ok? r)))
      (is (= -1 (:exit/code r)))
      (is (re-find #"map" (:error r)))
      (is (re-find #"string" (:error r)))
      (is (not (re-find #"ClassCastException" (:error r))))))
  (testing "a map where the verify cwd belongs"
    (let [r (proc/run-verify-cmd! "true" {:dir user-dir} 1000)]
      (is (false? (:ok? r)))
      (is (= -1 (:exit/code r)))
      (is (re-find #":cwd" (:error r)))
      (is (re-find #"map" (:error r))))))

(deftest browser-cli-and-document-read-guard-string-args
  (testing "browser_cli :url"
    (let [r (call "browser_cli" {:url {:href "https://example.com"} :timeout-ms 1000})]
      (is (structured-error? r))
      (is (= :url (:arg r)))
      (is (= "map" (:arg/type r)))))
  (testing "document_read :path"
    (let [r (call "document_read" {:path {:file "/etc/hosts"}})]
      (is (structured-error? r))
      (is (= :path (:arg r)))
      (is (= "map" (:arg/type r))))))

(deftest git-tools-guard-cwd-type
  (doseq [tool ["git_status" "git_diff" "git_log"]]
    (testing tool
      (let [r (call tool {:cwd {:dir user-dir}})]
        (is (structured-error? r))
        (is (= :cwd (:arg r)))
        (is (= "map" (:arg/type r)))))))

(deftest valid-string-args-still-run
  (testing "a real command string is unaffected by the guard"
    (let [r (call "shell" {:cmd "true" :cwd user-dir})]
      (is (= :ok (:status r)))
      (is (= 0 (:exit/code r)))))
  (testing "a real batch of command strings is unaffected"
    (let [r (call "shell" {:commands ["true" "true"] :cwd user-dir})]
      (is (= :ok (:status r)))
      (is (= 2 (:count r))))))
