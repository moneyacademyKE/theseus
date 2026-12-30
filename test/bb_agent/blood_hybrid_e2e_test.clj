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

    5. The two adapter tools - `blood_session_scan` and `blood_brain_search`
       are advertised, optional, registered and dispatched, and both answer
       over a throwaway session-log / brain corpus.
    6. The two adapters directly - `blood-session-scan/scan!` and
       `blood-brain-search/search!` return the same counts from the native
       kernel and the pure-Babashka fallback.
    7. Chat - `/blood scan` and `/blood brain` route cleanly against that same
       corpus.
    8. Code Mode - `scan-sessions!` and `search-brain!` are in
       `blood-codemode/bindings-map`, route to their adapters, and degrade a
       throw instead of raising one.
    9. Doctor - `doctor! {:include-scan? true :include-brain? true}` appends
       the two opt-in kernel probes to the three default rows.

  The live part only ever creates directories under the system temp root and
  deletes them again; it reads binaries, it never mutates the repo."
  (:require [bb-agent.test-support :refer [live]]
            [babashka.fs :as fs]
            [bb-agent.blood-bankai :as bankai]
            [bb-agent.blood-bench :as bench]
            [bb-agent.blood-brain-search :as bbrain]
            [bb-agent.blood-chat :as chat]
            [bb-agent.blood-codemode :as cm]
            [bb-agent.blood-doctor :as doctor]
            [bb-agent.blood-repl :as brepl]
            [bb-agent.blood-session-scan :as bscan]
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
  "The arguments each action requires, keyed [tool action] -> [key ...].
  Derived from the schema module so the dispatcher and this contract cannot
  drift: one table, not two copies."
  {"blood_bankai" (into {} (map (fn [[k v]] [k (mapv first v)]))
                        blood-schema/bankai-required)
   "blood_unison" (into {} (map (fn [[k v]] [k (mapv first v)]))
                        blood-schema/unison-required)})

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

(defn- handler-var
  "The registered handler var for one Blood tool, from whichever of the three
  registries owns it: the store tools keep their own map, and each adapter tool
  keeps its own beside it."
  [tool]
  (or (get blood-tool/handlers tool)
      (get blood-tool/session-scan-handlers tool)
      (get blood-tool/brain-search-handlers tool)))

(defn- run-handler
  "Invoke the registered handler for one tool."
  [tool args]
  (when-let [v (handler-var tool)]
    ((deref v) args)))

;; --- throwaway corpora ------------------------------------------------------
;; One miniature session log and one miniature brain corpus, built per test in
;; the system temp root and deleted again, so every count below is checked
;; against a fixture whose expected answer is stated once.

(def ^:private session-log
  "A miniature Theseus session log carrying one of every marker the scanner
  counts, so a count of one is a real answer rather than a coincidence."
  (str/join "\n"
            ["{:turn/id 1, :turn/started-at-ms 1000, :turn/ok false}"
             " {:tool/name \"read_file\", :status :error}"
             " {:tool/name \"edit_file\", :status :denied}"
             " {:tool/name \"shell\", :status :ok}"
             " {:turn/id 2, :turn/started-at-ms 2000, :turn/ok true}"
             " {:turn/progress-halted? true}"]))

(def ^:private expected-session-counts
  "What the miniature log must count, engine-independently: the native kernel
  and the pure-Babashka fallback agree on every one of these keys."
  {:files 1 :turns 2 :halted_turns 1 :tool_results 3 :errors 1 :denied 1
   :cce 0 :old_text_not_found 0 :syntax_refused 0 :telegram_no_chat 0
   :progress_halted 1})

(def ^:private brain-pages
  "The brain corpus the search runs over: two pages carrying the query terms,
  one sharing a term with another page (so :limit has something to cap), and
  one .txt page proving both extensions are read."
  {"task-plane.md" "# Task plane\nthe task plane owns beads\n"
   "goal-methodology.md" "# Goals\nnothing to see here\n"
   "task-notes.md" "# task notes\ntask task again\n"
   "notes.txt" "plain text needle in a txt file\n"})

(defn- temp-dir!
  "A fresh directory under the system temp root, prefixed so any leak is
  attributable to this suite."
  [prefix]
  (str (fs/create-temp-dir {:prefix prefix})))

(defn- write-session-log!
  "Write the miniature session log into `dir` and return it."
  [dir]
  (spit (str (fs/path dir "session-2026-01-01.edn")) session-log)
  dir)

