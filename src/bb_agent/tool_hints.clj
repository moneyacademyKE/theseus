(ns bb-agent.tool-hints
  "Tool-boundary next-step recovery hints and shell timeout hints.
   Inspects only the first 2,000 chars of an error tool result, classifies
   deterministic failures (:rate-limited, :auth-expired, :permission-denied,
   :timeout, :not-found, :syntax-error, :stale-file, :unsupported-input), and
   attaches a crisp 1-line :next-step directive so the model stops burning
   turns retrying unrecoverable calls.

   Classification reads the tool's OWN diagnosis, never the code it quoted.
   A failure that appends a source snippet (edit_file's \"Closest match near
   line N:\") or a trailing tip would otherwise be read for whatever failure
   word that quoted code happens to contain. Refusals are classified by their
   subject, because \"Refused:\" alone covers everything from a protected path
   to a syntax error, and only some of those are permission failures."
  (:require [bb-agent.blood-tool-hints :as blood-hints]
            [bb-agent.recovered-failure :as recovered]
            [bb-agent.brain-hints :as brain-hints]
            [clojure.string :as str]))

(def ^:private max-inspect-chars 2000)

(defn- bounded [s]
  (let [t (str (or s ""))]
    (if (> (count t) max-inspect-chars)
      (subs t 0 max-inspect-chars)
      t)))

(def ^:private quoted-context-re
  #"(?is)closest match near line.*")

(def ^:private tip-re #"(?is)\btip:.*")

(defn- strip-quoted-context
  "Drop the source snippet and trailing tip a tool appended to its own error
   text. That context is quoted evidence, not a diagnosis: it routinely
   contains the very words the classifier looks for (\"timeout\", \"403\",
   \"permission denied\"), so leaving it in lets a snippet choose the kind."
  [s]
  (-> s
      (str/replace quoted-context-re " ")
      (str/replace tip-re " ")))

(defn- tool-statement
  "The part of the message the tool itself wrote, before any quoted source."
  [s]
  (first (str/split s #"(?i)closest match near line")))

(def ^:private rate-limit-re
  #"\b429\b|rate[- ]?limit|too many requests|quota exceeded")

(def ^:private auth-expired-re
  #"\b401\b|unauthorized|token expired|invalid[_ -]?token|not authenticated|login required")

(def ^:private syntax-refusal-re
  #"(?i)invalid\s+\S*\s*syntax|invalid\s+(?:git\s+)?ref\b|invalid\s+(?:argument|value|option|flag)\b|failed\s+\S*\s*parse|syntax error|parse error|stripped required anchor|required anchor")

(def ^:private stale-file-re
  #"(?i)modified externally|not read in full this session")

(def ^:private unsupported-input-re
  #"(?i)binary file")

(def ^:private permission-refusal-re
  #"(?i)\b403\b|permission denied|eacces|operation not permitted|protected secret|refused:\s*(?:protected secret|ssrf guard|untrusted|tainted)|protection tier")

(defn classify-tool-failure-clj
  "Classify a tool error string into one of the deterministic failure kinds,
   or nil when generic. Reads the tool's own words; quoted source context is
   stripped first so a snippet cannot choose the kind."
  [text]
  (let [raw (str/lower-case (bounded text))
        s (strip-quoted-context raw)
        head (tool-statement raw)]
    (cond
      (str/blank? s) nil

      ;; The tool said what went wrong before it quoted anything: an edit whose
      ;; old_text did not match is a miss, whatever its snippet contains.
      (re-find #"old_text not found|text not found" head)
      :not-found

      (re-find rate-limit-re s)
      :rate-limited

      (re-find auth-expired-re s)
      :auth-expired

      ;; Refusals carry a subject. Syntax, validation and edit-state refusals
      ;; are not permission failures, and must not inherit the "do not retry
      ;; the same path" advice that only fits a real access refusal.
      (re-find syntax-refusal-re s)
      :syntax-error

      (re-find stale-file-re s)
      :stale-file

      (re-find unsupported-input-re s)
      :unsupported-input

      (re-find permission-refusal-re s)
      :permission-denied

      (re-find #"timed?\s*out|timeout|deadline exceeded|etimedout" s)
      :timeout

      (re-find #"\b404\b|not found|enoent|no such file|does not exist|unknown (?:tool|job|step)" s)
      :not-found

      :else nil)))

(defn classify-tool-failure
  "Classify a tool error string into one of the deterministic failure kinds,
   or nil when generic. Prefers the native Blood engine and falls back to the
   Clojure reference when the shared library is unavailable."
  [text]
  (let [kind (blood-hints/classify-native text)]
    (if (= :bb-agent.blood-tool-hints/unavailable kind)
      (classify-tool-failure-clj text)
      kind)))

(defn next-step-hint [kind]
  (case kind
    :rate-limited
    "Next step: this endpoint is rate-limited; pause or reduce frequency instead of immediately repeating the same call."

    :auth-expired
    "Next step: the sign-in or token behind this has expired; retrying will not help — report the auth failure to the user."

    :permission-denied
    "Next step: access was explicitly refused; do not retry the same path or command — ask the user or choose an allowed target."

    :syntax-error
    "Next step: the content or argument was rejected as invalid; fix the syntax or the argument and retry — resending the same input will fail again."

    :stale-file
    "Next step: the file changed under you or was never read in full; re-read it, then apply the edit again."

    :unsupported-input
    "Next step: that input is not supported by this tool; switch to the tool that handles it instead of retrying here."

    :timeout
    "Next step: the call timed out; narrow the scope, add limits, or run long work detached instead of repeating identically."

    :not-found
    "Next step: nothing exists at that path/name/id; search or list first instead of repeating the same call."

    nil))

(defn edit-miss-hint
  "Targeted recovery advice when an edit's anchor text did not match.
   The file exists — the anchor does not — so the generic :not-found advice
   (\"nothing exists at that path\") would send the model hunting for a file
   that is sitting right there."
  []
  "Next step: the anchor text did not match the file's current contents; re-read the file (or the reported line range) and re-apply the edit against what is there now.")

(defn shell-timeout-hint
  "Targeted recovery advice when a shell command times out."
  [cmd]
  (let [c (str/lower-case (str (or cmd "")))]
    (cond
      (re-find #"\bfind\s+/" c)
      "Next step: `find /` timed out; scope the directory and add `-maxdepth` or use `mdfind` / `search` instead."

      :else
      "Next step: command timed out; narrow its scope, increase timeout-ms, or run detached (`nohup ... > /tmp/job.log 2>&1 &`).")))

(defn attach-next-step
  "Pure post-processor: when `result` has :status :error, classifies the error
   and attaches :failure/kind + :next-step (preserving all existing keys)."
  [request result]
  (if (not= :error (:status result))
    result
    (let [err-text (str (:error/message result) " " (:stderr result) " " (:error result))
          kind (classify-tool-failure err-text)
          edit-miss? (boolean (re-find #"old_text not found|text not found"
                                       (strip-quoted-context (str/lower-case err-text))))
          hint (cond
                 (and (= :timeout kind) (= "shell" (:tool/name request)))
                 (shell-timeout-hint (get-in request [:tool/args :cmd]))

                 edit-miss?
                 (edit-miss-hint)

                 kind (next-step-hint kind)
                 :else nil)
          bh (try
               (brain-hints/hints-for (str (:tool/name request) " " (bounded err-text)))
               (catch Exception e (recovered/report! :bb-agent.tool-hints/attach-next-step e)))]
      (cond-> result
        kind (assoc :failure/kind kind)
        hint (assoc :next-step hint)
        bh (assoc :brain/hints bh)))))
