(ns bb-agent.repl
  "REPL-driven development engine and mechanical gates for Theseus (ADR 0122).
   Zero new dependencies:
   - `edamame.core` (built into Babashka) validates Clojure syntax/paren balance
     before any `.clj`/`.cljc`/`.cljs`/`.bb` write hits disk.
   - `bb-agent.repl-session` manages persistent per-workspace `bb nrepl-server`
     processes and sticky `clone` nREPL sessions over `bencode.core`, falling
     back to sanitized `bb -e` when no nREPL server can be reached.
   - `bb-agent.repl-ops` provides millisecond `:reload`, `test-var`, live
     introspection (`doc`/`source`/`dir`/`apropos`/`meta`/`last-error`), and a
     bounded `tap>` ring buffer."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.aci :as aci]
            [bb-agent.clj-delims :as clj-delims]
            [bb-agent.config :as config]
            [bb-agent.repl-ops :as repl-ops]
            [bb-agent.repl-retest :as repl-retest]
            [bb-agent.repl-session :as repl-session]
            [bb-agent.repl-trace :as repl-trace]
            [bb-agent.speculative :as speculative]
            [bb-agent.tool.common :as common]
            [bb-agent.tool.process :as process]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [edamame.core :as edamame]))

(def ^:private clojure-exts #{".clj" ".cljc" ".cljs" ".bb"})
(def ^:private gated-tools #{"write_file" "edit_file" "clj_edit"})
(def ^:private default-timeout-ms 10000)
(def ^:private max-timeout-ms 30000)
(def ^:private max-output-chars 16000)
(def ^:private max-batch-items 12)

(defn clojure-file?
  "True when `path` targets a Clojure/Babashka source file."
  [path]
  (let [s (str/lower-case (str (or path "")))]
    (boolean (some #(str/ends-with? s %) clojure-exts))))

(defn- normalize-path-lc [path]
  (str/lower-case (str/replace (str (or path "")) "\\" "/")))

(def ^:private test-path-re
  "Clojure/Babashka source paths that live under a `test/` directory segment."
  #"(?:^|/)test/.*\.(?:clj|cljc|cljs|bb)$")

(defn test-clojure-file?
  "True when `path` is a Clojure/Babashka source file under a `test/` directory
   (matching `(^|/)test/.*\\.clj[cxs]?$`).

   Test files are exempt from `:repl-gate`: a `repl_eval` in a production
   namespace tells you nothing about a test file being authored, so gating them
   only burns round-trips."
  [path]
  (let [s (str (or path ""))]
    (boolean (and (clojure-file? s)
                  (re-find test-path-re (normalize-path-lc s))))))

(def ^:private scratch-or-probe-path-re
  "Clojure/Babashka scratch/probe paths exempt from `:repl-gate`:
   - `/tmp/...` and `/private/tmp/...`
   - `state/tmp/...` (any segment)
   - `scratch/...` (any segment)
   - `scripts/probe*.{clj,cljc,cljs,bb}` (any segment)"
  #"(?:^/tmp/|^/private/tmp/|(?:^|/)state/tmp/|(?:^|/)scratch/|(?:^|/)scripts/probe[^/]*\.(?:clj|cljc|cljs|bb)$)")

(defn scratch-or-probe-clojure-file?
  "True when `path` is a Clojure/Babashka scratch or probe file exempt from
   `:repl-gate`: `/tmp/...`, `/private/tmp/...`, `state/tmp/...`, `scratch/...`,
   or `scripts/probe*.{clj,cljc,cljs,bb}`."
  [path]
  (let [s (str (or path ""))]
    (boolean (and (clojure-file? s)
                  (re-find scratch-or-probe-path-re (normalize-path-lc s))))))

(defn- repl-gate-exempt-file? [path]
  (or (test-clojure-file? path)
      (scratch-or-probe-clojure-file? path)))


(defn parse-check-clojure
  "Parse all Clojure forms in `source` using Babashka's built-in Edamame reader.
   Returns {:ok? true :forms n} or {:ok? false :error msg}."
  [source]
  (try
    (let [forms (edamame/parse-string-all
                 (str (or source ""))
                 {:all true
                  :auto-resolve {:current 'user}
                  :readers (fn [_] identity)})]
      {:ok? true :forms (count forms)})
    (catch Exception e
      (clj-delims/enrich-parse-error source e))))

(defn- bound-str [s]
  (:text (aci/bounded-with-offload! s max-output-chars
                                    {:tag "repl_eval"
                                     :label "...[truncated]"
                                     :strict-cap? true})))

(defn discover-nrepl-port
  "Read `.nrepl-port` in `dir` (if present and valid integer in 1..65535)."
  [dir] (repl-session/discover-nrepl-port dir))

(def ^:private bb-val-marker "__THESEUS_REPL_VAL__:")

(defn- read-code-forms [code]
  (try (edamame/parse-string-all (str code) {:all true :auto-resolve {:current 'user} :readers (fn [_] identity)})
       (catch Exception _e nil)))

(def ^:private hoistable-heads
  "Forms that establish a var or alias. Hoisted to top level before eval."
  '#{require use import refer-clojure})

(defn- hoist-requires
  "Return require/use/import forms found at ANY depth in `code` as text to
   emit BEFORE it, or nil when there are none."
  [code]
  (when-let [forms (read-code-forms code)]
    (let [found (atom [])]
      (letfn [(walk* [f]
                (cond
                  (not (coll? f)) nil
                  (and (seq? f) (= 'quote (first f))) nil
                  (and (seq? f) (symbol? (first f))
                       (contains? hoistable-heads (first f)))
                  (swap! found conj f)
                  :else (do (doseq [x (if (map? f) (mapcat identity f) f)]
                              (walk* x))
                            nil)))]
        (doseq [f forms] (walk* f))
        (let [uniq (distinct (map pr-str @found))]
          (when (seq uniq)
            (str/join "\n" (map #(str "(try " % " (catch Exception _e :ignored))") uniq))))))))

(defn- bb-wrapper [code ns-name]
  (let [ns-prefix (if (and (string? ns-name) (not (str/blank? ns-name)))
                    (str "(try (require '" ns-name ") (in-ns '" ns-name ") (catch Exception _e :ignored))")
                    "")
        forms (read-code-forms code)]
    (if (nil? forms)
      (str "(let [res (do " ns-prefix " " code ")] "
           "(println) (print " (pr-str bb-val-marker) ") (pr res))")
      (let [body (if (seq forms) forms [nil])
            last-form (peek body)
            prefix-forms (pop body)]
        (str/join "\n"
                  (remove str/blank?
                          (concat [ns-prefix]
                                  (map pr-str prefix-forms)
                                  ["(println)"
                                   (str "(print " (pr-str bb-val-marker) ")")
                                   (str "(pr " (pr-str last-form) ")")])))))))

(defn- bb-eval [code ns-name cwd timeout-ms]
  (let [started (System/nanoTime)
        dir (if (and (string? cwd) (fs/directory? cwd)) cwd (str (config/home)))
        wrapper (bb-wrapper code ns-name)]
    (try
      (let [proc (p/process ["bb" "-e" wrapper]
                            {:dir dir
                             :in ""
                             :out :string
                             :err :string
                             :continue true
                             :env (process/sanitized-shell-env (System/getenv))})
            res (deref proc timeout-ms ::timeout)
            ms (long (/ (- (System/nanoTime) started) 1000000))]
        (if (= ::timeout res)
          (do (p/destroy-tree proc)
              {:ok? false :mode :bb :ms ms :error (str "REPL eval timed out after " timeout-ms "ms")})
          (if (zero? (:exit res))
            (let [raw-out (str (:out res))
                  idx (str/last-index-of raw-out bb-val-marker)
                  stdout (if idx (str/trimr (subs raw-out 0 idx)) raw-out)
                  val-str (if idx (subs raw-out (+ idx (count bb-val-marker))) "nil")]
              {:ok? true :mode :bb :ms ms
               :ns (or ns-name "user")
               :value (bound-str (str/trim val-str))
               :stdout (bound-str stdout)
               :stderr (bound-str (:err res))})
            {:ok? false :mode :bb :ms ms
             :error (bound-str (or (not-empty (str/trim (str (:err res))))
                                   (not-empty (str/trim (str (:out res))))
                                   (str "bb exited with status " (:exit res))))
             :stdout (bound-str (:out res))
             :stderr (bound-str (:err res))})))
      (catch Exception e
        {:ok? false :mode :bb
         :error (or (ex-message e) (.getName (class e)))}))))

(defn eval-code!
  "Evaluate Clojure `code` in a persistent nREPL session (auto-discovering
   `.nrepl-port` or managing a per-workspace `bb nrepl-server` when `:auto-start?`
   is true or `:session-id` is provided), falling back cleanly to sanitized `bb -e`."
  [{:keys [code ns cwd timeout-ms nrepl-port session-id auto-start?] :as opts}]
  (let [auto? (if (contains? opts :auto-start?) (boolean auto-start?) (some? session-id))]
    (if (str/blank? (str (or code "")))
      {:ok? false :error "repl_eval requires non-blank :code"}
      (let [check (parse-check-clojure code)]
        (if-not (:ok? check)
          {:ok? false :error (str "Clojure syntax error: " (:error check))}
          (let [hoisted (hoist-requires code)
                code* (if hoisted (str hoisted "\n" code) code)
                t-ms (min max-timeout-ms (max 500 (long (or timeout-ms default-timeout-ms))))
                nrepl-res (repl-session/eval-in-session!
                           {:code code*
                            :ns ns
                            :cwd cwd
                            :session-id session-id
                            :timeout-ms t-ms
                            :nrepl-port nrepl-port
                            :auto-start? auto?})]
            (if (:connect-error? nrepl-res)
              (bb-eval code* ns cwd t-ms)
              nrepl-res)))))))

(defn- arg [m k]
  (get m k (get m (name k))))

(defn- opt-arg
  "Return the first present value among `ks` (checking keyword and string forms), or `default`."
  [m ks default]
  (loop [rem ks]
    (if-let [k (first rem)]
      (cond
        (contains? m k) (get m k)
        (contains? m (name k)) (get m (name k))
        :else (recur (next rem)))
      default)))

(defn- batch-file-path [item]
  (if (map? item)
    (or (arg item :path)
        (arg item :file)
        (arg item :file_path)
        (arg item :filepath))
    item))

(defn repl-gate-blocked?
  "True when `:repl/enforce` is enabled, `tool-name` is a mutating file tool
   targeting a production Clojure source file (excluding read-only `clj_edit`
   `list_forms`/`read_form`, files under `test/`, see `test-clojure-file?`,
   and scratch/probe files, see `scratch-or-probe-clojure-file?`),
   and no successful `repl_eval` has run yet in this turn."
  ([cfg tool-name path] (repl-gate-blocked? cfg tool-name path nil))
  ([cfg tool-name path args]
   (let [read-only-clj? (and (= "clj_edit" tool-name)
                             (let [op (some-> (or (:op args) (get args "op") "list_forms") name str/lower-case)]
                               (contains? #{"list_forms" "list-forms" "read_form" "read-form"} op)))
         ;; A batched edit_file/write_file {:files [...]} carries no top-level :path; the gate
         ;; must check every item's path (including :file_path/:filepath aliases) so batching
         ;; cannot bypass :repl-gate.
         files (arg args :files)
         paths (if (and (contains? #{"edit_file" "write_file"} tool-name) (sequential? files))
                 (into [path] (map batch-file-path files))
                 [path])]
     (boolean
      (and (:repl/enforce cfg)
           (contains? gated-tools tool-name)
           (not read-only-clj?)
           (some (fn [p] (and (clojure-file? p) (not (repl-gate-exempt-file? p)))) paths)
           (let [evals (:repl/evals cfg)]
             (or (nil? evals) (zero? (long @evals)))))))))

(defn- run-id? [id]
  (and (string? id) (re-matches #"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}" id)))

(defn- test-request [args scope transport]
  (let [keys* [:ns :var :vars :file :reload?]
        selectors (into {} (keep (fn [k] (when-some [v (arg args k)] [k v]))) keys*)
        fallbacks (into {} (keep (fn [k] (when-some [v (arg args k)] [k v]))) [:code :symbol])
        id (arg args :run-id)
        run! #(repl-ops/run-test! (merge % transport))]
    (if (nil? id)
      (run! (cond-> (merge fallbacks selectors)
              (contains? selectors :reload?) (update :reload? boolean)))
      (let [error #(hash-map :ok? false :action :test :error %)]
        (cond
          (seq selectors)
          (error "test :run-id cannot be combined with :ns, :var, :vars, :file, or :reload?")

          (not (run-id? id))
          (error "test :run-id must be a journal run ID")

          :else
          (if-let [selection (repl-ops/find-test-selection scope id)]
            (run! selection)
            (error "Test run not found in this workspace and session's retained history")))))))

(defn- compare-test-request [args scope]
  (let [before-id (arg args :before-id)
        after-id (arg args :after-id)
        tags {:action :compare-tests :test/before-id before-id :test/after-id after-id}
        error #(assoc tags :ok? false :error %)]
    (if-not (and (run-id? before-id) (run-id? after-id) (not= before-id after-id))
      {:ok? false :action :compare-tests :error "compare-tests needs two distinct journal run IDs: :before-id and :after-id"}
      (let [runs (repl-ops/find-test-runs scope #{before-id after-id})
            before (get runs before-id)
            after (get runs after-id)
            selection (:test/selection before)
            comparable? #(and (:test/selection-complete? %) (:test/failures-complete? %))]
        (cond
          (not (and before after))
          (error "Both test runs must be in this workspace and session's retained history")

          (not (and (sequential? (:vars selection)) (seq (:vars selection)) (= selection (:test/selection after))))
          (error "Compare identical explicit :vars selections (including order and reload mode); replay the first run by ID")

          (not (and (comparable? before) (comparable? after)))
          (error "Both runs need complete selection and failure attribution; older, skipped, or clipped runs cannot be compared")

          :else
          (let [failed-before (set (:test/failing-vars before))
                failed-after (set (:test/failing-vars after))
                transitions (group-by (fn [v] [(contains? failed-before v) (contains? failed-after v)])
                                      (:vars selection))]
            (assoc tags :ok? true
                   :test/before-summary (:test/summary before)
                   :test/after-summary (:test/summary after)
                   :test/compared (count (:vars selection))
                   :test/newly-failing (get transitions [false true] [])
                   :test/recovered (get transitions [true false] [])
                   :test/still-failing (get transitions [true true] [])
                   :test/still-passing (get transitions [false false] []))))))))

(defn- inspect-tests!
  "Discover live test vars and offer an exact, no-reload test selection."
  [{:keys [target file query limit cwd] :as opts}]
  (let [ns-s (if file (repl-ops/resolve-test-ns-from-file file cwd) (when (string? target) (str/trim target)))
        err #(hash-map :ok? false :action :inspect :inspect/kind :tests :error %)]
    (cond
      (or (and target file) (not (repl-ops/valid-sym-str? ns-s)) (str/includes? ns-s "/"))
      (err "inspect tests requires a namespace in :target or one Clojure :file, not both")

      (not (and (or (nil? query) (string? query))
                (or (nil? limit) (and (integer? limit) (<= 1 limit 32)))))
      (err "inspect tests accepts a string :query and :limit from 1 to 32")

      :else
      (let [code (str "(do (require 'clojure.string) "
                      "(let [n '" ns-s "] "
                      "(when-not (find-ns n) (require n)) "
                      "(let [tests (sort (keep (fn [[s v]] (when (:test (meta v)) (str n \"/\" s))) (ns-interns n))) "
                      "      matches (filter #(clojure.string/includes? (clojure.string/lower-case %) "
                      (pr-str (str/lower-case (or query ""))) ") tests) "
                      "      shown (->> matches (take " (or limit 20) ") "
                      "                 (reductions (fn [[used _] s] [(+ used (count (pr-str s)) 1) s]) [0 nil]) "
                      "                 rest (take-while #(<= (first %) 3500)) (mapv second))] "
                      "  (pr-str {:test/count (count tests) :test/matches (count matches) :test/vars shown}))))")
            res (repl-session/eval-in-session! (assoc opts :code code))
            inventory (when (:ok? res)
                        (try (edn/read-string (edn/read-string (:value res)))
                             (catch Exception e {:decode-error (ex-message e)})))
            tags {:action :inspect :inspect/kind :tests :test/ns ns-s}]
        (cond
          (not (:ok? res)) (merge res tags)
          (not (vector? (:test/vars inventory)))
          (merge (err "No readable test inventory returned by nREPL") tags
                 (select-keys inventory [:decode-error]))
          :else (let [names (:test/vars inventory)
                      truncated? (< (count names) (:test/matches inventory))
                      selection (when (and (seq names) (not truncated?))
                                  (repl-ops/selected-test-vars names nil ns-s))]
                  (cond-> (merge (dissoc res :value) tags inventory {:test/truncated? truncated?})
                    (:qualified selection)
                    (assoc :test/run {:action "test" :vars names :reload? false}))))))))

(defn- inspect-ns-deps!
  "Live runtime namespace dependency & reverse-dependent introspection (ADR 0191).
   Returns exact lexical `:ns/aliases`, non-core `:ns/refers`, and currently loaded
   `:ns/dependents` in the active nREPL session. Accepts `:target` ns or `:file`."
  [{:keys [target file cwd] :as opts}]
  (let [file-path (when (and (string? file) (not (str/blank? file)))
                    (if (or (str/starts-with? file "/") (str/starts-with? file "~"))
                      file
                      (str (fs/path (or cwd ".") file))))
        ns-s (if file (repl-ops/extract-file-ns file-path) (when (string? target) (str/trim target)))
        err #(hash-map :ok? false :action :inspect :inspect/kind :ns-deps :error %)]
    (if (or (and target file) (not (repl-ops/valid-sym-str? ns-s)) (str/includes? ns-s "/"))
      (err "inspect ns-deps requires a namespace in :target or one Clojure :file, not both")
      (let [code (str "(let [n '" ns-s " "
                      "      already? (boolean (find-ns n))] "
                      "  (when-not already? (require n)) "
                      "  (let [tns (find-ns n) "
                      "        aliases (into (sorted-map) (map (fn [[k v]] [(name k) (str (ns-name v))]) (ns-aliases tns))) "
                      "        refers (->> (ns-refers tns) "
                      "                    (keep (fn [[sym v]] "
                      "                            (let [src (some-> v meta :ns ns-name str)] "
                      "                              (when (and src (not= src \"clojure.core\")) [src (name sym)])))) "
                      "                    (reduce (fn [acc [src s]] (update acc src (fnil conj []) s)) (sorted-map)) "
                      "                    (into (sorted-map) (map (fn [[k vs]] [k (vec (sort vs))]))) "
                      "                    (take 64) (into (sorted-map))) "
                      "        deps (->> (all-ns) "
                      "                  (keep (fn [other] "
                      "                          (when (not= (ns-name other) n) "
                      "                            (let [via-alias (some #(= n (ns-name %)) (vals (ns-aliases other))) "
                      "                                  via-refer (some #(= tns (:ns (meta %))) (vals (ns-refers other)))] "
                      "                              (when (or via-alias via-refer) (str (ns-name other))))))) "
                      "                  sort vec)] "
                      "    (pr-str {:ns/name (str n) :ns/loaded-before? already? "
                      "             :ns/aliases aliases :ns/refers refers "
                      "             :ns/dependents (vec (take 64 deps)) "
                      "             :ns/dependent-count (count deps) "
                      "             :ns/truncated? (> (count deps) 64) "
                      "             :ns/dependents-scope :loaded-nrepl})))")
            res (repl-session/eval-in-session! (assoc opts :code code))
            parsed (when (:ok? res)
                     (try (edn/read-string (edn/read-string (:value res)))
                          (catch Exception e {:decode-error (ex-message e)})))
            tags {:action :inspect :inspect/kind :ns-deps :inspect/target ns-s}]
        (cond
          (not (:ok? res)) (merge res tags)
          (not (map? (:ns/aliases parsed)))
          (merge (err "No readable ns-deps map returned by nREPL") tags
                 (select-keys parsed [:decode-error]))
          :else (merge (dissoc res :value) tags parsed))))))

(defn- reload-with-dependents!
  "Reload `ns` (or `:file`) and all transitive loaded reverse dependents in
   topological BFS order (ADR 0195), preserving `defonce` state and stopping on
   the first failing dependent."
  [{:keys [ns file cwd] :as opts}]
  (let [file-path (when (and (string? file) (not (str/blank? file)))
                    (if (or (str/starts-with? file "/") (str/starts-with? file "~"))
                      file
                      (str (fs/path (or cwd ".") file))))
        ns-s (or (some-> ns str str/trim not-empty)
                 (when file-path (repl-ops/extract-file-ns file-path)))
        err #(hash-map :ok? false :action :reload :reload-mode :reload-dependents :error %)]
    (if-not (repl-ops/valid-sym-str? ns-s)
      (err "reload requires a valid namespace symbol in :ns or a Clojure :file")
      (let [code (str "(let [root '" ns-s " "
                      "      sys? (fn [nm] (let [s (str nm)] "
                      "                      (or (= s \"user\") (clojure.string/starts-with? s \"clojure.\") "
                      "                          (clojure.string/starts-with? s \"babashka.\") (clojure.string/starts-with? s \"sci.\")))) "
                      "      direct-deps (fn [target] "
                      "                    (let [tns (find-ns target)] "
                      "                      (->> (all-ns) "
                      "                           (keep (fn [other] "
                      "                                   (let [onm (ns-name other)] "
                      "                                     (when (and (not= onm target) (not (sys? onm)) "
                      "                                                (or (some #(= target (ns-name %)) (vals (ns-aliases other))) "
                      "                                                    (some #(= tns (:ns (meta %))) (vals (ns-refers other))))) "
                      "                                       onm)))) "
                      "                           sort vec))) "
                      "      order (loop [q [root] seen #{root} acc []] "
                      "              (if (or (empty? q) (>= (count acc) 32)) "
                      "                acc "
                      "                (let [cur (first q) "
                      "                      nxt (remove seen (direct-deps cur))] "
                      "                  (recur (into (subvec q 1) nxt) (into seen nxt) (into acc (take (- 32 (count acc)) nxt))))))] "
                      "  (require root :reload) "
                      "  (loop [rem order done []] "
                      "    (if-let [d (first rem)] "
                      "      (let [fail (try (require d :reload) nil (catch Exception e (or (ex-message e) (str e))))] "
                      "        (if fail "
                      "          (pr-str {:reloaded-ns (str root) :reloaded-dependents done :dependent-count (count done) "
                      "                   :failed-dependent {:ns (str d) :error fail}}) "
                      "          (recur (next rem) (conj done (str d))))) "
                      "      (pr-str {:reloaded-ns (str root) :reloaded-dependents done :dependent-count (count done) "
                      "               :failed-dependent nil}))))")
            res (repl-session/eval-in-session! (assoc opts :code code))
            parsed (when (:ok? res)
                     (try (edn/read-string (edn/read-string (:value res)))
                          (catch Exception e {:decode-error (ex-message e)})))
            tags {:action :reload :reloaded-ns ns-s :reload-mode :reload-dependents}]
        (cond
          (not (:ok? res)) (merge res tags)
          (not (vector? (:reloaded-dependents parsed)))
          (merge (err "No readable reload-dependents receipt returned by nREPL") tags
                 (select-keys parsed [:decode-error]))
          (:failed-dependent parsed)
          (merge (dissoc res :value) tags parsed
                 {:ok? false :error (str "Dependent reload failed for " (get-in parsed [:failed-dependent :ns])
                                         ": " (get-in parsed [:failed-dependent :error]))})
          :else (merge (dissoc res :value) tags parsed))))))

(declare run-repl-tool!)

(defn- inherit-batch-opts
  "Carry top-level `:cwd`, `:ns`, `:timeout-ms`, `:timeout_ms`, `:nrepl-port`,
   `:auto-start?`, and `:session/id` into a batch step without overriding values
   already present on `step`."
  [base step]
  (let [cleaned (dissoc step :codes "codes" :batch "batch" :fail_fast "fail_fast" :fail-fast "fail-fast")
        with-keys (reduce (fn [acc k]
                            (let [v (arg base k)]
                              (if (and (some? v) (nil? (arg acc k)))
                                (assoc acc k v)
                                acc)))
                          cleaned
                          [:cwd :ns :timeout-ms :timeout_ms :nrepl-port :auto-start?])]
    (if (and (contains? base :session/id) (not (contains? with-keys :session/id)))
      (assoc with-keys :session/id (:session/id base))
      with-keys)))

(defn- run-repl-batch!
  "Execute a sequential batch of `:codes` (code strings) or `:batch` (action maps)
   through `run-repl-tool!`, carrying top-level context and respecting `:fail_fast`
   (default `true`)."
  [mode items args]
  (let [n (count items)
        mode-name (name mode)]
    (cond
      (zero? n)
      (common/error-result "repl_eval"
                           (str "repl_eval :" mode-name " must not be empty")
                           {:batch? true :count 0 :all-ok? false :results []})

      (> n max-batch-items)
      (common/error-result "repl_eval"
                           (str "repl_eval :" mode-name " accepts at most " max-batch-items " items (got " n ")")
                           {:batch? true :count n :all-ok? false :results []})

      :else
      (let [fail-fast? (not= false (opt-arg args [:fail_fast :fail-fast] true))
            base (dissoc args :codes "codes" :batch "batch" :fail_fast "fail_fast" :fail-fast "fail-fast"
                         :code "code" :action "action")]
        (loop [idx 0
               rem items
               results []
               first-failed-idx nil
               first-err-msg nil]
          (if-let [item (first rem)]
            (let [step-res (case mode
                             :codes (if (string? item)
                                      (run-repl-tool! (inherit-batch-opts base {:action "eval" :code item}))
                                      (common/error-result "repl_eval"
                                                           (str "repl_eval :codes item at index " idx " must be a string")
                                                           {:index idx}))
                             :batch (if (map? item)
                                      (run-repl-tool! (inherit-batch-opts base item))
                                      (common/error-result "repl_eval"
                                                           (str "repl_eval :batch item at index " idx " must be a map")
                                                           {:index idx})))
                  err? (= :error (:status step-res))
                  results* (conj results step-res)
                  failed-idx* (if (and err? (nil? first-failed-idx)) idx first-failed-idx)
                  err-msg* (if (and err? (nil? first-err-msg))
                             (or (:error/message step-res) (str "Step " idx " failed"))
                             first-err-msg)]
              (if (and err? fail-fast?)
                (common/error-result "repl_eval"
                                     (str "repl_eval :" mode-name " failed at index " failed-idx* ": " err-msg*)
                                     {:batch? true
                                      :count (count results*)
                                      :all-ok? false
                                      :failed-index failed-idx*
                                      :results results*})
                (recur (inc idx) (next rem) results* failed-idx* err-msg*)))
            (if (some? first-failed-idx)
              (common/error-result "repl_eval"
                                   (str "repl_eval :" mode-name " failed at index " first-failed-idx ": " first-err-msg)
                                   {:batch? true
                                    :count (count results)
                                    :all-ok? false
                                    :failed-index first-failed-idx
                                    :results results})
              (common/ok-result "repl_eval"
                                {:batch? true
                                 :count (count results)
                                 :all-ok? true
                                 :results results}))))))))

(defn run-repl-tool!
  "Tool handler for `repl_eval`. Supports `:action`:
   - `eval` (default): evaluate `:code` in persistent nREPL session
   - `reload`: `(require 'ns :reload)` in live session
   - `test`: run `:var`, same-namespace `:vars`, or `:ns` in live session, or replay an exact selection by `:run-id`
   - `compare-tests`: compare two retained explicit selections without executing tests
   - `inspect`: live introspection, including focused test discovery (`kind=tests`)
   - `history`: read the journal (kind test selects this session's workspace test runs)
   - `taps` / `clear-taps`: read or clear the bounded `tap>` ring buffer
   - `status` / `restart`: inspect or restart the managed nREPL server
   Also supports sequential batching via `:codes [...]` (up to 12 expressions)
   and `:batch [...]` (up to 12 action maps), with `:fail_fast` (default `true`)."
  [args]
  (let [codes (arg args :codes)
        batch (arg args :batch)]
    (cond
      (and (sequential? codes) (sequential? batch))
      (common/error-result "repl_eval"
                           "repl_eval accepts either :codes or :batch, not both"
                           {:batch? true :all-ok? false :results []})

      (sequential? codes)
      (run-repl-batch! :codes codes args)

      (sequential? batch)
      (run-repl-batch! :batch batch args)

      :else
      (let [action (some-> (or (arg args :action) "eval") name str/lower-case (str/replace "_" "-"))
            cwd (:cwd args)
            sid (or (:session/id args) "default")
            t-ms (or (arg args :timeout-ms) (arg args :timeout_ms))
            port (arg args :nrepl-port)
            scope (when (or (#{"test" "retest" "compare-tests"} action) (and (= action "history") (= "test" (arg args :kind))))
                    {:cwd (repl-session/canon-dir cwd) :session/id sid})
            res (case action
                  "eval" (let [code-s (arg args :code)
                               auto? (if (contains? args :auto-start?) (:auto-start? args) true)]
                           (when (and auto? (string? code-s) (str/includes? code-s "tap>"))
                             (try (repl-ops/ensure-taps! {:cwd cwd :session-id sid :timeout-ms (or t-ms 5000) :nrepl-port port})
                                  (catch Exception _e nil)))
                           (eval-code! {:code code-s
                                        :ns (arg args :ns)
                                        :cwd cwd
                                        :session-id sid
                                        :timeout-ms t-ms
                                        :nrepl-port port
                                        :auto-start? auto?}))
                  "reload" (let [opts {:ns (arg args :ns) :file (arg args :file) :all? (boolean (arg args :all?))
                                       :cwd cwd :session-id sid :timeout-ms (or t-ms default-timeout-ms) :nrepl-port port}]
                             (if (boolean (arg args :dependents?))
                               (reload-with-dependents! opts)
                               (repl-ops/reload-ns! opts)))
                  "test" (test-request args scope {:cwd cwd :session-id sid
                                                    :timeout-ms (or t-ms 15000) :nrepl-port port})
                  "retest" (repl-retest/retest! scope {:all? (boolean (arg args :all?)) :reload? (arg args :reload?)}
                                                {:cwd cwd :session-id sid :timeout-ms (or t-ms 15000) :nrepl-port port})
                  "compare-tests" (compare-test-request args scope)
                  "inspect" (let [kind (arg args :kind)
                                  k-norm (some-> kind str/lower-case (str/replace "_" "-"))
                                  opts {:kind kind :target (arg args :target) :ns (arg args :ns)
                                        :cwd cwd :session-id sid :timeout-ms (or t-ms default-timeout-ms) :nrepl-port port}]
                              (case k-norm
                                "tests" (inspect-tests! (assoc opts :file (arg args :file)
                                                               :query (arg args :query) :limit (arg args :limit)))
                                "ns-deps" (inspect-ns-deps! (assoc opts :file (arg args :file)))
                                "bench" (repl-retest/inspect-bench! (assoc opts :iterations (arg args :limit)))
                                "callers" (repl-retest/inspect-callers! (assoc opts :limit (arg args :limit)))
                                "spec" (repl-retest/inspect-spec! opts)
                                "deps" (repl-retest/inspect-deps! opts)
                                (repl-ops/inspect! opts)))
                  "taps" (repl-ops/read-taps! {:cwd cwd :session-id sid :limit (arg args :limit) :timeout-ms (or t-ms 5000) :nrepl-port port})
                  "clear-taps" (repl-ops/clear-taps! {:cwd cwd :session-id sid :timeout-ms (or t-ms 5000) :nrepl-port port})
                  "history" (repl-ops/read-journal
                             (cond-> {:limit (arg args :limit) :query (arg args :query)}
                               (= "test" (arg args :kind))
                               (assoc :test-scope scope)))
                  "status" (assoc (repl-session/session-status cwd sid) :ok? true :action :status)
                  "speculate" (speculative/speculate! {:setup (arg args :setup) :candidates (arg args :candidates)
                                                       :verify (arg args :verify) :timeout-ms t-ms})
                  "trace" (repl-trace/handle-trace-args! args {:cwd cwd :session-id sid :timeout-ms (or t-ms default-timeout-ms) :nrepl-port port})
                  "restart" (if-let [info (repl-session/restart-server! cwd)]
                              (assoc info :ok? true :action :restart)
                              {:ok? false :action :restart :error "Failed to restart managed nREPL server"})
                  {:ok? false :error (str "Unknown repl_eval action: " action)})
            run-id (when (:test/summary res) (str (java.util.UUID/randomUUID)))
            saved (when (or run-id (and (:ok? res) (contains? #{"eval" "reload" "inspect"} action)))
                    (repl-ops/record-journal!
                     {:cwd cwd
                      :ns (or (:ns res) (arg args :ns) (:test/ns res) (:reloaded-ns res) "user")
                      :action (keyword action)
                      :code (or (arg args :code)
                                (case action
                                  ("test" "retest") (or (some-> (:test/vars res) pr-str) (get-in res [:test/selection :var]) (:test/ns res))
                                  "inspect" (str (arg args :kind) " " (or (arg args :target) (arg args :file)))
                                  "reload" (str "reload " (or (:reloaded-ns res) (arg args :ns) (arg args :file)))
                                  nil))
                      :value (if run-id (pr-str (:test/summary res)) (:value res))
                      :ms (:ms res)
                      :test-run (when run-id
                                  (assoc (select-keys res [:test/summary :test/rerun :test/selection
                                                           :test/selection-complete? :test/failures-complete? :test/failing-vars])
                                         :scope scope :test/run-id run-id))}))
            res (cond-> res (and run-id saved) (assoc :test/run-id run-id))]
        (if (:ok? res)
          (common/ok-result "repl_eval" (dissoc res :ok?))
          (common/error-result "repl_eval" (:error res) (dissoc res :ok? :error)))))))

(def handlers {"repl_eval" run-repl-tool!})
