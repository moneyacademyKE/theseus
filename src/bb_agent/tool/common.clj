(ns bb-agent.tool.common
  "Shared tool-handler plumbing: result shapes, argument bounds, and the
   argument heal that runs at the ONE seam every tool request passes through.

   THE HEAL (2026-11-03, from Akas333/TYSA). A model emits tool arguments as
   JSON text, and a weak model sometimes encodes a value as a string where the
   schema declares a boolean or an integer. In Clojure every non-nil string is
   truthy, so such an argument does not fail — it silently INVERTS the flag it
   carries. Measured live before this existed:

     write_file {:append? \"false\"}  ->  :append? true, the file appended
     write_file {:append? \"\"}       ->  :append? true, the file appended
     write_file {:append? \"0\"}      ->  :append? true, the file appended

   i.e. a model that asked to overwrite `brain/…` got its old bytes preserved
   plus new ones appended — on the one seam that writes knowledge pages, the
   same seam whose `append? true` clobbered two of them on 2026-10-14.

   TYSA hit the identical shape and named the fix as a rule rather than a patch:
   \"Every weak-model argument wobble incident produced a heal wired ONLY to the
   tool where it landed … and the whitehead death loop (2026-10-09: quiz
   `type: \"\\\"predict\\\"\"` rejected ten times, byte-identical) happened precisely
   because the practice heal never reached the quiz tools. The owner ruling: this
   is ONE standard pattern, applied at EVERY tool — heal what is mechanically
   recognizable … let validation reject the rest honestly.\"
   https://github.com/Akas333/TYSA/blob/main/packages/engine/src/agent/tools/heal.ts

   So the types come from `bb-agent.tools/definitions` — the same registry the
   provider is advertised — and a tool added tomorrow is healed without anyone
   remembering to wire it. Two limits, both deliberate:

   * well-formed args pass through UNTOUCHED, and anything not mechanically
     recognizable is left alone rather than guessed (TYSA: \"unhealable values
     stay for validation to reject honestly\");
   * a string arg whose declared type IS a string is never touched, so `content`
     holding \"3000\" or `path` holding \"false\" survive byte-for-byte.

   Negative scope: this heals the ARGUMENTS of a request. It does not validate
   them — a healed `:append? false` still reaches the handler, and a value the
   handler cannot use is the handler's business. It also runs inside
   `normalize-request`, so a caller that invokes a handler function directly
   bypasses it, and `core.clj`'s loop-guard key is computed from pre-heal args
   (a `\"false\"` call and a `false` call key differently — cosmetic, and fixing
   it would mean healing before the turn loop reads the request)."
   (:refer-clojure :exclude [bounded-count])
  (:require [bb-agent.aci :as aci]
            [bb-agent.tools :as tools]
            [clojure.string :as str]))

(def default-shell-timeout-ms 30000)
(def max-read-bytes 1000000)
(def max-write-bytes 1000000)
(def max-search-results 50)
(def max-doc-chars 20000)
(def safe-auto-tools #{"read_file" "search" "list_files" "document_read" "git_status" "git_diff" "git_log" "web_search" "read_session_turns" "query_graph" "repo_map" "discover_tools" "plan" "run_workflow" "beads" "beads_task" "blackboard_ops" "episodic_memory"})

(defn arg-schema
  "tool name -> {arg keyword -> declared :type}, derived from the definitions the
   provider is advertised. Derived, not restated: a second hardcoded table would
   be a copy that drifts, which is the failure TYSA's heal.ts header records."
  []
  (into {}
        (map (fn [d]
               (let [f (:function d)]
                 [(:name f)
                  (into {}
                        (map (fn [[k v]] [(keyword k) (:type v)]))
                        (get-in f [:parameters :properties]))])))
        tools/definitions))

(defn- parse-literal
  "Parse a string that may be a numeric literal (integer or double); nil otherwise.
   Booleans are matched explicitly in `heal-one` so no exception-driven parsing is needed."
  [s]
  (or (parse-long s)
      (parse-double s)))

(defn- heal-one
  "The mechanically recognizable part only: a string carrying an encoded value of
   the declared type, OR a single map passed where the schema declares \"array\"
   (e.g. `edit_file {:edits {:old_text ... :new_text ...}}` → `[{...}]`).
   Everything else returns nil, meaning \"leave it\".

   A declared boolean also takes the two literals case-insensitively, which is
   still an exact match rather than a guess: `parse-literal` over FALSE yields
   the SYMBOL false, so without this branch the live probe of 2026-11-03 still
   appended (`:append?` carrying the uppercase literal -> truthy string -> ORIG
   kept plus NEW). Any
   other string is left untouched and stays truthy — the honest limit, since the
   handler then sees exactly what the model sent."
  [declared-type value]
  (cond
    (and (= "array" declared-type) (map? value))
    [value]

    (string? value)
    (let [trimmed (str/trim value)
          parsed (when (seq trimmed) (parse-literal trimmed))]
      (cond
        (and (= "boolean" declared-type) (re-matches #"(?i)true" trimmed)) true
        (and (= "boolean" declared-type) (re-matches #"(?i)false" trimmed)) false
        ;; A quoted string like "\"recall\"" parses back to a string — that is
        ;; the GLM incident's shape, and it is only a heal when the schema wants
        ;; a string, which it already has. Skip: not mechanically distinguishable
        ;; from prose, and guessing would corrupt content.
        (nil? parsed) nil
        (and (boolean? parsed) (= "boolean" declared-type)) parsed
        (and (integer? parsed) (= "integer" declared-type)) parsed
        (and (number? parsed) (= "number" declared-type)) parsed
        :else nil))

    :else nil))

(defn- declared-type
  "The schema's :type for one arg key, matched against either spelling: the
   provider's JSON parse yields keyword keys, a hand-built or replayed request
   can carry strings. Only the VALUE is ever healed — the key keeps the spelling
   it arrived with, because key normalization is a different concern and this
   seam has never had it — launch_goal reads both spellings of :spec itself,
   and that must keep working."
  [schema k]
  (get schema (if (keyword? k) k (keyword (str k)))))

(def ^:private tool-name-aliases
  {"bash" "shell"
   "run_command" "shell"
   "exec" "shell"
   "grep" "search"
   "rg" "search"
   "find_in_files" "search"
   "readFile" "read_file"
   "read" "read_file"
   "writeFile" "write_file"
   "editFile" "edit_file"
   "patch_file" "edit_file"
   "find_files" "list_files"
   "glob" "list_files"
   "listFiles" "list_files"
   "gitDiff" "git_diff"
   "diff" "git_diff"
   "gitLog" "git_log"})

(def ^:private param-aliases
  {:file_path :path
   :filepath :path
   :filePath :path
   :filename :path
   :file_name :path
   :fileName :path
   :file :path
   :files :paths
   :old_string :old_text
   :oldText :old_text
   :old :old_text
   :new_string :new_text
   :newText :new_text
   :new :new_text
   :replaceAll :replace_all
   :startLine :start_line
   :endLine :end_line
   :command :cmd
   :workdir :cwd
   :working_dir :cwd
   :timeout :timeout-ms
   :timeout_ms :timeout-ms
   :pattern :query})

(defn- levenshtein-1?
  "True when strings a and b are within edit distance 1 (insert/delete/substitute)."
  [^String a ^String b]
  (let [la (.length a) lb (.length b) diff (Math/abs (- la lb))]
    (cond
      (> diff 1) false
      (= a b) true
      (= la lb)
      (= 1 (count (filter #(not= (.charAt a %) (.charAt b %)) (range la))))
      :else
      (let [^String shorter (if (< la lb) a b)
            ^String longer (if (< la lb) b a)]
        (loop [i 0 j 0 edits 0]
          (cond
            (> edits 1) false
            (>= i (.length shorter)) true
            (= (.charAt shorter i) (.charAt longer j))
            (recur (inc i) (inc j) edits)
            :else
            (recur i (inc j) (inc edits))))))))

(defn resolve-tool-name
  "Normalize common LLM tool-name aliases (bash->shell, grep->search,
   readFile->read_file) and single-character typos against declared tool names."
  [raw-name]
  (let [s (str (or raw-name ""))
        known (set (map #(get-in % [:function :name]) tools/definitions))]
    (cond
      (contains? known s) s
      (contains? tool-name-aliases s) (get tool-name-aliases s)
      :else
      (or (some (fn [k] (when (levenshtein-1? s k) k)) known)
          s))))

(defn- alias-args [schema args]
  (reduce-kv
   (fn [m k v]
     (let [kw (if (keyword? k) k (keyword (str k)))
           canonical (get param-aliases kw)]
       (if (and canonical
                (contains? schema canonical)
                (not (contains? m canonical))
                (not (contains? m (name canonical))))
         (-> m (dissoc k) (assoc canonical v))
         m)))
   args
   args))

(def ^:private nested-arg-keys
  "Arg keys whose value is a collection of arg maps that need the same alias healing as
   the top level: edit_file's :files and :edits. alias-args walked only the outer map,
   so `(edit-many [{:path p :old a :new b}])` -> `edit_file {:files [...]}` delivered
   items still spelled :old/:new, edit-file! answered \"requires either (old_text +
   new_text)\", and the batch shape documented in workflow_helpers.clj, core.clj,
   tool/path.clj and doom_loop.clj could not execute at all."
  #{:files :edits})

(defn- alias-nested-items
  "Alias-heal every map inside a nested arg collection, recursively, with the same
   param-aliases the top level gets. Non-collection values and non-map items pass
   through untouched: this heals spellings, never structure."
  [schema args]
  (reduce
   (fn [m k]
     (let [kw (if (keyword? k) k (keyword (str k)))]
       (if-not (nested-arg-keys kw)
         m
         (update m k
                 (fn [items]
                   (if-not (sequential? items)
                     items
                     (mapv (fn [item]
                             (if (map? item)
                               (alias-nested-items schema (alias-args schema item))
                               item))
                           items)))))))
   args
   (keys args)))

(defn heal-args
  "Heal one tool's args against its declared schema: first maps common
   parameter aliases (:old_string->:old_text, :file_path->:path, :command->:cmd)
   when the canonical key is absent, then coerces string-encoded booleans and
   numbers to their declared schema types. Idempotent by construction."
  [tool-name args]
  (let [resolved (resolve-tool-name tool-name)
        schema (get (arg-schema) resolved)]
    (if (or (nil? schema) (not (map? args)))
      args
      (let [aliased (alias-nested-items schema (alias-args schema args))]
        (reduce-kv
         (fn [m k v]
           (let [healed (when-let [declared (declared-type schema k)]
                          (heal-one declared v))]
             (if (nil? healed) m (assoc m k healed))))
         aliased
         aliased)))))

(defn normalize-request [request]
  (let [resolved (resolve-tool-name (:tool/name request))]
    (-> request
        (assoc :tool/name resolved)
        (update :tool/args #(heal-args resolved %))
        (update :approval/policy #(or % :ask))
        (assoc :approval/required? true))))

(defn approval-decision [{:approval/keys [policy] :tool/keys [name]}]
  (case policy
    :auto-all :approved
    :auto-safe (if (contains? safe-auto-tools name) :approved :denied)
    :never :denied
    :ask :ask
    :denied))

(defn deny-result
  "A denied tool call. The message names the denial SOURCE and the recourse
   (B4, 2026-09-07: a floor-denied `rm` produced a reply that explained
   nothing) — the model relays this, so the human learns which rule fired
   and what would grant it, instead of a bare 🚫."
  ([request] (deny-result request :approval))
  ([request source] (deny-result request source nil))
  ([{:tool/keys [name] :as request} source policy-decision]
   (let [rule (:rule policy-decision)
         category (:category policy-decision)
         reason (:reason policy-decision)
         detail (when rule (str " Rule: " rule " (" category ")."))]
     (cond-> {:tool/name name
      :status :denied
      :executed? false
      :approval/required? (:approval/required? request)
      ;; :status :denied alone cannot carry the difference that matters to the
      ;; caller: an approval denial has a human pending, a policy denial has a
      ;; law and nobody to ask. The turn loop branches on this (see
      ;; core/awaiting-human?) — without it, both looked like "wait for a
      ;; reply" and a constitution veto ended turns that could have recovered.
      :denial/source source
      :error/message
      (case source
        :dormant (str "Tool " name " is not enabled in this deployment — it is an optional "
                      "capability, off by default. Recourse: answer without it, or ask the "
                      "owner to add " name " to :tools/enable-optional in config.edn. "
                      "Do not retry this call in this turn.")
        :approval (str "Tool " name " requires explicit approval and no approver is "
                       "present in this turn. Recourse: ask the user to approve, or "
                       "report this step as skipped — do not silently retry.")
        :no-approver (str "Tool " name " requires approval, but this session has no "
                          "approver to ask (detached lane: goal, cron, eval, or a "
                          "channel with no human attached). Do NOT wait and do NOT "
                          "retry: continue the task without this call, or finish and "
                          "report this step as skipped.")
        :taint (str "Tool " name " requires explicit approval because this turn "
                    "is tainted or flagged for exfiltration risk"
                    (when reason (str ": " reason))
                    ". Recourse: ask the user to approve before continuing.")
        :repl-gate (or reason
                       (str "REPL-driven gate: evaluate and verify your hypothesis with repl_eval before calling " name "."))
        ;; These four were falling through to the default branch, which dropped
        ;; the reason and told the model "requires explicit approval" — a
        ;; denial mislabelled as a pending human decision. Measured
        ;; 2026-12-08: the string "Plan gate" appears in ZERO session files,
        ;; so the one message that tells the model to call plan/init had never
        ;; once reached it.
        :plan-gate (or reason
                       "Plan gate: call plan(action=\"init\", ...) before further edits.")
        :skill-gate (or reason
                        (str "Skill gate: read and follow the named skill before editing " name "."))
        :tool-breaker (or reason
                          (str "Circuit breaker open for " name
                               ": it failed repeatedly this turn. Do not retry — "
                               "use a different approach or report the step as blocked."))
        :ssrf-guard (or reason
                        (str "Outbound request blocked by the SSRF guard for " name "."))
        :mode-fence (or reason (str "Active mode blocks tool " name "."))
        :shell-safety (or reason "Shell safety floor blocked catastrophic or unsynced shell command.")
        :secret-firewall (or reason (str "Secret firewall blocked outbound credential in " name "."))
        :policy-deny (or reason (str "Permission policy profile denied " name "."))
        :hook-block (or reason (str "Lifecycle hook exited 2 blocking " name "."))
        :direction-forbid (or reason (str "Repository direction rule forbids content written by " name "."))
        ;; No source means the approval decision was :denied outright — there is
        ;; no human pending. Saying "requires explicit approval" sent the model
        ;; to wait for a reply that would never arrive.
        nil (or reason
                (str "Tool " name " was denied by policy"
                     (when rule (str " (rule " rule ")"))
                     ". No approval is pending — do not retry; use an alternative "
                     "or report this step as skipped."))
        (or reason (str "Tool " name " requires explicit approval" detail)))}
       (some? rule) (assoc :denial/rule rule)
       (some? category) (assoc :denial/category category)
       (some? reason) (assoc :denial/reason reason)))))

(defn ok-result [name body]
  (merge {:tool/name name
          :status :ok
          :executed? true}
         body))

;; A present-but-empty error message is not an error message. The nREPL bencode loop
;; used to hand back :error "" (a present-but-empty `ex` field is truthy), so the
;; model received an error result with no words in it and nothing to act on
;; (msg 3150, 2026-12-31). The choke point guarantees words.
(defn- blank-message? [m]
  (not (and (string? m) (boolean (re-find #"\S" m)))))

(defn error-result [name message body]
  (merge {:tool/name name
          :status :error
          :executed? true
          :error/message (if (blank-message? message)
                           (str name " failed with no error message")
                           message)}
         body))

(defn partial-result
  "Receipt for a batch where some rows applied and some did not.

   A bare :status :error cannot distinguish 'nothing happened' from 'the disk
   moved': a caller reading only :status re-issued edits that had already
   landed and reported a clean failure over a dirty tree (msg 3207/3210,
   2026-12-31). Partial work gets its own status."
  [name message body]
  (merge {:tool/name name
          :status :partial
          :executed? true
          :error/message (if (blank-message? message)
                           (str name " partially applied with no error message")
                           message)}
         body))

(defn safe-timeout-ms [value]
  (let [n (cond
            (integer? value) value
            (number? value) (long value)
            :else default-shell-timeout-ms)]
    (-> n (max 1) (min 60000))))

(defn bounded-count [value default]
  (let [n (cond
            (integer? value) value
            (number? value) (long value)
            :else default)]
    (-> n (max 1) (min max-search-results))))

(defn compress-output
  "Semantically compress verbose tool stdout/stderr/diff payloads via `bb-agent.aci`."
  ([raw] (compress-output raw {}))
  ([raw opts] (aci/compress-tool-output raw opts)))

(defn parse-opt-long [v]
  (cond
    (nil? v) nil
    (integer? v) (long v)
    (string? v) (or (parse-long (str/trim v)) ::invalid)
    :else ::invalid))
