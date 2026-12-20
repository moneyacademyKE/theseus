(ns bb-agent.repl-ops
  "First-class live RDD operations over `bb-agent.repl-session` (ADR 0122):
   - `reload-ns!`   : millisecond `(require 'ns :reload)` in the live REPL
   - `run-test!`    : millisecond `clojure.test/test-var` or `run-tests` in-session
   - `inspect!`     : live `doc`, `source`, `dir`, `apropos`, `meta`, `last-error` (*e)
   - `read-taps!` / `clear-taps!`: bounded 64-entry `add-tap` ring buffer in-session
   - `try-reload-file-ns!`: post-edit live namespace reload feedback when a REPL is active"
  (:require [babashka.fs :as fs]
            [bb-agent.atomic-io :as aio]
            [bb-agent.config :as config]
            [bb-agent.repl-session :as rs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [edamame.core :as edamame]))

(def ^:private valid-sym-re #"^[A-Za-z_*+!\-?'<>=][A-Za-z0-9_.*+!\-?'<>=/]*$")

(defn valid-sym-str? [s]
  (and (string? s)
       (not (str/blank? s))
       (boolean (re-matches valid-sym-re (str/trim s)))))

(def ^:private install-taps-code
  "(do
     (create-ns 'theseus.repl.taps)
     (when-not (find-var 'theseus.repl.taps/buf)
       (intern 'theseus.repl.taps 'buf (atom []))
       (intern 'theseus.repl.taps 'collector
               (fn [v]
                 (let [s (pr-str v)
                       clipped (if (> (count s) 1000) (str (subs s 0 1000) \"...\") s)]
                   (swap! @(find-var 'theseus.repl.taps/buf)
                          (fn [xs]
                            (vec (take-last 64 (conj xs {:ts (str (java.time.Instant/now))
                                                         :val clipped}))))))))
       (add-tap @(find-var 'theseus.repl.taps/collector)))
     :taps-ready)")

(defn ensure-taps!
  "Ensure the bounded 64-entry `add-tap` collector is installed in the live nREPL session."
  [{:keys [cwd session-id timeout-ms nrepl-port] :or {timeout-ms 5000}}]
  (when-let [{:keys [port]} (rs/ensure-port! cwd {:nrepl-port nrepl-port :auto-start? true})]
    (if (rs/taps-installed? port session-id)
      {:ok? true :port port}
      (let [res (rs/eval-in-session! {:code install-taps-code
                                      :cwd cwd
                                      :session-id session-id
                                      :timeout-ms timeout-ms
                                      :nrepl-port port})]
        (when (:ok? res)
          (rs/mark-taps-installed! port session-id))
        res))))

(defn read-taps!
  "Read captured `tap>` entries from the live nREPL session.
   Only sleeps briefly when buffer is empty so buffered reads return in ~1ms (ADR 0123)."
  [{:keys [cwd session-id limit timeout-ms nrepl-port] :or {limit 20 timeout-ms 5000}}]
  (ensure-taps! {:cwd cwd :session-id session-id :timeout-ms timeout-ms :nrepl-port nrepl-port})
  (let [n (max 1 (min 64 (long (or limit 20))))
        code (str "(let [b @(find-var 'theseus.repl.taps/buf)]"
                  " (when (empty? @b) (Thread/sleep 10))"
                  " (pr-str (vec (take-last " n " @b))))")
        res (rs/eval-in-session! {:code code
                                  :cwd cwd
                                  :session-id session-id
                                  :timeout-ms timeout-ms
                                  :nrepl-port nrepl-port})]
    (if-not (:ok? res)
      res
      (let [parsed (try (edn/read-string (edn/read-string (:value res)))
                        (catch Exception _e []))]
        (assoc res :action :taps :taps (vec parsed) :count (count parsed))))))

(defn clear-taps!
  "Clear the live `tap>` ring buffer."
  [{:keys [cwd session-id timeout-ms nrepl-port] :or {timeout-ms 5000}}]
  (ensure-taps! {:cwd cwd :session-id session-id :timeout-ms timeout-ms :nrepl-port nrepl-port})
  (let [res (rs/eval-in-session! {:code "(do (reset! @(find-var 'theseus.repl.taps/buf) []) :cleared)"
                                  :cwd cwd
                                  :session-id session-id
                                  :timeout-ms timeout-ms
                                  :nrepl-port nrepl-port})]
    (assoc res :action :clear-taps)))

(declare extract-file-ns)

(defn- resolve-ns-from-file [file cwd]
  (when (and (string? file) (not (str/blank? file)))
    (let [p (if (or (str/starts-with? file "/") (str/starts-with? file "~"))
              file
              (str (fs/path (or cwd ".") file)))]
      (extract-file-ns p))))

(defn reload-ns!
  "Reload namespace `ns` (or auto-discovered from `:file`) in the live nREPL
   session. Supports `:all? true` for `:reload-all` (ADR 0129)."
  [{:keys [ns file all? cwd session-id timeout-ms nrepl-port] :or {timeout-ms 10000}}]
  (let [ns-s (or (some-> ns str str/trim not-empty)
                 (resolve-ns-from-file file cwd))
        flag (if all? :reload-all :reload)]
    (if-not (valid-sym-str? ns-s)
      {:ok? false :action :reload :error "reload requires a valid namespace symbol in :ns or a Clojure :file"}
      (let [code (str "(do (require '" ns-s " " (pr-str flag) ") '" ns-s ")")
            res (rs/eval-in-session! {:code code
                                      :cwd cwd
                                      :session-id session-id
                                      :timeout-ms timeout-ms
                                      :nrepl-port nrepl-port})]
        (assoc res :action :reload :reloaded-ns ns-s :reload-mode flag)))))

(defn extract-file-ns
  "Read the top-level `(ns ...)` symbol name from a Clojure source file via edamame, or nil."
  [file-path]
  (when (and file-path (fs/regular-file? file-path))
    (try
      (let [forms (edamame/parse-string-all (slurp (str file-path))
                                            {:all true
                                             :auto-resolve {:current 'user}
                                             :readers (fn [_] identity)})
            ns-form (first (filter #(and (seq? %) (= 'ns (first %))) forms))]
        (when (and ns-form (symbol? (second ns-form)))
          (str (second ns-form))))
      (catch Exception _e nil))))

(defn resolve-test-ns-from-file [file cwd]
  (when (and (string? file) (not (str/blank? file)))
    (let [p (if (or (str/starts-with? file "/") (str/starts-with? file "~"))
              file
              (str (fs/path (or cwd ".") file)))]
      (when-let [declared (extract-file-ns p)]
        (if (str/ends-with? declared "-test")
          declared
          (str declared "-test"))))))

(defn selected-test-vars [vars var ns-s]
  (cond
    (nil? vars) nil
    (some? var) {:error "Choose either :var or :vars, not both"}
    (not (and (sequential? vars) (<= 1 (bounded-count 33 vars) 32)))
    {:error ":vars requires 1–32 test names"}
    :else
    (let [names (mapv #(when (string? %) (str/trim %)) vars)
          target (or ns-s (some #(when (and % (str/includes? % "/"))
                                   (first (str/split % #"/" 2))) names))
          parts (mapv #(when % (str/split % #"/" -1)) names)]
      (cond
        (or (not (valid-sym-str? target)) (str/includes? target "/"))
        {:error ":vars needs a namespace via a qualified name, :ns, or :file"}
        (not-every? (fn [p]
                      (and (valid-sym-str? (peek p))
                           (or (= 1 (count p)) (and (= 2 (count p)) (= target (first p))))))
                    parts)
        {:error "All :vars entries must be valid test names in the same namespace"}
        :else
        (let [qualified (mapv #(str target "/" (peek %)) parts)]
          (if (= (count qualified) (count (distinct qualified)))
            {:ns target :qualified qualified}
            {:error ":vars contains duplicate test names"}))))))

(defn- report-test-form [run-form qualified]
  ;; Capture report events inside the remote session. Delegating to the original
  ;; reporter preserves assertion counts, human output, and custom reporting.
  (str "(let [seen (volatile! [])"
       "      pending (volatile! '" (pr-str (when qualified (set qualified))) ")"
       "      ended (volatile! 0)"
       "      id-budget (volatile! 6000)"
       "      diagnostics (volatile! [])"
       ;; The summary is nested EDN. Budget for escaped text as well as plain text.
       "      preview (fn [x]"
       "                (try (let [s (if (string? x) x"
       "                              (binding [*print-level* 3 *print-length* 8] (pr-str x)))"
       "                           n (min (count s) 160), p (subs s 0 n)]"
       "                       (cond (> (count (pr-str (pr-str p))) 300) (str (subs p 0 24) \"...\")"
       "                             (< n (count s)) (str p \"...\") :else p))"
       "                     (catch Exception _e \"<unprintable>\")))"
       "      diff-of (fn [a]"
       "                (try (let [inner (when (and (seq? a) (= 'not (first a))) (second a))]"
       "                       (when (and (seq? inner) (= '= (first inner)) (= 3 (count inner))"
       "                                  (or (coll? (second inner)) (coll? (nth inner 2))))"
       "                         (require 'clojure.data)"
       "                         (let [[l r _] ((resolve 'clojure.data/diff) (second inner) (nth inner 2))"
       "                               d (cond-> {} (some? l) (assoc :only-in-expected (preview l))"
       "                                            (some? r) (assoc :only-in-actual (preview r)))]"
       "                           (when (seq d) d))))"
       "                     (catch Exception _e nil)))"
       "      events (volatile! 0), clipped? (volatile! false), report clojure.test/report"
       "      result (binding [clojure.test/*test-out* *out* clojure.test/report"
       "               (fn [event]"
       "                 (when (and (some? @pending) (= :end-test-var (:type event)))"
       "                   (vswap! ended inc) (vswap! pending disj (str (symbol (:var event)))))"
       "                 (when (#{:fail :error} (:type event))"
       "                   (vswap! events inc)"
       "                   (when (< (count @diagnostics) 4)"
       "                     (let [a (:actual event), d (when (= :fail (:type event)) (diff-of a))]"
       "                       (vswap! diagnostics conj"
       "                         (cond-> {:type (:type event)"
       "                                  :var (some-> (last clojure.test/*testing-vars*) symbol str preview)"
       "                                  :context (preview (reverse clojure.test/*testing-contexts*))"
       "                                  :message (some-> (:message event) preview)"
       "                                  :expected (preview (:expected event))"
       "                                  :actual (if (instance? Throwable a)"
       "                                            (preview [(.getName (class a)) (.getMessage a)])"
       "                                            (preview a))"
       "                                  :line (:line event)}"
       "                           d (assoc :diff d)))))"
       "                   (if-let [v (last clojure.test/*testing-vars*)]"
       "                     (let [id (str (symbol v))]"
       "                       (when-not (or @clipped? (some #{id} @seen))"
       "                         (let [cost (count (pr-str (pr-str id)))]"
       "                           (if (and (< (count @seen) 32) (<= cost @id-budget))"
       "                             (do (vswap! id-budget - cost) (vswap! seen conj id))"
       "                             (vreset! clipped? true)))))"
       "                     (vreset! clipped? true)))"
       "                 (report event))] " run-form ")]"
       " (assoc result :diagnostics @diagnostics"
       "        :selection-complete? (and (some? @pending) (empty? @pending) (= @ended (:test result)))"
       "        :failure-events @events :failing-vars @seen :failures-clipped? @clipped?))"))

(defn- rerun-data [summary ns-s qualified full-var reload?]
  (when (integer? (:test summary))
    (let [bad (:failing-vars summary)
          selected (some-> (or qualified (when full-var [full-var])) set)
          failures (+ (:fail summary) (:error summary))
          complete? (and (not (:failures-clipped? summary))
                         (= (:failure-events summary) failures)
                         (or (zero? failures) (seq bad))
                         (every? #(and (str/starts-with? % (str ns-s "/"))
                                       (valid-sym-str? %)
                                       (or (nil? selected) (contains? selected %)))
                                 bad))]
      (cond-> {:test/failing-vars bad :test/failures-complete? (boolean complete?)}
        (and complete? (seq bad))
        (assoc :test/rerun (cond-> {:action "test" :reload? reload?}
                             full-var (assoc :var full-var)
                             (not full-var) (assoc :vars bad)))))))

(defn- selected-test-form [qualified]
  (str "(let [targets '" (pr-str (mapv symbol qualified))
       "      resolved (mapv resolve targets)"
       "      missing (first (keep (fn [[s v]] (when-not (:test (meta v)) s))"
       "                           (map vector targets resolved)))]"
       " (if missing {:error (str \"Selected test not found or not a clojure.test test: \" missing)}"
       "  (binding [clojure.test/*report-counters* (ref clojure.test/*initial-report-counters*)]"
       "   (clojure.test/test-vars resolved)"
       "   @clojure.test/*report-counters*)))"))

(defn run-test!
  "Run a single var (`:var`), same-namespace selection (`:vars`), or whole test namespace
   (`:ns` or auto-discovered from `:file`) inside the live nREPL session.
   Returns bounded assertion diagnostics separately from text output, and rerun arguments when attribution is complete.
   When reloading a `*-test` ns, also reloads its matching source ns first (ADR 0123)."
  [{:keys [ns var vars file cwd session-id reload? timeout-ms nrepl-port]
    :or {reload? true timeout-ms 15000}}]
  (let [selection (selected-test-vars vars var (when (some? vars)
                                                 (or (some-> ns str str/trim)
                                                     (resolve-test-ns-from-file file cwd))))
        qualified (:qualified selection)
        var-s (some-> var str str/trim)
        ns-s (or (:ns selection) (some-> ns str str/trim)
                 (when (and var-s (str/includes? var-s "/"))
                   (first (str/split var-s #"/" 2)))
                 (resolve-test-ns-from-file file cwd))
        full-var (cond
                   (and var-s (str/includes? var-s "/")) var-s
                   (and var-s ns-s) (str ns-s "/" var-s)
                   :else nil)
        src-ns (when (and reload? ns-s (str/ends-with? ns-s "-test"))
                 (subs ns-s 0 (- (count ns-s) 5)))]
    (cond
      (:error selection)
      {:ok? false :action :test :error (:error selection)}

      (and (nil? ns-s) (nil? full-var))
      {:ok? false :action :test :error "test requires :ns, :var, :vars, or :file"}

      (and ns-s (not (valid-sym-str? ns-s)))
      {:ok? false :action :test :error (str "Invalid test namespace: " ns-s)}

      (and full-var (not (valid-sym-str? full-var)))
      {:ok? false :action :test :error (str "Invalid test var: " full-var)}

      :else
      (let [src-reload (when (and src-ns (valid-sym-str? src-ns))
                         (str "(try (require '" src-ns " :reload) (catch Exception _e :no-src-ns)) "))
            req-form (str src-reload "(require 'clojure.test '" ns-s (when reload? " :reload") ")")
            run-form (cond
                       qualified (selected-test-form qualified)
                       full-var
                       (str "(let [v (resolve '" full-var ")]"
                            " (cond"
                            "  (nil? v) {:error \"test var not found: " full-var "\"}"
                            "  (not (:test (meta v))) {:error \"var has no clojure.test test: " full-var "\"}"
                            "  :else (binding [clojure.test/*report-counters* (ref clojure.test/*initial-report-counters*)]"
                            "   (clojure.test/test-var v)"
                            "   (assoc @clojure.test/*report-counters* :test 1))))")
                       :else (str "(clojure.test/run-tests '" ns-s ")"))
            code (str "(do " req-form " (pr-str " (report-test-form run-form qualified) "))")
            res (rs/eval-in-session! {:code code
                                      :cwd cwd
                                      :session-id session-id
                                      :timeout-ms timeout-ms
                                      :nrepl-port nrepl-port})]
        (if-not (:ok? res)
          (assoc res :action :test)
          (let [summary (try (edn/read-string (edn/read-string (:value res)))
                             (catch Exception _e nil))
                valid-counts? (every? #(nat-int? (get summary %)) [:test :pass :fail :error])
                passed? (and valid-counts? (zero? (:fail summary)) (zero? (:error summary)))]
            (cond-> (assoc res
                   :ok? passed?
                   :action :test
                   :test/ns ns-s
                   :test/var full-var
                   :test/summary (when valid-counts? (select-keys summary [:test :pass :fail :error]))
                   :output (:stdout res)
                   :error (cond
                            passed? nil
                            valid-counts? (str "Tests failed: fail=" (:fail summary) " error=" (:error summary))
                            (string? (:error summary)) (:error summary)
                            :else "No readable test verdict returned by nREPL"))
              qualified (assoc :test/vars qualified
                               :test/selection-complete? (and (:selection-complete? summary) (= (count qualified) (:test summary))))
              valid-counts? (assoc :test/selection (cond-> {:reload? reload?}
                                                     qualified (assoc :vars qualified)
                                                     full-var (assoc :var full-var)
                                                     (not qualified) (assoc :ns ns-s))
                                   :test/diagnostics (:diagnostics summary)
                                   :test/diagnostics-truncated? (> (+ (:fail summary) (:error summary))
                                                                   (count (:diagnostics summary))))
              valid-counts? (merge (rerun-data summary ns-s qualified full-var reload?)))))))))

(defn- auto-require-prefix
  "When `t` is namespace-qualified (`foo.bar/baz`), return a safe require
   preamble so cold-namespace `doc`/`source`/`meta`/`sample` succeed in 1 shot."
  [t]
  (when (and (string? t) (str/includes? t "/"))
    (let [qns (first (str/split t #"/" 2))]
      (when (valid-sym-str? qns)
        (str "(try (require '" qns ") (catch Exception _e nil)) ")))))

(defn- macroexpand-code
  "Validate `target` as a single Clojure form via edamame, auto-require its
   qualified head namespace if any, and build a bounded pprint macroexpand expr."
  [expand-fn target]
  (when (and (string? target) (not (str/blank? target)))
    (let [parsed (try (edamame/parse-string target {:all true
                                                    :auto-resolve {:current 'user}
                                                    :readers (fn [_] identity)})
                      (catch Exception e
                        (binding [*out* *err*]
                          (println "[repl-ops] macroexpand target parse failed:" (.getMessage e)))
                        ::parse-error))]
      (when (not= ::parse-error parsed)
        (let [head (when (and (seq? parsed) (symbol? (first parsed)))
                     (str (first parsed)))
              req-pre (or (auto-require-prefix head) "")]
          (str "(do " req-pre
               "(require 'clojure.pprint) "
               "(let [expanded (" expand-fn " '" target ") "
               "      s (with-out-str (clojure.pprint/pprint expanded))] "
               "  (if (> (count s) 2000) (str (subs s 0 2000) \"...\") (clojure.string/trimr s))))"))))))

(defn inspect!
  "Live runtime introspection in the nREPL session.
   `kind`: `doc` | `source` | `dir` | `apropos` | `find-doc` | `meta` | `ns-vars` | `sample` | `macroexpand-1` | `macroexpand` | `last-error`."
  [{:keys [kind target ns cwd session-id timeout-ms nrepl-port]
    :or {kind "doc" timeout-ms 10000}}]
  (let [k (keyword (str/replace (str/lower-case (str (or kind "doc"))) "_" "-"))
        t (some-> target str str/trim)
        req-pre (or (auto-require-prefix t) "")
        code (case k
               :doc (when (valid-sym-str? t)
                      (str "(do " req-pre "(require 'clojure.repl) (with-out-str (clojure.repl/doc " t ")))"))
               :source (when (valid-sym-str? t)
                         (str "(do " req-pre "(require 'clojure.repl) (with-out-str (clojure.repl/source " t ")))"))
               :dir (when (valid-sym-str? t)
                      (str "(do (require '" t ") (vec (sort (keys (ns-publics '" t ")))))"))
               :ns-vars (when (valid-sym-str? t)
                          (str "(do (try (require '" t ") (catch Exception _e nil))"
                               " (if-let [n (find-ns '" t ")]"
                               "  (->> (ns-interns n)"
                               "       (sort-by key)"
                               "       (take 100)"
                               "       (mapv (fn [[sym v]]"
                               "               (let [m (meta v) val (try (deref v) (catch Exception _e ::unbound))"
                               "                     k (cond (:macro m) :macro (instance? clojure.lang.IDeref val) :atom (fn? val) :fn :else :value)]"
                               "                 (cond-> {:name (name sym) :kind k :private? (boolean (:private m))}"
                               "                   (:arglists m) (assoc :arglists (str (:arglists m))))))))"
                               "  {:error \"namespace not found: " t "\"}))"))
               :sample (when (valid-sym-str? t)
                         (str "(do " req-pre
                              " (if-let [v (resolve '" t ")]"
                              "  (let [raw (deref v)"
                              "        derefed? (instance? clojure.lang.IDeref raw)"
                              "        val (if derefed? (deref raw) raw)"
                              "        s (pr-str val)"
                              "        clipped (if (> (count s) 1000) (str (subs s 0 1000) \"...\") s)]"
                              "    {:var \"" t "\" :derefed? derefed? :type (str (type val)) :value clipped})"
                              "  {:error \"var not found: " t "\"}))"))
               :apropos (when (and t (not (str/blank? t)))
                          (str "(do (require 'clojure.repl) (vec (take 50 (clojure.repl/apropos " (pr-str t) "))))"))
               :find-doc (when (and t (not (str/blank? t)))
                           (str "(let [q (clojure.string/lower-case " (pr-str t) ")] "
                                "(->> (all-ns) (mapcat (fn [n] (let [ns-s (str (ns-name n))] "
                                "(keep (fn [[sym v]] (let [m (meta v) d (str (or (:doc m) \"\")) s (str ns-s \"/\" (name sym))] "
                                "(when (or (clojure.string/includes? (clojure.string/lower-case s) q) (clojure.string/includes? (clojure.string/lower-case d) q)) "
                                "(cond-> {:symbol s :core? (clojure.string/starts-with? ns-s \"clojure.\")} (:arglists m) (assoc :arglists (str (:arglists m))) "
                                "(not (clojure.string/blank? d)) (assoc :doc (let [c (clojure.string/replace (clojure.string/trim d) #\"\\s+\" \" \")] (if (> (count c) 140) (str (subs c 0 140) \"…\") c))))))) (ns-publics n))))) "
                                "(sort-by (juxt :core? :symbol)) (take 25) (mapv #(dissoc % :core?))))"))
               :meta (when (valid-sym-str? t)
                       (str "(do " req-pre "(select-keys (meta (resolve '" t ")) [:name :ns :arglists :doc :line :file :macro :private]))"))
               :macroexpand-1 (macroexpand-code "macroexpand-1" t)
               :macroexpand (macroexpand-code "macroexpand" t)
               :last-error "(if *e (let [m (Throwable->map *e)] {:cause (:cause m) :phase (:phase m) :via (mapv (fn [v] (cond-> {:type (str (:type v)) :message (:message v)} (:data v) (assoc :data (:data v)))) (:via m)) :trace (vec (take 10 (map str (:trace m))))}) {:none true})"
               nil)]
    (if-not code
      {:ok? false :action :inspect :error (str "Invalid inspect request (kind=" (name k) ", target=" (pr-str target) ")")}
      (assoc (rs/eval-in-session! {:code code :ns ns :cwd cwd :session-id session-id :timeout-ms timeout-ms :nrepl-port nrepl-port})
             :action :inspect :inspect/kind k :inspect/target t))))

(defn try-reload-file-ns!
  "If a live nREPL server is ALREADY active for `cwd`, reload the namespace
   declared in `file-path` and return `{:repl/reloaded? bool :repl/ns ...}`.
   Never cold-starts a server on its own, keeping non-REPL edits fast."
  [file-path cwd session-id]
  (when-let [port (rs/active-port-for cwd)]
    (when-let [ns-s (extract-file-ns file-path)]
      (let [res (reload-ns! {:ns ns-s :cwd cwd :session-id session-id :nrepl-port port :timeout-ms 5000})]
        (if (:ok? res)
          {:repl/reloaded? true :repl/ns ns-s :repl/reload-ms (:ms res)}
          {:repl/reloaded? false :repl/ns ns-s :repl/reload-error (:error res)})))))

;; ── Persistent REPL Expression Journal ("Save Everything", ADR 0124) ─────────

(def ^:private max-journal-entries 200)

(defn- journal-file []
  (fs/path (config/home) "state" "repl-journal.edn"))

(defn- clip-str [s n]
  (let [s* (str (or s ""))]
    (if (> (count s*) n) (str (subs s* 0 n) "...") s*)))

(defn record-journal!
  "Append a successful REPL expression or completed test run to `<home>/state/repl-journal.edn`
   (bounded 200-entry ring) so live probes survive restarts and compactions."
  [{:keys [cwd ns action code value ms test-run]}]
  (let [entry (cond-> {:ts (str (java.time.Instant/now))
                        :cwd (str (or cwd ""))
                        :ns (str (or ns "user"))
                        :action (keyword (or action :eval))
                        :code (clip-str code 400)
                        :value (clip-str value 200)
                        :ms (long (or ms 0))}
                test-run (assoc :test-run test-run))]
    (try
      (fs/create-dirs (fs/parent (journal-file)))
      (aio/update-edn! (journal-file) []
                       (fn [xs]
                         (vec (take-last max-journal-entries
                                         (conj (if (sequential? xs) (vec xs) []) entry)))))
      entry
      (catch Exception _e nil))))

(defn- scoped-test-entry [scope {:keys [test-run] :as entry}]
  (when (= scope (:scope test-run))
    (-> entry
        (dissoc :test-run)
        (merge scope (select-keys test-run [:test/summary :test/rerun :test/run-id :test/selection
                                           :test/selection-complete? :test/failures-complete? :test/failing-vars])))))

(defn- legacy-entry [{:keys [test-run] :as entry}]
  (let [{:keys [fail error]} (:test/summary test-run)]
    (when (or (nil? test-run) (and (zero? fail) (zero? error)))
      (dissoc entry :test-run))))

(defn read-journal
  "Read recent saved REPL expressions from `<home>/state/repl-journal.edn`,
   optionally filtered by case-insensitive substring `:query`. A `:test-scope`
   selects completed, attributed test runs for one workspace and session."
  [{:keys [limit query test-scope] :or {limit 20}}]
  (let [n (max 1 (min max-journal-entries (long (or limit 20))))
        q (some-> query str str/trim str/lower-case not-empty)
        raw (let [d (aio/read-edn-safe (journal-file) [])]
              (if (sequential? d) (vec d) []))
        visible (into [] (keep (if test-scope (partial scoped-test-entry test-scope) legacy-entry)) raw)
        matched (cond->> visible
                  q (filter (fn [{:keys [ns code value]}]
                              (str/includes? (str/lower-case (str ns " " code " " value)) q))))
        entries (vec (take-last n matched))]
    {:ok? true :action :history :total (count visible) :count (count entries) :entries entries}))

(defn find-test-runs [scope ids]
  (into {} (keep (fn [{id :test/run-id :as entry}] (when (contains? ids id) [id entry])))
        (:entries (read-journal {:test-scope scope :limit max-journal-entries}))))

(defn find-test-selection [scope run-id]
  (get-in (find-test-runs scope #{run-id}) [run-id :test/selection]))
