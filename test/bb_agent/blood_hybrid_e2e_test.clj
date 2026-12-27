(ns bb-agent.blood-hybrid-e2e-test
  "End-to-end integration suite for the Babashka x Blood hybrid stack.

  Four layers, exercised together rather than one at a time:

    1. Contract - `tools/definitions`, `tools/optional-tools`,
       `tool/blood/handlers` and `tool/blood-schema/validate-args` must agree
       on the exact tool names and the exact action sets. One list, no drift.
    2. Code Mode - `blood-codemode/bindings-map` must cover every documented
       helper and route each one to the adapter underneath it.
    3. Chat - `blood-chat/handle-command!` must route `/blood help` and
       `/blood doctor` cleanly (text out, never an exception).
    4. Live smoke - guarded by the presence of bloodbankai, bloodunison and
       blood: drive a throwaway workspace through init -> create -> list ->
       ready -> prime, hash and LSP-check a file, define-then-assert in the
       Blood REPL, ask blood-doctor for a report, and render the benchmark
       comparison. Every temp dir is removed in a finally.

  The live part only ever creates directories under the system temp root and
  deletes them again; it reads binaries, it never mutates the repo."
  (:require [babashka.fs :as fs]
            [bb-agent.blood-bankai :as bankai]
            [bb-agent.blood-bench :as bench]
            [bb-agent.blood-chat :as chat]
            [bb-agent.blood-codemode :as cm]
            [bb-agent.blood-doctor :as doctor]
            [bb-agent.blood-repl :as brepl]
            [bb-agent.blood-unison :as unison]
            [bb-agent.blood-verify :as bv]
            [bb-agent.tool.blood :as blood-tool]
            [bb-agent.tool.blood-schema :as blood-schema]
            [bb-agent.tools :as tools]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

;; ---------------------------------------------------------------------------
;; Shared expectations
;; ---------------------------------------------------------------------------

(def ^:private blood-tool-names
  "The two tools the Blood schema module owns."
  ["blood_bankai" "blood_unison"])

(def ^:private required-args
  "The arguments each action requires, keyed [tool action] -> [key ...]."
  {"blood_bankai" {"show" [:id]
                   "create" [:title]
                   "snapshot" [:name]}
   "blood_unison" {"eval" [:expr]
                   "type" [:expr]
                   "hash" [:expr]
                   "format" [:expr]
                   "lsp-diag" [:file]
                   "verify" [:name :source]}})

(def ^:private missing-bin
  "A path that cannot exist: used to prove an action reached the adapter
  instead of being rejected as unknown, without running a real binary."
  "/nonexistent/dir/definitely-not-a-blood-binary")

(defn- args-for
  "Plausible arguments for one action, enough to satisfy its required keys."
  [tool action]
  (into {} (map (fn [k] [k (str "x-" (name k))]))
        (get-in required-args [tool action])))

(defn- advertised-names
  "The tool names `tools/definitions` advertises to the provider."
  []
  (set (map #(get-in % [:function :name]) tools/definitions)))

(defn- advertised-definition
  "The `tools/definitions` entry for one tool name, or nil."
  [tool-name]
  (->> tools/definitions
       (filter #(= tool-name (get-in % [:function :name])))
       first))

(defn- action-enum
  "The action enum `tools/definitions` advertises for one tool."
  [tool-name]
  (-> (advertised-definition tool-name)
      (get-in [:function :parameters :properties "action" :enum])
      set))

(defn- handler-actions
  "The action set the dispatcher owns for one tool."
  [tool-name]
  (case tool-name
    "blood_bankai" blood-tool/bankai-actions
    "blood_unison" blood-tool/unison-actions
    #{}))

(defn- schema-actions
  "The action set the schema module owns for one tool."
  [tool-name]
  (case tool-name
    "blood_bankai" blood-schema/bankai-actions
    "blood_unison" blood-schema/unison-actions
    #{}))

(defn- run-handler
  "Invoke the registered handler for one tool."
  [tool args]
  (let [v (get blood-tool/handlers tool)]
    (when v
      ((deref v) args))))

;; ---------------------------------------------------------------------------
;; 1. The contract: names and actions agree everywhere
;; ---------------------------------------------------------------------------

(deftest tool-name-sets-agree-across-the-stack
  (let [advertised (advertised-names)
        optional tools/optional-tools
        handlers (set (keys blood-tool/handlers))
        schema blood-schema/tool-names]
    (doseq [n blood-tool-names]
      (testing (str n " is advertised, optional, handled and described")
        (is (contains? advertised n))
        (is (contains? optional n))
        (is (contains? handlers n))
        (is (contains? schema n))))
    (testing "the handler registry and the schema module name the same tools"
      (is (= schema handlers)))
    (testing "definitions advertise exactly the schema module's Blood tools"
      (is (= (set blood-tool-names)
             (set (filter schema advertised)))))))

(deftest action-sets-agree-across-definitions-handlers-and-schema
  (doseq [tool blood-tool-names]
    (let [enum (action-enum tool)
          handler (handler-actions tool)
          schema (schema-actions tool)]
      (testing (str tool ": one action set, stated once")
        (is (seq enum))
        (is (= enum handler))
        (is (= enum schema))))))

(deftest validate-args-accepts-every-declared-action
  (doseq [tool blood-tool-names]
    (doseq [action (handler-actions tool)]
      (let [args (assoc (args-for tool action) :action action)
            r (blood-schema/validate-args tool args)]
        (is (:ok? r) (str tool "/" action " should validate: " (:error r)))))))

(deftest validate-args-rejects-what-it-must
  (doseq [tool blood-tool-names]
    (testing (str tool " rejects an unknown action")
      (let [r (blood-schema/validate-args tool {:action "definitely-not-an-action"})]
        (is (false? (:ok? r)))
        (is (re-find #"Unknown action" (:error r)))))
    (testing (str tool " rejects a request with no action")
      (let [r (blood-schema/validate-args tool {})]
        (is (false? (:ok? r)))
        (is (re-find #"requires :action" (:error r))))))
  (testing "an unknown tool is rejected"
    (let [r (blood-schema/validate-args "blood_nope" {:action "prime"})]
      (is (false? (:ok? r)))
      (is (re-find #"Unknown tool" (:error r))))))

(deftest handler-and-validator-agree-on-missing-required-args
  (doseq [tool blood-tool-names]
    (doseq [[action ks] (get required-args tool)]
      (let [args (assoc (dissoc (args-for tool action) (first ks)) :action action)
            v (blood-schema/validate-args tool args)
            h (run-handler tool args)]
        (testing (str tool "/" action " without :" (name (first ks)))
          (is (false? (:ok? v)))
          (is (= :error (:status h)))
          (is (re-find #"requires" (str (:error/message h)))))))))

(deftest every-declared-action-is-dispatched-not-unknown
  (doseq [tool blood-tool-names]
    (let [h (get blood-tool/handlers tool)]
      (is (var? h))
      (doseq [action (handler-actions tool)]
        (let [args (assoc (args-for tool action) :action action :bin missing-bin)
              r (run-handler tool args)]
          (testing (str tool "/" action " reaches the adapter")
            (is (not (re-find #"Unknown action" (str (:error/message r)))))
            (is (= :error (:status r)))
            (is (= :binary-missing (:error r))
                (str tool "/" action " did not get as far as the binary check"))))))))

;; ---------------------------------------------------------------------------
;; 2. Code Mode: bindings-map covers and routes every documented helper
;; ---------------------------------------------------------------------------

(defn- documented-helper-symbols
  "The helper symbols `cm/helpers-doc` documents, parsed out of the doc text
  itself - the doc is the specification, not a restatement of it."
  []
  (into #{} (map (fn [m] (symbol (second m))))
        (re-seq #"(?m)^[ \t]+(\S+)[ \t]+\S" cm/helpers-doc)))

(deftest bindings-map-covers-every-documented-helper
  (let [documented (documented-helper-symbols)
        m (cm/bindings-map)]
    (testing "the doc names a non-empty helper set"
      (is (seq documented)))
    (testing "the map injects exactly the documented helpers"
      (is (= documented (set (keys m)))))
    (doseq [sym documented]
      (testing (str sym " is a callable, defined in the namespace")
        (is (fn? (get m sym)))
        (is (some? (ns-resolve 'bb-agent.blood-codemode sym)))))
    (testing "helpers-doc itself is injected as a zero-arg fn"
      (let [doc ((get (cm/bindings-map) 'helpers-doc))]
        (is (string? doc))
        (is (= doc cm/helpers-doc))))))

(deftest bindings-map-routes-each-helper-to-its-adapter
  (let [m (cm/bindings-map)]
    (testing "the store helpers reach blood-bankai"
      (with-redefs [bankai/prime (fn [& _] {:ok? true :stub 'bbk-prime})
                    bankai/ready (fn [& _] {:ok? true :stub 'bbk-ready})
                    bankai/create! (fn [& _] {:ok? true :stub 'bbk-create!})
                    bankai/formula-presets (fn [& _] {:ok? true :stub 'bbk-presets})]
        (is (= 'bbk-prime (:stub ((get m 'bbk-prime)))))
        (is (= 'bbk-ready (:stub ((get m 'bbk-ready)))))
        (is (= 'bbk-create! (:stub ((get m 'bbk-create!) {:title "t"}))))
        (is (= 'bbk-presets (:stub ((get m 'bbk-presets)))))))
    (testing "the unison and verify helpers reach their adapters"
      (with-redefs [unison/eval-expr (fn [& _] {:ok? true :stub 'bu-eval})
                    unison/type-expr (fn [& _] {:ok? true :stub 'bu-type})
                    bv/content-hash (fn [& _] {:ok? true :stub 'bu-hash})
                    bv/lsp-check-file! (fn [& _] {:ok? true :stub 'bu-lsp})
                    bv/verify-snippet! (fn [& _] {:ok? true :stub 'bu-verify})]
        (is (= 'bu-eval (:stub ((get m 'bu-eval) "1 + 1"))))
        (is (= 'bu-type (:stub ((get m 'bu-type) "42"))))
        (is (= 'bu-hash (:stub ((get m 'bu-hash) "42"))))
        (is (= 'bu-lsp (:stub ((get m 'bu-lsp) "a.blood"))))
        (is (= 'bu-verify (:stub ((get m 'bu-verify) "n" "src"))))))
    (testing "the repl and doctor helpers reach their adapters"
      (with-redefs [brepl/eval! (fn [& _] {:ok? true :stub 'brepl-eval!})
                    doctor/doctor! (fn [& _] {:ok? true :stub 'doctor!})]
        (is (= 'brepl-eval!
               (:stub ((get m 'brepl-eval!) {:engine :vm :defs []} "assert 1u64 == 1u64"))))
        (is (= 'doctor! (:stub ((get m 'doctor!)))))))))

(deftest codemode-helpers-degrade-instead-of-throwing
  (let [m (cm/bindings-map)]
    (testing "a throwing store adapter becomes a value"
      (with-redefs [bankai/prime (fn [& _] (throw (ex-info "boom" {})))]
        (let [r ((get m 'bbk-prime))]
          (is (false? (:ok? r)))
          (is (= :exception (:error r))))))
    (testing "a throwing unison adapter becomes a value"
      (with-redefs [unison/eval-expr (fn [& _] (throw (ex-info "boom" {})))]
        (let [r ((get m 'bu-eval) "1")]
          (is (false? (:ok? r)))
          (is (= :exception (:error r))))))
    (testing "a throwing verify adapter becomes a value"
      (with-redefs [bv/content-hash (fn [& _] (throw (ex-info "boom" {})))]
        (let [r ((get m 'bu-hash) "1")]
          (is (false? (:ok? r)))
          (is (= :exception (:error r))))))
    (testing "a throwing repl adapter becomes a value"
      (with-redefs [brepl/eval! (fn [& _] (throw (ex-info "boom" {})))]
        (let [r ((get m 'brepl-eval!) {:engine :vm :defs []} "assert 1u64 == 1u64")]
          (is (false? (:ok? r)))
          (is (= :exception (:error r))))))
    (testing "a throwing doctor adapter becomes a value"
      (with-redefs [doctor/doctor! (fn [& _] (throw (ex-info "boom" {})))]
        (let [r ((get m 'doctor!))]
          (is (false? (:ok? r)))
          (is (= :exception (:error r))))))))

;; ---------------------------------------------------------------------------
;; 3. Chat: /blood help and /blood doctor route cleanly
;; ---------------------------------------------------------------------------

(deftest chat-routes-help-cleanly
  (let [out (chat/handle-command! "/blood help" {})]
    (is (string? out))
    (is (= (chat/usage-text) out))
    (doseq [sub ["/blood doctor" "/blood bankai" "/blood unison"
                 "/blood repl" "/blood help"]]
      (is (str/includes? out sub) (str "usage does not mention " sub))))
  (testing "the bare command is the same help"
    (is (= (chat/usage-text) (chat/handle-command! "/blood" {}))))
  (testing "a line that is not a /blood command is refused quietly"
    (is (= "" (chat/handle-command! "hello there" {})))))

(deftest chat-routes-doctor-cleanly
  (testing "the doctor route renders the report"
    (let [out (with-redefs [doctor/doctor! (fn [_] {:checks [] :total 0 :ok 0
                                                      :missing 0 :fail 0})
                             doctor/format-report (constantly "REPORT")]
                (chat/handle-command! "/blood doctor" {}))]
      (is (= "REPORT" out))))
  (testing "the doctor route forwards its run opts"
    (let [seen (atom nil)
          out (with-redefs [doctor/doctor! (fn [o] (reset! seen o)
                                               {:checks [] :total 0 :ok 0
                                                :missing 0 :fail 0})
                             doctor/format-report (constantly "REPORT")]
                (chat/handle-command! "/blood doctor"
                                      {:bankai {:cwd "/tmp/store"}
                                       :probes [:p]}))]
      (is (= "REPORT" out))
      (is (= [:p] (:probes @seen)))
      (is (= {:cwd "/tmp/store"} (:bankai @seen)))))
  (testing "a doctor that throws becomes prose, not a stack trace"
    (let [out (with-redefs [doctor/doctor! (fn [_] (throw (ex-info "probe died" {})))
                             doctor/format-report (constantly "REPORT")]
                (chat/handle-command! "/blood doctor" {}))]
      (is (str/includes? out "probe died")))))

(deftest chat-parses-help-and-doctor-into-their-own-routes
  (is (= :help (:command (chat/parse-command "/blood help"))))
  (is (= :help (:command (chat/parse-command "/blood"))))
  (is (= :doctor (:command (chat/parse-command "/blood doctor"))))
  (is (= :not-blood (:command (chat/parse-command "blood doctor")))))

;; ---------------------------------------------------------------------------
;; 4. Live end-to-end smoke (guarded by the binaries being installed)
;; ---------------------------------------------------------------------------

(defn- binaries-available?
  "True when bloodbankai, bloodunison and blood are all installed and
  executable - the guard for every live assertion below."
  []
  (and (bankai/available? {})
       (unison/available? {})
       (brepl/available? {})))

(defn- with-temp-workspace
  "Run `f` with a fresh throwaway workspace directory; the directory is
  deleted again whatever happens."
  [f]
  (let [dir (str (fs/create-temp-dir {:prefix "blood-hybrid-e2e-"}))]
    (try
      (f dir)
      (finally
        (fs/delete-tree dir)))))

(deftest live-bankai-store-round-trip-in-a-temp-workspace
  (when (binaries-available?)
    (with-temp-workspace
      (fn [dir]
        (let [init (bankai/init! {:cwd dir})
              created (bankai/create! {:cwd dir
                                       :title "hybrid e2e task"
                                       :description "written by the hybrid e2e suite"})
              listed (bankai/list-tasks {:cwd dir})
              ready (bankai/ready {:cwd dir})
              primed (bankai/prime {:cwd dir})]
          (testing "init! prepares the workspace and reads the briefing"
            (is (= dir (:dir init)))
            (is (fs/exists? (fs/path dir ".bankai")))
            (is (true? (:ok? init)) (str "init! failed: " (:err init))))
          (testing "create! files a task"
            (is (true? (:ok? created)) (str "create! failed: " (:err created))))
          (testing "list-tasks reads the store back"
            (is (true? (:ok? listed)) (str "list failed: " (:err listed)))
            (is (str/includes? (str (:out listed) " " (:data listed))
                                "hybrid e2e task")))
          (testing "ready answers with the startable tasks"
            (is (true? (:ok? ready)) (str "ready failed: " (:err ready))))
          (testing "prime reads the briefing again"
            (is (true? (:ok? primed)) (str "prime failed: " (:err primed)))))))))

(deftest live-blood-verify-hashes-and-lsp-checks-a-file
  (when (binaries-available?)
    (with-temp-workspace
      (fn [dir]
        (let [hashed (bv/content-hash "42")
              clean-file (fs/path dir "clean.blood")
              _ (spit (str clean-file) "42\n")
              lsp (bv/lsp-check-file! (str clean-file))
              bad-file (fs/path dir "broken.blood")
              _ (spit (str bad-file) "this is not blood @@@\n")
              lsp-bad (bv/lsp-check-file! (str bad-file))]
          (testing "content-hash returns a digest for an expression"
            (is (true? (:ok? hashed)) (str "content-hash failed: " (:err hashed)))
            (is (empty? (:err hashed)))
            (is (re-matches #"[0-9a-f]{64}" (str (:hash hashed)))
                (str "not a content hash: " (pr-str (:hash hashed)))))
          (testing "lsp-check-file! returns parsed diagnostics and a verdict"
            (is (true? (:ok? lsp)) (str "lsp-check-file! failed: " (:err lsp)))
            (is (vector? (:diagnostics lsp)))
            (is (boolean? (:clean? lsp)))
            (is (every? (fn [d] (contains? d :message)) (:diagnostics lsp))))
          (testing "a clean file carries no located diagnostic"
            (is (empty? (filter :line (:diagnostics lsp)))))
          (testing "a broken file is reported, not swallowed"
            (is (vector? (:diagnostics lsp-bad)))
            (is (seq (filter :line (:diagnostics lsp-bad))))
            (is (not (:clean? lsp-bad)))))))))

(deftest live-blood-repl-defines-then-asserts
  (when (binaries-available?)
    (let [session (brepl/new-session {})
          defined (brepl/eval! session "pub fn triple(n: i64) -> i64 { n + n + n }")
          next-session (:session defined)
          asserted (brepl/eval! next-session "assert triple(4) == 12")]
      (testing "the definition compiles"
        (is (true? (:ok? defined))
            (str "def eval failed: " (:err defined) (:out defined))))
      (testing "the definition is kept in the session"
        (is (= 1 (count (brepl/list-defs next-session)))))
      (testing "the assertion holds against the definition"
        (is (true? (:ok? asserted))
            (str "assert eval failed: " (:err asserted) (:out asserted)))))))

(deftest live-blood-doctor-reports-ok
  (when (binaries-available?)
    (with-temp-workspace
      (fn [dir]
        (bankai/init! {:cwd dir})
        (let [report (doctor/doctor! {:bankai {:cwd dir} :unison {}})
              text (doctor/format-report report)]
          (testing "every probe is healthy"
            (is (= 3 (:total report)))
            (is (= 3 (:ok report))
                (str "doctor rows: " (pr-str (:checks report))))
            (is (zero? (:fail report)))
            (is (zero? (:missing report))))
          (testing "the rendered report says OK"
            (is (str/includes? text "OK"))
            (is (not (str/includes? text "DEGRADED")))))))))

(deftest live-blood-bench-renders-a-non-empty-comparison
  (when (binaries-available?)
    (let [results (bench/compare-hybrid! {:n 2})
          table (bench/format-comparison results)]
      (testing "the trio is compared"
        (is (= 3 (count results)))
        (is (= ["theseus" "bloodbankai" "bloodunison"]
               (mapv :label results))))
      (testing "the comparison table is non-empty"
        (is (not (str/blank? table)))
        (is (>= (count (str/split-lines table)) 5))
        (doseq [label ["theseus" "bloodbankai" "bloodunison"]]
          (is (str/includes? table label)))
        (is (str/includes? table "p50"))
        (is (str/includes? table "speedup")))
      (testing "a binary that is on disk is never reported missing"
        (doseq [r results]
          (when (bench/available? (:bin r))
            (is (not= :binary-missing (:error r)))))))))
