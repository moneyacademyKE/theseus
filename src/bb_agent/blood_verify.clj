(ns bb-agent.blood-verify
  "Agent-facing verification verbs over the bloodunison binary.

  One concern: turn raw receipts from `bb-agent.blood-unison` into shapes an
  agent can branch on — a content hash, a parsed diagnostic list, and a snippet
  verification verdict — without ever throwing when the binary is absent.

  Two facts about the wire, both observed against the real binary:
    * `lsp-diag` exits 0 even when the file has diagnostics; the diagnostics are
      text on stdout, one per line, shaped `path:line:col: message`.
    * `verify` exits 0 even on a parse failure, printing `error: verify: ...`
      on stdout. Exit status alone is therefore not a verdict — out-text is.
  Every helper here degrades to a plain map on :binary-missing / :timeout."
  (:require [bb-agent.blood-unison :as bu]
            [clojure.string :as str]))

;; ---------------------------------------------------------------------------
;; Diagnostic parsing — pure, no binary
;; ---------------------------------------------------------------------------

(def ^:private with-file-re
  "`/abs/path.blood:LINE:COL: message` — the shape bloodunison actually emits."
  #"^(.+?):(\d+):(\d+):\s*(.*)$")

(def ^:private line-col-re
  "`LINE:COL: message` — same diagnostic with the file omitted."
  #"^(?:line\s+)?(\d+):(\d+):\s*(.*)$")

(def ^:private severity-re
  "Leading `error:` / `warning:` token that decorates some lines."
  #"(?i)^(error|warning|warn|note|info):\s*")

(defn- strip-severity [s]
  (str/replace (str s) severity-re ""))

(defn- diag-map [line col message raw]
  {:line line :col col :message (strip-severity message) :raw raw})

(defn- parse-line
  "Parse one raw line into a diagnostic map, or nil for a blank line.

  Structured lines carry :line/:col; plain prose lines keep their text with
  :line/:col nil so callers can tell `the tool complained` from `the file has
  a located problem`."
  [raw]
  (let [line (str/trim (str raw))]
    (when-not (str/blank? line)
      (if-let [[_ _file l c msg] (re-matches with-file-re line)]
        (diag-map (parse-long l) (parse-long c) msg line)
        (if-let [[_ l c msg] (re-matches line-col-re line)]
          (diag-map (parse-long l) (parse-long c) msg line)
          (diag-map nil nil line line))))))

(defn parse-diag-lines
  "Parse raw bloodunison diagnostic output into a vector of
  {:line :col :message :raw} maps. Blank lines are dropped; plain (unlocated)
  lines survive with nil :line/:col. Accepts nil, a string, or a seq of lines."
  [raw]
  (let [text (cond
               (nil? raw) ""
               (string? raw) raw
               (sequential? raw) (str/join "\n" (map str raw))
               :else (str raw))]
    (into [] (keep parse-line) (str/split-lines text))))

;; ---------------------------------------------------------------------------
;; Receipt helpers
;; ---------------------------------------------------------------------------

(defn- blank-str? [s] (str/blank? (str (or s ""))))

(defn- receipt-err
  "A human-readable reason from a failed bu receipt. Never nil, never blank."
  [r]
  (let [err (str/trim (str (or (:err r) "")))]
    (cond
      (not (blank-str? err)) err
      (= :binary-missing (:error r)) (str "bloodunison binary not available"
                                          (when-let [b (:bin r)] (str " (" b ")")))
      (= :timeout (:error r)) "bloodunison timed out"
      (some? (:error r)) (str "bloodunison failed: " (name (:error r)))
      (some? (:exit r)) (str "bloodunison exited " (:exit r))
      :else "bloodunison failed")))

(defn- out-of [r] (str/trim (str (or (:out r) ""))))

;; ---------------------------------------------------------------------------
;; Verbs
;; ---------------------------------------------------------------------------

(defn content-hash
  "Content hash of `expr` via bloodunison. Returns
  {:ok? bool :hash str-or-nil :err str} — :err is \"\" only on success."
  ([expr] (content-hash expr {}))
  ([expr opts]
   (let [r (bu/hash-expr expr opts)
         out (out-of r)]
     (cond
       (not (:ok? r)) {:ok? false :hash nil :err (receipt-err r)}
       (blank-str? out) {:ok? false :hash nil
                         :err "bloodunison returned an empty hash"}
       :else {:ok? true :hash out :err ""}))))

(defn lsp-check-file!
  "Run bloodunison's LSP diagnostics on `file` and attach the parsed result.

  Returns the raw receipt plus :diagnostics (vector of parsed maps) and
  :clean? (the tool ran and reported nothing). stderr lines are folded into
  :diagnostics only when the binary actually ran (:exit is an integer), so a
  missing binary stays distinguishable from a sick file."
  ([file] (lsp-check-file! file {}))
  ([file opts]
   (let [r (bu/lsp-diag file opts)
         text (if (integer? (:exit r))
                (str (or (:out r) "") "\n" (or (:err r) ""))
                (str (or (:out r) "")))
         diags (parse-diag-lines text)]
     (assoc r :diagnostics diags :clean? (and (true? (:ok? r)) (empty? diags))))))

(def ^:private out-error-re
  "bloodunison prints `error: verify: ...` on stdout and still exits 0."
  #"(?im)^\s*(error|parse\s+error|failed)\b")

(defn verify-snippet!
  "Verify that `name` in `source` behaves, via bloodunison `verify`.
  Returns {:ok? bool :name str :out str :err str}. A stdout error line counts
  as failure even though the binary exits 0."
  ([name source] (verify-snippet! name source {}))
  ([name source opts]
   (let [r (bu/verify name source opts)
         out (out-of r)
         name (str name)
         stdout-error? (some? (re-find out-error-re out))]
     (cond
       (and (:ok? r) (not stdout-error?))
       {:ok? true :name name :out out :err (str/trim (str (or (:err r) "")))}

       stdout-error?
       {:ok? false :name name :out out :err out}

       :else
       {:ok? false :name name :out out :err (receipt-err r)}))))