(defn- write-brain-corpus!
  "Write the brain corpus into `dir` and return it."
  [dir]
  (doseq [[name text] brain-pages]
    (spit (str (fs/path dir name)) text))
  dir)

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
  (live (binaries-available?)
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
  (live (binaries-available?)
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
  (live (binaries-available?)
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
  (live (binaries-available?)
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
  (live (binaries-available?)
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
          (live (bench/available? (:bin r))
            (is (not= :binary-missing (:error r)))))))))

;; ---------------------------------------------------------------------------
;; 5. blood_session_scan and blood_brain_search: contract and handlers
;; ---------------------------------------------------------------------------

(def ^:private adapter-tool-names
  "The two optional tools that delegate to an adapter rather than to a native
  argv. Each keeps its own registry beside the store tools' `handlers`."
  ["blood_session_scan" "blood_brain_search"])

(defn- all-handlers
  "Every registered Blood tool handler, across the four registries."
  []
  (merge blood-tool/handlers
         blood-tool/session-scan-handlers
         blood-tool/brain-search-handlers
         blood-tool/tier1-handlers))

(defn- blood-advertised-names
  "The `blood_*` tool names `tools/definitions` advertises."
  []
  (set (filter #(str/starts-with? (str %) "blood_") (advertised-names))))

(deftest adapter-tools-are-advertised-optional-and-handled
  (let [advertised (blood-advertised-names)
        handled (all-handlers)]
    (testing "the advertised blood tools are all nine, one handler each"
      (is (= #{"blood_bankai" "blood_unison"
               "blood_session_scan" "blood_brain_search"
               "blood_coords" "blood_file_search"
               "blood_usage_stats" "blood_shell_lexer"
               "blood_unison_repl"}
             advertised))
      (is (= advertised (set (keys handled)))))
    (doseq [n adapter-tool-names]
      (testing (str n " is optional, handled, and described by a schema")
        (is (contains? tools/optional-tools n))
        (is (var? (get handled n)))
        (is (= n (get-in (advertised-definition n) [:function :name])))))
    (testing "the store tools' own registry and schema stay the two store tools"
      (is (= #{"blood_bankai" "blood_unison"} (set (keys blood-tool/handlers))))
      (is (= blood-schema/tool-names (set (keys blood-tool/handlers))))
      (is (= (set blood-tool-names)
             (set (map #(get-in % [:function :name])
                       blood-schema/definitions))))
      (is (= #{"blood_session_scan"}
             (set (keys blood-tool/session-scan-handlers))))
      (is (= #{"blood_brain_search"}
             (set (keys blood-tool/brain-search-handlers)))))
    (testing "each adapter tool ships the arguments it actually reads"
      (is (= #{"path" "no-fallback" "bin" "timeout"}
             (set (keys (get-in (advertised-definition "blood_session_scan")
                                [:function :parameters :properties])))))
      (is (= ["query"]
             (get-in (advertised-definition "blood_brain_search")
                     [:function :parameters :required])))
      (is (contains? (get-in (advertised-definition "blood_brain_search")
                             [:function :parameters :properties])
                     "dir")))))

(deftest adapter-tool-handlers-scan-and-search-a-throwaway-corpus
  (let [scan-dir (temp-dir! "blood-hybrid-tool-scan-")
        brain-dir (temp-dir! "blood-hybrid-tool-brain-")]
    (try
      (write-session-log! scan-dir)
      (write-brain-corpus! brain-dir)
      (testing "blood_session_scan scans a directory and summarizes it"
        (let [r (run-handler "blood_session_scan" {:path scan-dir})]
          (is (= :ok (:status r)) (str "scan failed: " (:error/message r)))
          (is (= "blood_session_scan" (:tool/name r)))
          (is (= scan-dir (:path r)))
          (is (contains? #{:blood :babashka} (:engine r)))
          (is (= expected-session-counts
                 (select-keys (:data r) (keys expected-session-counts))))
          (is (str/includes? (str (:summary r)) "turns=2"))))
      (testing "blood_brain_search searches a directory and summarizes it"
        (let [r (run-handler "blood_brain_search" {:dir brain-dir :query "beads"})]
          (is (= :ok (:status r)) (str "search failed: " (:error/message r)))
          (is (= "blood_brain_search" (:tool/name r)))
          (is (= brain-dir (:dir r)))
          (is (= "beads" (:query r)))
          (is (= 4 (get-in r [:data :files_scanned])))
          (is (= 1 (get-in r [:data :total_hits])))
          (is (str/ends-with? (str (get-in r [:data :hits 0 :path]))
                              "task-plane.md"))
          (is (str/includes? (str (:summary r)) "task-plane.md"))))
      (testing "blood_brain_search caps the hits but reports the true total"
        (let [r (run-handler "blood_brain_search"
                             {:dir brain-dir :query "task" :limit 1})]
          (is (= :ok (:status r)))
          (is (= 1 (count (get-in r [:data :hits]))))
          (is (= 2 (get-in r [:data :total_hits])))))
      (finally
        (fs/delete-tree scan-dir)
        (fs/delete-tree brain-dir)))
    (testing "no temp directory survives the run"
      (is (not (fs/exists? scan-dir)))
      (is (not (fs/exists? brain-dir))))))

(deftest adapter-tool-handlers-report-failures-as-values
  (testing "a scan told not to fall back reports the absent binary"
    (let [r (run-handler "blood_session_scan"
                         {:path "/tmp" :bin missing-bin :no-fallback true})]
      (is (= :error (:status r)))
      (is (= :binary-missing (:error r)))
      (is (false? (:executed? r)))
      (is (str/includes? (str (:error/message r)) "blood_session_scan failed"))))
  (testing "a search told not to fall back reports the absent binary"
    (let [r (run-handler "blood_brain_search"
                         {:query "beads" :dir "/tmp" :bin missing-bin
                          :no_fallback true})]
      (is (= :error (:status r)))
      (is (= :binary-missing (:error r)))
      (is (false? (:executed? r)))
      (is (str/includes? (str (:error/message r)) "blood_brain_search failed"))))
  (testing "a search with no query is refused before anything runs"
    (let [r (run-handler "blood_brain_search" {:dir "/tmp"})]
      (is (= :error (:status r)))
      (is (false? (:executed? r)))
      (is (str/includes? (str (:error/message r)) "requires :query")))))

;; ---------------------------------------------------------------------------
;; 6. The two adapters, directly, over a throwaway corpus
;; ---------------------------------------------------------------------------

(deftest live-adapters-scan-and-search-a-throwaway-corpus
  (let [scan-dir (temp-dir! "blood-hybrid-adapter-scan-")
        brain-dir (temp-dir! "blood-hybrid-adapter-brain-")]
    (try
      (write-session-log! scan-dir)
      (write-brain-corpus! brain-dir)
      (testing "scan! counts the log's markers, whichever engine answers"
        (let [r (bscan/scan! scan-dir)]
          (is (true? (:ok? r)) (str "scan! failed: " (:err r)))
          (is (contains? #{:blood :babashka} (:engine r)))
          (is (= expected-session-counts
                 (select-keys (:data r) (keys expected-session-counts))))
          (is (pos? (get-in r [:data :bytes])))
          (is (= 1 (get-in r [:data :files])))))
      (testing "scan! with :no-fallback? is a value when the binary is absent"
        (let [r (bscan/scan! scan-dir {:bin missing-bin :no-fallback? true})]
          (is (false? (:ok? r)))
          (is (= :binary-missing (:error r)))
          (is (= :blood (:engine r)))))
      (testing "scan! renders one operator line"
        (let [text (bscan/format-summary (bscan/scan! scan-dir))]
          (is (str/starts-with? text "blood-session-scan ["))
          (is (str/includes? text "1 files"))
          (is (str/includes? text "turns=2"))
          (is (str/includes? text "denied=1"))))
      (testing "search! ranks the page carrying the query first"
        (let [r (bbrain/search! brain-dir "beads")]
          (is (true? (:ok? r)) (str "search! failed: " (:err r)))
          (is (contains? #{:blood :babashka} (:engine r)))
          (is (= 4 (get-in r [:data :files_scanned])))
          (is (= 1 (get-in r [:data :total_hits])))
          (let [hit (get-in r [:data :hits 0])]
            (is (str/ends-with? (str (:path hit)) "task-plane.md"))
            (is (pos? (:score hit)))
            (is (= 1 (:matched_terms hit)))
            (is (pos? (:line hit)))
            (is (string? (:snippet hit))))))
      (testing "search! caps :hits at :limit while :total_hits stays honest"
        (let [r (bbrain/search! brain-dir "task" {:limit 1})]
          (is (true? (:ok? r)))
          (is (= 1 (count (get-in r [:data :hits]))))
          (is (= 2 (get-in r [:data :total_hits])))))
      (testing "search! formats its hits for a phone"
        (let [text (bbrain/format-results (bbrain/search! brain-dir "beads"))]
          (is (str/starts-with? text "blood-brain-search ["))
          (is (str/includes? text "scanned 4 files"))
          (is (str/includes? text "task-plane.md"))))
      (finally
        (fs/delete-tree scan-dir)
        (fs/delete-tree brain-dir)))
    (testing "no temp directory survives the run"
      (is (not (fs/exists? scan-dir)))
      (is (not (fs/exists? brain-dir))))))

;; ---------------------------------------------------------------------------
;; 7. Chat: /blood scan and /blood brain route cleanly
;; ---------------------------------------------------------------------------

(deftest chat-routes-scan-cleanly
  (let [dir (temp-dir! "blood-hybrid-chat-scan-")]
    (try
      (write-session-log! dir)
      (testing "a path on the line is scanned"
        (let [out (chat/handle-command! (str "/blood scan " dir) {})]
          (is (string? out))
          (is (str/starts-with? out "blood-session-scan ["))
          (is (str/includes? out "1 files"))
          (is (str/includes? out "turns=2"))))
      (testing ":scan-path supplies the target when the line names none"
        (let [out (chat/handle-command! "/blood scan" {:scan-path dir})]
          (is (str/includes? out "1 files"))
          (is (str/includes? out "turns=2"))))
      (testing "the parser keeps an absent path absent"
        (is (= :scan (:command (chat/parse-command "/blood scan"))))
        (is (nil? (:path (chat/parse-command "/blood scan"))))
        (is (= dir (:path (chat/parse-command (str "/blood scan " dir))))))
      (finally
        (fs/delete-tree dir)))
    (testing "the scan directory does not survive the run"
      (is (not (fs/exists? dir))))))

(deftest chat-routes-brain-cleanly
  (let [dir (temp-dir! "blood-hybrid-chat-brain-")]
    (try
      (write-brain-corpus! dir)
      (testing "a query searches the brain corpus"
        (let [out (chat/handle-command! "/blood brain beads" {:brain-dir dir})]
          (is (string? out))
          (is (str/starts-with? out "blood-brain-search ["))
          (is (str/includes? out "scanned 4 files"))
          (is (str/includes? out "task-plane.md"))))
      (testing ":brain-limit reaches the adapter"
        (let [out (chat/handle-command! "/blood brain task"
                                        {:brain-dir dir :brain-limit 1})]
          (is (str/includes? out "task"))
          (is (str/includes? out "hits (top 1)"))))
      (testing "the query keeps its spaces"
        (is (= "task plane"
               (:query (chat/parse-command "/blood brain task plane")))))
      (testing "a brain line with no query is usage, not a search"
        (is (str/includes? (chat/handle-command! "/blood brain" {:brain-dir dir})
                           "Usage: /blood brain")))
      (finally
        (fs/delete-tree dir)))
    (testing "the brain directory does not survive the run"
      (is (not (fs/exists? dir))))))

;; ---------------------------------------------------------------------------
;; 8. Code Mode: scan-sessions! and search-brain!
;; ---------------------------------------------------------------------------

(deftest codemode-scan-and-brain-helpers-route-to-their-adapters
  (let [m (cm/bindings-map)]
    (testing "scan-sessions! reaches the session scanner"
      (with-redefs [bscan/scan! (fn [path opts] {:ok? true :stub [:scan path opts]})]
        (is (= [:scan "/tmp/sessions" {:no-fallback? true}]
               (:stub ((get m 'scan-sessions!) "/tmp/sessions"
                       {:no-fallback? true}))))))
    (testing "search-brain! reaches the brain search adapter"
      (with-redefs [bbrain/search! (fn [dir q opts]
                                     {:ok? true :stub [:brain dir q opts]})]
        (is (= [:brain "/tmp/brain" "needle" {:limit 3}]
               (:stub ((get m 'search-brain!) "/tmp/brain" "needle" {:limit 3}))))))
    (testing "the one-argument form searches the Theseus brain directory"
      (let [seen (atom nil)]
        (with-redefs [bbrain/search! (fn [dir q _] (reset! seen [dir q])
                                       {:ok? true :data {}})]
          ((get m 'search-brain!) "needle"))
        (is (= "needle" (second @seen)))
        (is (= (blood-tool/default-brain-dir) (first @seen)))))))

(deftest codemode-scan-and-brain-helpers-answer-live
  (let [scan-dir (temp-dir! "blood-hybrid-cm-scan-")
        brain-dir (temp-dir! "blood-hybrid-cm-brain-")
        m (cm/bindings-map)]
    (try
      (write-session-log! scan-dir)
      (write-brain-corpus! brain-dir)
      (testing "scan-sessions! hands the scanner's own receipt back"
        (let [r ((get m 'scan-sessions!) scan-dir)]
          (is (true? (:ok? r)) (str "scan failed: " (:err r)))
          (is (contains? #{:blood :babashka} (:engine r)))
          (is (= expected-session-counts
                 (select-keys (:data r) (keys expected-session-counts))))))
      (testing "search-brain! hands the searcher's own receipt back"
        (let [r ((get m 'search-brain!) brain-dir "beads")]
          (is (true? (:ok? r)) (str "search failed: " (:err r)))
          (is (= 1 (get-in r [:data :total_hits])))
          (is (str/ends-with? (str (get-in r [:data :hits 0 :path]))
                              "task-plane.md"))))
      (finally
        (fs/delete-tree scan-dir)
        (fs/delete-tree brain-dir)))
    (testing "no temp directory survives the run"
      (is (not (fs/exists? scan-dir)))
      (is (not (fs/exists? brain-dir))))))

(deftest codemode-scan-and-brain-helpers-degrade-instead-of-throwing
  (let [m (cm/bindings-map)]
    (testing "a throwing session scanner becomes a value"
      (with-redefs [bscan/scan! (fn [& _] (throw (ex-info "boom" {})))]
        (let [r ((get m 'scan-sessions!) "/tmp/sessions")]
          (is (false? (:ok? r)))
          (is (= :exception (:error r))))))
    (testing "a throwing brain searcher becomes a value"
      (with-redefs [bbrain/search! (fn [& _] (throw (ex-info "boom" {})))]
        (let [r ((get m 'search-brain!) "needle")]
          (is (false? (:ok? r)))
          (is (= :exception (:error r))))))))

;; ---------------------------------------------------------------------------
;; 9. Doctor: the two kernel probes are opt-in and counted
;; ---------------------------------------------------------------------------

(deftest live-blood-doctor-probes-the-scan-and-brain-kernels-on-request
  (live (binaries-available?)
    (with-temp-workspace
      (fn [dir]
        (bankai/init! {:cwd dir})
        (let [base (doctor/doctor! {:bankai {:cwd dir} :unison {}})
              scan-only (doctor/doctor! {:bankai {:cwd dir} :unison {}
                                         :include-scan? true})
              both (doctor/doctor! {:bankai {:cwd dir} :unison {}
                                    :include-scan? true :include-brain? true})
              labels (mapv :label (:checks both))
              extra (vec (drop 3 (:checks both)))]
          (testing "the extra probes stay opt-in"
            (is (= 3 (:total base)))
            (is (= ["blood-session-scan version"]
                   (mapv :label (drop 3 (:checks scan-only)))))
            (is (= 5 (:total both)))
            (is (= ["blood-session-scan version" "blood-brain-search version"]
                   (vec (drop 3 labels)))))
          (testing "the appended rows carry a status, a detail and a latency"
            (doseq [row extra]
              (is (contains? #{:ok :missing :fail} (:status row)))
              (is (string? (:detail row)))
              (when (= :ok (:status row))
                (is (number? (:latency-ms row))))))
          (testing "an installed kernel answers :ok, an absent one is :missing"
            (doseq [[label present?] [["blood-session-scan version" (bscan/available?)]
                                      ["blood-brain-search version" (bbrain/available?)]]]
              (let [row (first (filter #(= label (:label %)) extra))]
                (is (= (if present? :ok :missing) (:status row))
                    (str label " -> " (pr-str (:detail row)))))))
          (testing "the three default rows still answer"
            (is (every? :ok? (take 3 (:checks both)))))
          (testing "the rendered report counts all five rows"
            (let [text (doctor/format-report both)]
              (is (str/includes? text "total 5"))
              (is (str/includes? text "blood-session-scan version"))
              (is (str/includes? text "blood-brain-search version"))
              (when (every? :ok? (:checks both))
                (is (str/includes? text "OK"))
                (is (not (str/includes? text "DEGRADED")))))))))))
