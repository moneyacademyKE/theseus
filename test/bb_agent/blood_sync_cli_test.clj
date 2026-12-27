(ns bb-agent.blood-sync-cli-test
  "Tests for the pure-args + read-only-beads CLI over blood-bankai-sync.

  Every fixture is a temp EDN file; the real `.beads/tasks.edn` and the real
  `bloodbankai` binary are never touched. The binary seam is replaced with
  `with-redefs` stubs that record what was asked for."
  (:require [babashka.fs :as fs]
            [bb-agent.blood-bankai :as bk]
            [bb-agent.blood-sync-cli :as cli]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

;; --- fixtures ---------------------------------------------------------------

(def ^:private bead-a
  {:id "bd-a1" :title "Fix the seam" :description "Body text"
   :priority :p1 :status :open :labels ["ops"]})

(def ^:private bead-b
  {:id "bd-b2" :title "Ship the thing" :description ""
   :priority :p3 :status :done :labels []})

(def ^:private bead-c
  {:id "bd-c3" :title "Third thing" :description "More"
   :priority :p2 :status :open :labels []})

(def ^:private ok-result
  {:ok? true :exit 0 :out "" :err "" :bin "stub"})

(defn- with-temp-edn
  "Write `data` to a temp .edn file and call `f` with its path. A string is
  written verbatim (for malformed-EDN fixtures); anything else is pr-str'd."
  [data f]
  (let [dir (fs/create-temp-dir {:prefix "blood-sync-cli-test-"})
        path (str (fs/path dir "beads.edn"))]
    (try
      (spit path (if (string? data) data (pr-str data)))
      (f path)
      (finally
        (fs/delete-tree dir)))))

(defn- list-stub
  "A list-tasks stub answering with `tasks` (a value or a thunk) and recording
  the call."
  [tasks calls]
  (fn [opts]
    (swap! calls conj {:op :list :opts opts})
    (assoc ok-result :data (if (fn? tasks) (tasks) tasks))))

(defn- create-stub
  "A create! stub that appends the task it was asked to make to `store`."
  [store calls]
  (fn [m]
    (swap! calls conj {:op :create :m m})
    (let [task {:id (str "bk-" (inc (count @store)))
                :title (:title m)
                :labels (:labels m)}]
      (swap! store conj task)
      (assoc ok-result :data task))))

(defn- creates
  "The create! calls recorded in a call log."
  [calls]
  (filter #(= :create (:op %)) calls))

;; --- parse-args -------------------------------------------------------------

(deftest parse-args-defaults-to-a-dry-run
  (let [opts (cli/parse-args [])]
    (is (nil? (:beads-file opts)))
    (is (false? (:apply? opts)))
    (is (nil? (:limit opts)))
    (is (false? (:help? opts)))
    (is (nil? (:unknown opts)))
    (is (nil? (:error opts)))))

(deftest parse-args-reads-the-beads-file
  (let [opts (cli/parse-args ["--beads-file" "/tmp/beads.edn"])]
    (is (= "/tmp/beads.edn" (:beads-file opts)))
    (is (nil? (:error opts)))))

(deftest parse-args-accepts-the-equals-form
  (let [opts (cli/parse-args ["--beads-file=/tmp/beads.edn"])]
    (is (= "/tmp/beads.edn" (:beads-file opts)))
    (is (nil? (:error opts)))))

(deftest parse-args-recognises-apply
  (let [opts (cli/parse-args ["--apply"])]
    (is (true? (:apply? opts)))
    (is (nil? (:error opts)))))

(deftest parse-args-reads-the-limit
  (let [opts (cli/parse-args ["--limit" "7"])]
    (is (= 7 (:limit opts)))
    (is (nil? (:error opts)))))

(deftest parse-args-accepts-limit-with-an-equals-sign
  (let [opts (cli/parse-args ["--limit=7"])]
    (is (= 7 (:limit opts)))
    (is (nil? (:error opts)))))

(deftest parse-args-recognises-help
  (is (true? (:help? (cli/parse-args ["--help"]))))
  (is (true? (:help? (cli/parse-args ["-h"])))))

(deftest parse-args-rejects-an-unknown-flag
  (let [opts (cli/parse-args ["--bogus"])]
    (is (= "--bogus" (:unknown opts)))
    (is (nil? (:error opts)))))

(deftest parse-args-rejects-a-beads-file-without-a-value
  (let [opts (cli/parse-args ["--beads-file"])]
    (is (= "--beads-file needs a path" (:error opts)))
    (is (nil? (:beads-file opts)))))

(deftest parse-args-rejects-a-limit-without-a-value
  (let [opts (cli/parse-args ["--limit"])]
    (is (= "--limit needs a number" (:error opts)))
    (is (nil? (:limit opts)))))

(deftest parse-args-rejects-a-non-numeric-limit
  (let [opts (cli/parse-args ["--limit" "abc"])]
    (is (= "--limit must be a positive integer" (:error opts)))
    (is (nil? (:limit opts)))))

(deftest parse-args-rejects-a-zero-or-negative-limit
  (is (= "--limit must be a positive integer"
         (:error (cli/parse-args ["--limit" "0"]))))
  (is (= "--limit must be a positive integer"
         (:error (cli/parse-args ["--limit" "-3"])))))

(deftest parse-args-parses-a-combination
  (let [opts (cli/parse-args ["--beads-file" "/tmp/b.edn" "--apply" "--limit" "3"])]
    (is (= "/tmp/b.edn" (:beads-file opts)))
    (is (true? (:apply? opts)))
    (is (= 3 (:limit opts)))
    (is (nil? (:unknown opts)))
    (is (nil? (:error opts)))))

;; --- load-beads-readonly ----------------------------------------------------

(deftest load-reads-a-vector-payload
  (with-temp-edn [bead-a bead-b]
    (fn [path]
      (let [r (cli/load-beads-readonly path)]
        (is (true? (:ok? r)))
        (is (nil? (:error r)))
        (is (= 2 (:count r)))
        (is (= ["bd-a1" "bd-b2"] (mapv :id (:beads r))))))))

(deftest load-reads-a-tasks-map-payload
  (with-temp-edn {:tasks [bead-a]}
    (fn [path]
      (let [r (cli/load-beads-readonly path)]
        (is (true? (:ok? r)))
        (is (= 1 (:count r)))
        (is (= "bd-a1" (:id (first (:beads r)))))))))

(deftest load-reads-a-beads-map-payload
  (with-temp-edn {:beads [bead-a bead-b]}
    (fn [path]
      (let [r (cli/load-beads-readonly path)]
        (is (true? (:ok? r)))
        (is (= 2 (:count r)))
        (is (= ["bd-a1" "bd-b2"] (mapv :id (:beads r))))))))

(deftest load-reads-a-beads-map-keyed-by-id
  (with-temp-edn {:beads {"bd-k1" {:title "Keyed bead" :status :open}}}
    (fn [path]
      (let [r (cli/load-beads-readonly path)]
        (is (true? (:ok? r)))
        (is (= 1 (:count r)))
        (is (= "bd-k1" (:id (first (:beads r)))))
        (is (= "Keyed bead" (:title (first (:beads r)))))))))

(deftest load-does-not-mutate-the-file
  (with-temp-edn {:beads [bead-a]}
    (fn [path]
      (let [before (slurp path)]
        (cli/load-beads-readonly path)
        (is (= before (slurp path))
            "the beads file must be byte-identical after a read")))))

(deftest load-reports-a-missing-file
  (let [r (cli/load-beads-readonly "/definitely/not/here.edn")]
    (is (false? (:ok? r)))
    (is (= :file-missing (:error r)))
    (is (= [] (:beads r)))
    (is (= 0 (:count r)))))

(deftest load-reports-an-unparseable-file
  (with-temp-edn "{:beads [ this is not edn"
    (fn [path]
      (let [r (cli/load-beads-readonly path)]
        (is (false? (:ok? r)))
        (is (= :unreadable (:error r)))
        (is (= [] (:beads r)))))))

(deftest load-rejects-an-unknown-shape
  (with-temp-edn "\"just a string\""
    (fn [path]
      (let [r (cli/load-beads-readonly path)]
        (is (false? (:ok? r)))
        (is (= :invalid-shape (:error r)))
        (is (= [] (:beads r)))))))

(deftest load-rejects-a-blank-path
  (let [r (cli/load-beads-readonly "")]
    (is (false? (:ok? r)))
    (is (= :no-path (:error r)))))

(deftest load-rejects-a-directory
  (let [dir (fs/create-temp-dir {:prefix "blood-sync-cli-dir-"})]
    (try
      (let [r (cli/load-beads-readonly (str dir))]
        (is (false? (:ok? r)))
        (is (= :not-a-file (:error r))))
      (finally
        (fs/delete-tree dir)))))

;; --- format-result ----------------------------------------------------------

(deftest format-result-summarises-a-dry-run
  (let [text (cli/format-result {:mode :dry-run :path "/tmp/b.edn"
                                  :beads-count 3 :total-count 3 :limited? false
                                  :planned [{:title "a"} {:title "b"}]
                                  :created [] :skipped [{:bead-id "x"}]
                                  :error nil})]
    (is (str/includes? text "dry run"))
    (is (str/includes? text "3 bead(s)"))
    (is (str/includes? text "2 to create"))
    (is (str/includes? text "1 skipped"))
    (is (not (str/includes? text "failed")))))

(deftest format-result-summarises-an-apply
  (let [text (cli/format-result {:mode :apply :path "/tmp/b.edn"
                                  :beads-count 3 :total-count 3 :limited? false
                                  :planned [] :created [{:title "a"} {:title "b"}]
                                  :skipped [{:bead-id "x"}] :error nil})]
    (is (str/includes? text "apply"))
    (is (str/includes? text "2 created"))
    (is (str/includes? text "1 skipped"))))

(deftest format-result-shows-a-limit
  (let [text (cli/format-result {:mode :dry-run :path "/tmp/b.edn"
                                  :beads-count 2 :total-count 5 :limited? true
                                  :planned [] :created [] :skipped [] :error nil})]
    (is (str/includes? text "2 of 5 bead(s)"))))

(deftest format-result-explains-a-failure
  (let [text (cli/format-result {:mode :dry-run :path "/tmp/b.edn"
                                  :beads-count 0 :total-count 0 :limited? false
                                  :planned [] :created [] :skipped []
                                  :error :file-missing})]
    (is (str/includes? text "failed"))
    (is (str/includes? text "/tmp/b.edn"))))

;; --- -main ------------------------------------------------------------------

(deftest main-prints-help-and-exits-zero
  (let [out (with-out-str (is (= 0 (cli/-main "--help"))))]
    (is (str/includes? out "--beads-file"))
    (is (str/includes? out "--apply"))))

(deftest main-rejects-an-unknown-argument
  (let [out (with-out-str (is (= 1 (cli/-main "--bogus"))))]
    (is (str/includes? out "--bogus"))))

(deftest main-requires-a-beads-file
  (let [out (with-out-str (is (= 1 (cli/-main))))]
    (is (str/includes? out "no beads file given"))))

(deftest main-fails-on-a-missing-file
  (let [out (with-out-str (is (= 1 (cli/-main "--beads-file" "/definitely/not/here.edn"))))]
    (is (str/includes? out "failed"))
    (is (str/includes? out "not found"))))

(deftest main-dry-run-creates-nothing
  (with-temp-edn [bead-a bead-b]
    (fn [path]
      (let [calls (atom [])
            store (atom [])
            out (with-out-str
                  (is (= 0 (with-redefs [bk/list-tasks (list-stub [] calls)
                                         bk/create! (create-stub store calls)]
                             (cli/-main "--beads-file" path)))))]
        (is (str/includes? out "dry run"))
        (is (str/includes? out "2 to create"))
        (is (empty? (creates @calls)) "a dry run must not create anything")
        (is (empty? @store) "a dry run must not touch the store")))))

(deftest main-apply-creates-the-missing-tasks
  (with-temp-edn [bead-a bead-b]
    (fn [path]
      (let [calls (atom [])
            store (atom [])
            out (with-out-str
                  (is (= 0 (with-redefs [bk/list-tasks (list-stub [] calls)
                                         bk/create! (create-stub store calls)]
                             (cli/-main "--beads-file" path "--apply")))))]
        (is (str/includes? out "apply"))
        (is (str/includes? out "2 created"))
        (is (= 2 (count @store)))
        (is (= 2 (count (creates @calls))))
        (is (= "Fix the seam" (:title (:m (first (creates @calls))))))))))

(deftest main-apply-limits-the-beads
  (with-temp-edn [bead-a bead-b bead-c]
    (fn [path]
      (let [calls (atom [])
            store (atom [])
            out (with-out-str
                  (is (= 0 (with-redefs [bk/list-tasks (list-stub [] calls)
                                         bk/create! (create-stub store calls)]
                             (cli/-main "--beads-file" path "--apply" "--limit" "2")))))]
        (is (str/includes? out "2 of 3 bead(s)"))
        (is (= 2 (count @store)))
        (is (= 2 (count (creates @calls))))))))

(deftest main-reports-a-create-failure
  (with-temp-edn [bead-a]
    (fn [path]
      (let [out (with-out-str
                  (is (= 1 (with-redefs [bk/list-tasks (list-stub [] (atom []))
                                         bk/create! (fn [_] {:ok? false :exit 1
                                                             :err "boom" :bin "stub"})]
                             (cli/-main "--beads-file" path "--apply")))))]
        (is (str/includes? out "failed"))))))

(deftest main-leaves-the-beads-file-untouched
  (with-temp-edn {:beads [bead-a bead-b]}
    (fn [path]
      (let [before (slurp path)]
        (with-redefs [bk/list-tasks (list-stub [] (atom []))
                      bk/create! (fn [_] {:ok? true :data {:title "x"} :bin "stub"})]
          (with-out-str (cli/-main "--beads-file" path "--apply")))
        (is (= before (slurp path))
            "the beads file must be byte-identical after an apply run")))))

(deftest main-fails-when-the-binary-is-missing
  (with-temp-edn [bead-a]
    (fn [path]
      (let [out (with-out-str
                  (is (= 1 (with-redefs [bk/list-tasks (fn [_] {:ok? false :exit 127
                                                                 :err "nope" :bin "stub"
                                                                 :error :binary-missing})
                                         bk/create! (fn [_] {:ok? true :data {} :bin "stub"})]
                             (cli/-main "--beads-file" path)))))]
        (is (str/includes? out "failed"))
        (is (str/includes? out "binary not found"))))))