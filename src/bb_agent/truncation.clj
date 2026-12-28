(ns bb-agent.truncation
  "Mid-sentence EOS truncation detection, stream-cutoff conversation self-healing
   with increasing exponential backoff, tail-anchored continuation with
   degenerate-retry guard, usage-gap corroboration, and pre-compaction
   context-pressure nudge band (ported from OpenCrabs truncation.rs + nudge.rs)."
  (:require [clojure.string :as str]))

(def max-self-heal-attempts 3)
(def tail-anchor-chars 120)

(def default-self-heal-backoff
  {:base-ms 1500
   :max-ms 15000})

(def ^:private clean-end-chars
  #{\. \! \? \" \' \) \] \} \` \… \: \;})

(def ^:private dangling-conjunction-re
  #"(?i)\b(?:and|or|but|because|however|therefore|which|that|where|when|while|if|so|to|for|with|from|into|of|in|on|at|the|a|an)\s*$")

(defn- unclosed-fence? [s]
  (odd? (count (re-seq #"(?m)^\s*```" s))))

(defn looks-truncated-mid-sentence
  "Heuristic structural check for a reply cut off mid-sentence or mid-fence
   despite finish_reason=stop."
  [text]
  (if (or (nil? text) (str/blank? (str text)))
    false
    (let [t (str/trimr (str text))
          last-ch (.charAt ^String t (dec (count t)))]
      (boolean
       (or (unclosed-fence? t)
           (= last-ch \:)
           (and (not (contains? clean-end-chars last-ch))
                (or (boolean (re-find dangling-conjunction-re t))
                    (Character/isLetterOrDigit ^char last-ch))))))))

(defn usage-gap?
  "True when visible output chars are far shorter than billed non-reasoning
   output tokens (< 2 chars per visible token). Subtracts reasoning tokens first
   so thinking-heavy turns never fake a gap."
  [text usage]
  (let [out-toks (long (or (:tokens/output usage) (:output_tokens usage) 0))
        reason-toks (long (or (:tokens/reasoning usage) (:reasoning_tokens usage) 0))
        visible-toks (max 0 (- out-toks reason-toks))]
    (if (zero? visible-toks)
      false
      (< (count (str/trimr (str (or text ""))))
         (* visible-toks 2)))))

(defn- tail-slice [s n]
  (let [t (str/trimr (str (or s "")))
        len (count t)]
    (if (<= len n) t (subs t (- len n)))))

(defn continuation-nudge
  "Tail-anchored continuation prompt embedding the verbatim last 120 chars
   between --- delimiters, forbidding lone markup closure. Pass `degenerate`
   when retrying after a discarded empty/markup-only continuation."
  [partial degenerate]
  (let [tail (tail-slice partial tail-anchor-chars)
        head (if degenerate
               (str "[System: Your previous continuation attempt returned only "
                    (pr-str degenerate) " — it added no content, so it was discarded. ")
               "[System: Your previous reply was cut off mid-sentence. ")]
    (str head
         "Your reply so far ends with these exact characters:\n---\n"
         tail
         "\n---\n"
         "Continue from that exact point onward: the very next characters must be NEW "
         "content that carries the answer forward. Do NOT repeat any earlier text, do "
         "NOT restart the answer, do NOT re-plan. If the tail ends inside unclosed "
         "markup (a code span, fence, bracket or quote), closing it alone does NOT "
         "count as continuing — carry the content forward and close the markup only "
         "when the content is actually done. Just keep writing.]")))

(defn degenerate-continuation?
  "True when a continuation added no real content: blank, only markup/punctuation
   (`\"`\"`, `\"```\"`, `\").\"`), or purely echoing the tail of `partial`."
  [partial cont]
  (let [c (str/trim (str (or cont "")))
        p (str/trimr (str (or partial "")))]
    (or (str/blank? c)
        (boolean (re-matches #"^[`~*_\-\[\]\(\)\{\}\"'.,;:!?\s]+$" c))
        (and (pos? (count c))
             (<= (count c) tail-anchor-chars)
             (str/ends-with? p c)))))

;; ---------- Conversation self-healing with increasing backoff ----------

(defn self-heal-backoff-ms
  "Increasing exponential backoff for conversation self-healing resume prompts:
   base * 2^(attempt-1), clamped to :max-ms. Override via [:self-heal :base-ms]
   and [:self-heal :max-ms]."
  [cfg attempt]
  (let [sh (merge default-self-heal-backoff (:self-heal cfg))
        base (max 0 (long (or (:base-ms sh) 1500)))
        cap (max base (long (or (:max-ms sh) 15000)))
        exp (min 20 (max 0 (dec (long (or attempt 1)))))]
    (long (min cap (* base (long (Math/pow 2 exp)))))))

(defn stream-cut-off?
  "True when a provider response ended prematurely: explicit stream drop
   (:stream/cut-off?), token-limit finish_reason (length / max_tokens), or
   missing finish_reason with an unclosed fence, dangling clause/colon, or
   multi-word mid-sentence cutoff (>= 40 chars without terminal punctuation).
   Short standalone replies like \"pong\" or \"ok\" with nil finish_reason
   never false-trigger."
  [response]
  (let [reason (some-> (:finish/reason response) str str/lower-case)
        content (str/trimr (str (or (:content response) "")))]
    (boolean
     (or (:stream/cut-off? response)
         (contains? #{"length" "max_tokens"} reason)
         (and (nil? reason)
              (not (str/blank? content))
              (or (unclosed-fence? content)
                  (= \: (.charAt ^String content (dec (count content))))
                  (boolean (re-find dangling-conjunction-re content))
                  (and (>= (count content) 40)
                       (looks-truncated-mid-sentence content))))))))

(defn stitch-continuation
  "Concatenate a resumed continuation onto `accumulated`, trimming up to 64
   chars of overlapping suffix/prefix when the model echoes the tail anchor."
  [accumulated next-part]
  (let [a (str (or accumulated ""))
        b (str (or next-part ""))]
    (cond
      (str/blank? a) b
      (str/blank? b) a
      :else
      (let [max-ov (min 64 (count a) (count b))
            overlap (loop [k max-ov]
                      (cond
                        (<= k 0) 0
                        (str/ends-with? a (subs b 0 k)) k
                        :else (recur (dec k))))]
        (str a (subs b overlap))))))

(defn self-heal-resume-prompt
  "Tail-anchored resume prompt for a prematurely cut-off stream or reply."
  [accumulated attempt max-attempts reason]
  (let [tail (tail-slice accumulated tail-anchor-chars)]
    (str "[System: Self-heal resume (" attempt "/" max-attempts ", reason: " (or reason "premature-stop") "). "
         "Your previous response stream was cut off prematurely. "
         "Your reply so far ends with these exact characters:\n---\n"
         tail
         "\n---\n"
         "Resume from that exact point onward with NEW content only. "
         "Do NOT repeat earlier text, do NOT restart or apologize, and finish the response cleanly.]")))

;; ---------- Pre-compaction context-pressure nudge band (55-64%) ----------

(def ^:private pressure-band-low 0.55)
(def ^:private pressure-band-high 0.65)

(defn context-pressure-nudge
  "Return a transient behavioral nudge when context usage sits in the 55-64%
   warning band just below reactive compaction; nil outside the band.
   Deliberately omits noisy percentage numbers."
  [used-chars budget-chars]
  (when (and (number? used-chars) (number? budget-chars) (pos? budget-chars))
    (let [ratio (/ (double used-chars) (double budget-chars))]
      (when (and (>= ratio pressure-band-low) (< ratio pressure-band-high))
        (str "[System: Context window is filling up and automatic compaction will soon "
             "trim older messages. Wrap up your current sub-task cleanly and persist any "
             "critical state, decisions, or file paths to disk/memory now so nothing is "
             "lost across the compaction boundary.]")))))

;; ---------- Round-budget cliff nudge (>= 65% of max-rounds) ----------

(def ^:private round-budget-cliff-ratio 0.65)
(def ^:private round-budget-cliff-min-max-rounds 6)
(def ^:private round-budget-cliff-min-reads 6)

(defn round-budget-cliff-nudge
  "Return a crisp behavioral nudge when a turn reaches >= 65% of `max-rounds`
   (when `max-rounds >= 6`):
   - Case A: 0 edits after >= 6 read/recon calls — stop recon and edit now (or report a blocker).
   - Case B: >= 1 edit with 0 test/verify runs — run a fast targeted test now so edits don't land untested.
   Returns nil otherwise."
  [{:keys [round max-rounds edits-count tests-run-count read-count]}]
  (when (and (number? round)
             (number? max-rounds)
             (>= (long max-rounds) round-budget-cliff-min-max-rounds))
    (let [mr (long max-rounds)
          r (long round)
          threshold (long (Math/ceil (* round-budget-cliff-ratio (double mr))))
          edits (long (or edits-count 0))
          tests (long (or tests-run-count 0))
          reads (long (or read-count 0))
          remaining (max 0 (- mr r))]
      (when (>= r threshold)
        (cond
          (and (zero? edits) (>= reads round-budget-cliff-min-reads))
          (str "[System: Round budget cliff — only " remaining " of " mr
               " tool rounds remain and you have 0 edits after " reads " recon/read calls. "
               "Stop recon now and make the edit immediately (or report a concrete blocker).]")

          (and (pos? edits) (zero? tests))
          (str "[System: Round budget cliff — only " remaining " of " mr
               " tool rounds remain and you have " edits " edit(s) with 0 test/verify runs. "
               "Run a fast targeted test now (avoid slow 60s full suites mid-turn) so edits don't land untested.]"))))))

;; ---------- Phantom tool-call & broken-provider detector (ADR 0117) ----------

(def ^:private phantom-xml-re
  #"(?is)<\s*(?:function_calls|antml:function_calls|tool_call)\b[^>]*>|<\s*invoke\s+name=|<[|｜]\s*(?:DSML|tool_calls?_section_begin|tool_call_begin)\s*[|｜]")

(def ^:private phantom-stop-tool-re
  #"(?i)^(?:done|stop|final|end|halt|break|finish|no[-_]?more)(?:[-_](?:done|stop|final|end|halt|break|loop|now|logging|truly|real|actually|everything|\d+))*$")

(defn phantom-xml-tool-call?
  "True when assistant text contains raw XML `<function_calls>` / `<invoke name=...>`
   or DSML `<｜DSML｜ ...>` pseudo-tool markup instead of structured tool calls."
  [content]
  (boolean (and (string? content) (re-find phantom-xml-re content))))

(defn safe-synthesis-text
  "Return trimmed `content` unless blank or raw phantom XML/DSML pseudo-tool
   markup, in which case return `fallback`."
  [content fallback]
  (let [trimmed (not-empty (str/trim (str (or content ""))))]
    (if (or (nil? trimmed) (phantom-xml-tool-call? trimmed))
      fallback
      trimmed)))

(defn phantom-stop-tool?
  "True when `tool-name` is a hallucinated turn-termination tool (e.g. `done`,
   `stop`, `STOP-LOOP-FINAL`, `halt-logging`) not present in `known-names`."
  [tool-name known-names]
  (let [n (str/trim (str (or tool-name "")))]
    (and (seq n)
         (not (contains? (set known-names) n))
         (boolean (re-matches phantom-stop-tool-re n)))))

(defn phantom-tool-signal
  "Return {:kind :phantom-stop-tool|:phantom-xml :detail ...} when a provider
   emits hallucinated stop tools or XML pseudo-tool blocks, else nil."
  [content tool-requests known-names]
  (if-let [bad-stop (first (filter #(phantom-stop-tool? (:tool/name %) known-names)
                                   tool-requests))]
    {:kind :phantom-stop-tool :tool (:tool/name bad-stop)}
    (when (and (empty? tool-requests) (phantom-xml-tool-call? content))
      {:kind :phantom-xml})))
