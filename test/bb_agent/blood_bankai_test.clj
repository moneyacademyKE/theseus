(ns bb-agent.blood-bankai-test
  (:require [bb-agent.test-support :refer [live]]
            [babashka.fs :as fs]
            [bb-agent.blood-bankai :as bk]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

;; --- fixtures ---------------------------------------------------------------

(defn- temp-dir []
  (str (fs/create-temp-dir {:prefix "bloodbankai-test-"})))

(defn- stub!
  "Write an executable shell stub named `bloodbankai` into dir; return its path."
  [dir body]
  (let [path (str (fs/path dir "bloodbankai"))]
    (spit path body)
    (doto (java.io.File. ^String path) (.setExecutable true true))
    path))

;; --- pure helpers -----------------------------------------------------------

(deftest resolve-bin-precedence
  (testing "explicit :bin wins over env, env wins over default"
    (is (= "/explicit" (bk/resolve-bin {:bin "/explicit"} {"BLOODBANKAI_BIN" "/env"})))
    (is (= "/env" (bk/resolve-bin {} {"BLOODBANKAI_BIN" "/env"})))
    (is (= "/explicit" (bk/resolve-bin {:bin "/explicit"} {})))
    (is (= bk/default-bin (bk/resolve-bin {} {}))))
  (testing "blank values fall through to the next source"
    (is (= "/env" (bk/resolve-bin {:bin "  "} {"BLOODBANKAI_BIN" "/env"})))
    (is (= bk/default-bin (bk/resolve-bin {:bin ""} {"BLOODBANKAI_BIN" "   "}))))
  (testing "the default is the native binary path"
    (is (= "/Users/moe/.local/bin/bloodbankai" bk/default-bin))))

(deftest parse-output-json-and-plain
  (testing "JSON objects decode with keyword keys"
    (is (= {:id "bk-1" :ready true :count 2}
           (bk/parse-output "{\"id\":\"bk-1\",\"ready\":true,\"count\":2}"))))
  (testing "JSON arrays decode, even behind leading whitespace"
    (is (= [{:id "a"} {:id "b"}]
           (bk/parse-output "\n  [{\"id\":\"a\"},{\"id\":\"b\"}]\n"))))
  (testing "plain text comes back as the raw string"
    (is (= "no tasks ready\n" (bk/parse-output "no tasks ready\n")))
    (is (= "# BloodBankai briefing" (bk/parse-output "# BloodBankai briefing"))))
  (testing "blank output is nil"
    (is (nil? (bk/parse-output "")))
    (is (nil? (bk/parse-output "   \n")))
    (is (nil? (bk/parse-output nil))))
  (testing "malformed JSON degrades to the raw string instead of throwing"
    (is (= "{not json" (bk/parse-output "{not json")))
    (is (= "[1, 2" (bk/parse-output "[1, 2")))))

(deftest arg-construction
  (testing "create: title alone, then options in a stable order"
    (is (= ["create" "Fix the seam"] (bk/create-args {:title "Fix the seam"})))
    (is (= ["create" "T" "--priority" "2" "--kind" "task"]
           (bk/create-args {:title "T" :priority 2 :kind "task"})))
    (is (= ["create" "T" "--description" "body text" "--priority" "1"
            "--label" "a" "--label" "b"]
           (bk/create-args {:title "T" :description "body text" :priority 1
                            :labels ["a" "b"]})))
    (is (= ["create" "T" "--parent" "bk-1"]
           (bk/create-args {:title "T" :parent "bk-1"}))))
  (testing "priority accepts :pN keywords and single labels accept a string"
    (is (= ["create" "T" "--priority" "1"]
           (bk/create-args {:title "T" :priority :p1})))
    (is (= ["create" "T" "--priority" "0"]
           (bk/create-args {:title "T" :priority 0})))
    (is (= ["create" "T" "--label" "ops"]
           (bk/create-args {:title "T" :labels "ops"})))))

(deftest list-and-ready-argv
  (is (= ["list"] (bk/list-args {})))
  (is (= ["list" "--label" "port"] (bk/list-args {:label "port"})))
  (is (= ["list" "--human"] (bk/list-args {:human? true})))
  (is (= ["list" "--label" "port" "--human"] (bk/list-args {:label "port" :human? true})))
  (is (= ["ready"] (bk/ready-args {})))
  (is (= ["ready" "--label" "search"] (bk/ready-args {:label "search"}))))

;; --- missing binary ---------------------------------------------------------

(deftest missing-binary-is-graceful
  (let [dir (temp-dir)
        bin (str (fs/path dir "definitely-not-here"))]
    (try
      (is (false? (bk/available? {:bin bin})))
      (let [r (bk/run-cmd! ["list"] {:bin bin})]
        (is (false? (:ok? r)))
        (is (= :binary-missing (:error r)))
        (is (= 127 (:exit r)))
        (is (= "" (:out r)))
        (is (nil? (:data r)))
        (is (= bin (:bin r)))
        (is (string? (:err r))))
      (testing "every wrapper degrades the same way instead of throwing"
        (is (= :binary-missing (:error (bk/list-tasks {:bin bin}))))
        (is (= :binary-missing (:error (bk/create! {:title "x" :bin bin}))))
        (is (= :binary-missing (:error (bk/prime {:bin bin}))))
        (is (= :binary-missing (:error (bk/ready {:bin bin}))))
        (is (= :binary-missing (:error (bk/show "bk-1" {:bin bin}))))
        (is (= :binary-missing (:error (bk/init! {:bin bin :cwd dir})))))
      (finally (fs/delete-tree dir)))))

;; --- stub binary: seam behaviour without depending on the real CLI ----------

(deftest run-cmd-captures-parses-and-reports-exit
  (let [dir (temp-dir)]
    (try
      (testing "stdout JSON lands in :data, exit 0 in :ok?"
        (let [stub (stub! dir "#!/bin/sh\nprintf '{\"count\":2,\"ok\":true}'\n")
              r (bk/run-cmd! ["list"] {:bin stub})]
          (is (true? (bk/available? {:bin stub})))
          (is (true? (:ok? r)))
          (is (= 0 (:exit r)))
          (is (= {:count 2 :ok true} (:data r)))
          (is (= stub (:bin r)))))
      (testing "non-zero exit surfaces stderr and is not ok"
        (let [bad (stub! dir "#!/bin/sh\necho nope >&2\nexit 3\n")
              r (bk/run-cmd! ["ready"] {:bin bad})]
          (is (false? (:ok? r)))
          (is (= 3 (:exit r)))
          (is (str/includes? (:err r) "nope"))
          (is (nil? (:error r)))))
      (testing "plain-text stdout stays a string in :data"
        (let [stub (stub! dir "#!/bin/sh\nprintf '3 open, 0 ready'\n")
              r (bk/run-cmd! ["prime"] {:bin stub})]
          (is (true? (:ok? r)))
          (is (= "3 open, 0 ready" (:data r)))))
      (testing "an error payload makes :ok? false even on exit 0"
        (let [stub (stub! dir "#!/bin/sh\nprintf '{\"error\":\"no task\"}'\n")]
          (is (false? (:ok? (bk/run-cmd! ["show" "bk-x"] {:bin stub}))))))
      (finally (fs/delete-tree dir)))))

(deftest run-cmd-honours-the-deadline
  (let [dir (temp-dir)]
    (try
      (let [slow (stub! dir "#!/bin/sh\nsleep 5\n")
            r (bk/run-cmd! ["prime"] {:bin slow :timeout 150})]
        (is (false? (:ok? r)))
        (is (true? (:timeout? r)))
        (is (= 124 (:exit r)))
        (is (str/includes? (:err r) "timed out")))
      (finally (fs/delete-tree dir)))))

(deftest wrappers-pass-their-argv-to-the-binary
  (let [dir (temp-dir)]
    (try
      (let [echo (stub! dir "#!/bin/sh\nprintf '%s' \"$*\"\n")]
        (is (= "create My task --priority 2 --kind task --label ops"
               (:data (bk/create! {:title "My task" :priority 2 :kind "task"
                                   :labels ["ops"] :bin echo}))))
        (is (= "list --label port" (:data (bk/list-tasks {:label "port" :bin echo}))))
        (is (= "list --human" (:data (bk/list-tasks {:human? true :bin echo}))))
        (is (= "ready" (:data (bk/ready {:bin echo}))))
        (is (= "show bk-1" (:data (bk/show "bk-1" {:bin echo}))))
        (is (= "prime" (:data (bk/prime {:bin echo}))))
        (is (= "pipeline" (:data (bk/pipeline {:bin echo}))))
        (is (= "formula presets" (:data (bk/formula-presets {:bin echo}))))
        (is (= "snapshot create baseline" (:data (bk/snapshot! "baseline" {:bin echo}))))
        (is (= "branch list" (:data (bk/branch-list {:bin echo})))))
      (finally (fs/delete-tree dir)))))

;; --- live smoke against the real binary, in a throwaway workspace -----------

(deftest live-temp-workspace-smoke
  (live (bk/available?)
    (let [dir (temp-dir)
          opts {:cwd dir :timeout 15000}]
      (try
        (testing "init! materialises .bankai and the store opens"
          (let [i (bk/init! opts)]
            (is (true? (:ok? i)) (str "init failed: " (:out i) (:err i)))
            (is (fs/exists? (fs/path dir ".bankai")))))
        (let [created (bk/create! (assoc opts :title "Smoke task from bb adapter"
                                        :priority 2 :kind "task"
                                        :labels ["smoke"]))
              id (get-in created [:data :id])]
          (is (true? (:ok? created)) (str "create failed: " (:out created) (:err created)))
          (is (string? id))
          (testing "list sees the task as parsed JSON and as :human? text"
            (let [listed (bk/list-tasks opts)]
              (is (true? (:ok? listed)))
              (is (sequential? (:data listed)))
              (is (some #(= "Smoke task from bb adapter" (:title %)) (:data listed))))
            (let [human (bk/list-tasks (assoc opts :human? true))]
              (is (true? (:ok? human)))
              (is (string? (:data human)))
              (is (str/includes? (:out human) "Smoke task from bb adapter"))))
          (testing "show round-trips the id"
            (let [s (bk/show id opts)]
              (is (true? (:ok? s)) (str "show failed: " (:out s)))
              (is (= id (get-in s [:data :id])))))
          (testing "ready, prime, pipeline and formula presets answer"
            (is (true? (:ok? (bk/ready opts))))
            (let [p (bk/prime opts)]
              (is (true? (:ok? p)))
              (is (str/includes? (:out p) "BloodBankai")))
            (is (true? (:ok? (bk/pipeline opts))))
            (let [f (bk/formula-presets opts)]
              (is (true? (:ok? f)))
              (is (sequential? (:data f))))))
        (finally (fs/delete-tree dir))))))
