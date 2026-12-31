(ns bb-agent.aci
  "Semantic Tool Output Compression & Agent-Computer Interface (ACI) Ergonomics (v1.12.0).

   Inspired by SWE-agent ACI, mini-SWE-agent, and Factory Droids:
   - Strips ANSI escapes, collapses carriage-return progress spam, RLE-folds
     repeated lines, and redacts giant base64 blobs.
   - Distills test runners (clojure.test, node TAP, pytest, cargo, go, jest)
     preserving failure details verbatim while collapsing passing chatter.
   - Compresses compiler diagnostics, stack traces, unified diffs, JSON/EDN,
     and grep hits, plus provides actionable exit-code recovery hints."
  (:require [babashka.fs :as fs]
            [bb-agent.atomic-io :as aio]
            [bb-agent.blood-aci :as blood-aci]
            [bb-agent.config :as config]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def default-max-chars 6000)

;; ── Noise Cleanup Pipeline ───────────────────────────────────────────────────

(def ^:private ansi-osc-re
  #"\x1b\][^\x07\x1b]*(?:\x07|\x1b\\)")

(def ^:private ansi-csi-re
  #"\x1b\[[0-9;?]*[ -/]*[@-~]")

(def ^:private c0-control-re
  #"[\x00-\x08\x0b\x0c\x0e-\x1f\x7f]")

(defn strip-ansi-clj
  "Pure-Clojure ANSI OSC/CSI + C0/DEL stripper (fallback & parity reference)."
  [s]
  (let [raw (str (or s ""))]
    (if-not (re-find c0-control-re raw)
      raw
      (-> raw
          (str/replace ansi-osc-re "")
          (str/replace ansi-csi-re "")
          (str/replace c0-control-re "")))))

(defn strip-ansi
  "Strip ANSI OSC (hyperlinks/title/OSC-52), ANSI CSI (colors/cursor), and
   non-printable C0/DEL control bytes while preserving \\t, \\n, and \\r (ADR 0084).
   Zero-allocation fast-path when no ESC or C0/DEL byte is present (ADR 0097)."
  [s]
  (let [raw (str (or s ""))]
    (if (blood-aci/available?)
      (or (blood-aci/strip-ansi raw)
          (strip-ansi-clj raw))
      (strip-ansi-clj raw))))

(defn collapse-carriage-returns [s]
  (->> (str/split-lines (str (or s "")))
       (map (fn [line]
              (if (str/includes? line "\r")
                (last (remove str/blank? (str/split line #"\r")))
                line)))
       (remove nil?)
       (str/join "\n")))

(defn rle-repeated-lines
  "Collapse 3+ identical consecutive lines into one line + repeat count."
  [s]
  (let [lines (str/split-lines (str (or s "")))]
    (->> (partition-by identity lines)
         (mapcat (fn [grp]
                   (let [n (count grp)]
                     (if (and (>= n 3) (not (str/blank? (first grp))))
                       [(first grp) (str "... (repeated " n "x)")]
                       grp))))
         (str/join "\n"))))

(defn redact-base64 [s]
  (str/replace (str (or s ""))
               #"(data:[^;]+;base64,)?[A-Za-z0-9+/]{80,}={0,2}"
               "[base64 redacted]"))

(defn clean-noise-clj
  "Pure-Clojure noise-stripping pipeline (fallback & parity reference)."
  [s]
  (-> s
      strip-ansi-clj
      collapse-carriage-returns
      redact-base64
      rle-repeated-lines))

(defn clean-noise
  "Run full noise-stripping pipeline: ANSI -> CR collapse -> base64 -> RLE."
  [s]
  (let [raw (str (or s ""))]
    (if (blood-aci/available?)
      (or (blood-aci/clean-noise raw)
          (clean-noise-clj raw))
      (clean-noise-clj raw))))

;; ── Kind Detection & Semantic Distillers ─────────────────────────────────────

(defn detect-output-kind [s]
  (let [t (str (or s ""))]
    (cond
      (re-find #"Ran \d+ tests containing \d+ assertions" t) :clojure-test
      (re-find #"(?m)^1\.\.\d+$|# fail \d+" t) :node-tap
      (re-find #"(?m)^test result: (?:ok|FAILED)\." t) :cargo-test
      (re-find #"(?m)^=== RUN |^--- (?:PASS|FAIL):" t) :go-test
      (re-find #"(?m)===+ .* ===+$|PASSED|FAILED .*::" t) :pytest
      (re-find #"(?m)^Test Suites:\s+" t) :jest
      (re-find #"(?m)^diff --git " t) :git-diff
      (re-find #"(?m)^\s*at\s+[A-Za-z0-9_.$]+\(" t) :stack-trace
      (re-find #"(?m):\d+:\d+:\s+(?:error|warning):" t) :compiler-lint
      :else :generic)))

(defn dedupe-stack-trace
  "Collapse repeated framework frames while keeping project frames & message intact."
  [s]
  (let [lines (str/split-lines (str (or s "")))]
    (->> (partition-by #(str/trim %) lines)
         (map (fn [grp]
                (let [n (count grp)
                      head (first grp)]
                  (if (> n 1)
                    (str head " (x" n ")")
                    head))))
         (str/join "\n"))))

(defn- distill-lines
  [s keep-pred summary-label]
  (let [lines (str/split-lines (str (or s "")))
        kept (filterv keep-pred lines)
        dropped (- (count lines) (count kept))]
    (if (seq kept)
      (str (when (pos? dropped)
             (str "[" summary-label ": collapsed " dropped " passing/verbose line(s)]\n"))
           (str/join "\n" kept))
      s)))

(defn distill-test-output [s kind]
  (case kind
    :clojure-test
    (distill-lines s
                   #(boolean (re-find #"(?i)^(?:FAIL|ERROR|expected:|actual:|Ran \d+ tests|\d+ failures|Summary:|Uncaught)" (str/trim %)))
                   "clojure.test")
    :node-tap
    (distill-lines s
                   #(boolean (re-find #"^(?:not ok\b|1\.\.|# (?:tests|pass|fail)|  at )" %))
                   "node:test")
    :pytest
    (distill-lines s
                   #(boolean (re-find #"(?:FAILED|ERROR|AssertionError|\d+ (?:passed|failed)|===+)" %))
                   "pytest")
    :cargo-test
    (distill-lines s
                   #(boolean (re-find #"(?:FAILED|panicked|test result:|failures:)" %))
                   "cargo test")
    :go-test
    (distill-lines s
                   #(boolean (re-find #"^(?:--- FAIL:|FAIL\t|panic:)" %))
                   "go test")
    :jest
    (distill-lines s
                   #(boolean (re-find #"(?:FAIL |● |Test Suites:|Tests:)" %))
                   "jest")
    s))

(defn compress-git-diff
  "Summarize oversized unified diffs by file headers, hunks, and bounded content."
  [s max-chars]
  (if (<= (count s) max-chars)
    s
    (let [lines (str/split-lines s)
          important (filter #(re-find #"^(?:diff --git|---|\+\+\+|@@ )" %) lines)
          summary (str "[diff compressed from " (count lines) " lines]\n"
                       (str/join "\n" (take 80 important)))]
      (if (> (count summary) max-chars)
        (subs summary 0 max-chars)
        summary))))

(defn compress-json
  "Compress large JSON keeping top-level keys/summary within `max-chars`."
  [s max-chars]
  (if (<= (count s) max-chars)
    s
    (try
      (let [v (json/parse-string s true)]
        (cond
          (map? v)
          (let [summary (into {}
                              (map (fn [[k val]]
                                     [k (cond
                                          (vector? val) (str "<array len=" (count val) ">")
                                          (map? val) (str "<map keys=" (count val) ">")
                                          :else val)]))
                              v)
                out (json/generate-string summary)]
            (if (> (count out) max-chars) (subs out 0 max-chars) out))

          (sequential? v)
          (str "{\"array_length\":" (count v) ",\"sample\":" (json/generate-string (take 3 v)) "}")

          :else (subs s 0 (min (count s) max-chars))))
      (catch Exception _ (subs s 0 (min (count s) max-chars))))))

(defn head-tail-window [s max-chars]
  (let [text (str (or s ""))]
    (if (<= (count text) max-chars)
      text
      (let [half (max 40 (quot (- max-chars 60) 2))
            omitted (- (count text) (* 2 half))]
        (str (subs text 0 half)
             "\n... [omitted " omitted " chars] ...\n"
             (subs text (- (count text) half)))))))

(defn view-window
  "Render 1-based numbered window of `content` from `start-line` to `end-line` with scroll hint."
  [content start-line end-line]
  (let [lines (str/split-lines (str (or content "")))
        total (count lines)
        s-idx (max 1 (long (or start-line 1)))
        e-idx (min total (long (or end-line total)))
        slice (subvec (vec lines) (dec s-idx) (max (dec s-idx) e-idx))
        body (->> slice
                  (map-indexed (fn [offset line]
                                 (format "%4d | %s" (+ s-idx offset) line)))
                  (str/join "\n"))]
    (str body "\n[showing lines " s-idx ".." e-idx " of " total "]")))

;; ── Exit-Code Recovery Diagnostics ───────────────────────────────────────────

(defn diagnose-exit
  "Actionable next-step recovery hint from non-zero shell exit codes & stderr."
  [exit-code output]
  (let [txt (str/lower-case (str (or output "")))]
    (cond
      (= 127 (long (or exit-code 0)))
      "Exit 127 (command not found): verify executable is installed and in PATH."
      (= 126 (long (or exit-code 0)))
      "Exit 126 (permission denied): run chmod +x or check file permissions."
      (#{124 143} (long (or exit-code 0)))
      "Timeout/SIGTERM: scope the command or raise :timeout-ms."
      (= 137 (long (or exit-code 0)))
      "Exit 137 (SIGKILL/OOM): reduce batch size or memory footprint."
      (str/includes? txt "eaddrinuse")
      "Port already in use (EADDRINUSE): pick a free port or restart the owning daemon."
      (or (str/includes? txt "merge conflict") (str/includes? txt "not possible because you have unmerged files"))
      "Git unmerged/dirty tree: resolve conflict markers before retrying."
      :else nil)))

;; ── Unified Pipeline & CLI ───────────────────────────────────────────────────

(defn compress-tool-output
  "Compress any tool output cleanly and return {:output :kind :orig-chars :compressed-chars :ratio}."
  ([raw] (compress-tool-output raw {}))
  ([raw {:keys [kind max-chars] :or {max-chars default-max-chars}}]
   (let [orig (str (or raw ""))
         cleaned (clean-noise orig)
         k (or kind (detect-output-kind cleaned))
         distilled (case k
                     (:clojure-test :node-tap :pytest :cargo-test :go-test :jest)
                     (distill-test-output cleaned k)
                     :stack-trace (dedupe-stack-trace cleaned)
                     :git-diff (compress-git-diff cleaned max-chars)
                     cleaned)
         final (head-tail-window distilled max-chars)
         orig-n (max 1 (count orig))
         comp-n (count final)
         ratio (double (/ (- orig-n comp-n) orig-n))]
     {:output final
      :kind k
      :orig-chars (count orig)
      :compressed-chars comp-n
      :ratio ratio})))

(def max-offload-bytes
  "Hard per-file cap for state/tool-outputs/ (5 MB) so a single runaway shell
   dump can never eat hundreds of MB of SSD. Preserves head + tail."
  (* 5 1024 1024))

(defn- bound-offload-text [^String s]
  (if (<= (count s) max-offload-bytes)
    s
    (let [half (quot max-offload-bytes 2)
          omitted (- (count s) (* 2 half))]
      (str (subs s 0 half)
           "\n\n… [offload capped at 5 MB; " omitted " middle chars omitted] …\n\n"
           (subs s (- (count s) half))))))

(defn offload-output!
  "Persist raw verbose tool output under `<home>/state/tool-outputs/` (0600),
   capped at `max-offload-bytes` (5 MB head+tail) so compressed summaries never
   lose critical lines while runaway dumps stay bounded. Returns saved file path."
  [session-id tool-name raw]
  (let [sid (str/replace (str (or session-id "anon")) #"[^A-Za-z0-9_.-]" "_")
        tname (str/replace (str (or tool-name "tool")) #"[^A-Za-z0-9_.-]" "_")
        fname (str sid "-" tname "-" (System/currentTimeMillis) "-" (subs (str (random-uuid)) 0 8) ".txt")
        p (fs/path (config/home) "state" "tool-outputs" fname)]
    (aio/write-private-file! p (bound-offload-text (str (or raw ""))))
    (str p)))

(defn bounded-with-offload!
  "Bound `raw` to `max-chars` while spilling the full untruncated content to
   `<home>/state/tool-outputs/` via `offload-output!` so no bytes are ever
   silently discarded (ADR 0114). When `raw` fits within `max-chars`, returns
   {:text raw :truncated? false} with zero disk I/O."
  ([raw max-chars] (bounded-with-offload! raw max-chars {}))
  ([raw max-chars {:keys [session-id tag label strict-cap?]}]
   (let [s (str (or raw ""))
         cap (max 1 (long (or max-chars default-max-chars)))]
     (if (<= (count s) cap)
       {:text s :truncated? false}
       (let [path (try (offload-output! session-id tag s)
                       (catch Exception e
                         (binding [*out* *err*]
                           (println (str "[aci] offload failed for " tag ": " (.getMessage e))))
                         nil))
             lbl (or label "[truncated]")
             suffix (if path
                      (str "\n" lbl " — full output (" (count s) " chars) saved: " path " (inspect with read_file)")
                      (str "\n" lbl))
             keep-n (if strict-cap?
                      (max 0 (- cap (count suffix)))
                      cap)
             preview (if (pos? keep-n) (subs s 0 (min (count s) keep-n)) "")]
         (cond-> {:text (if (and strict-cap? (> (count suffix) cap))
                          (subs suffix 0 cap)
                          (str preview suffix))
                  :truncated? true
                  :orig-chars (count s)}
           path (assoc :offload-path path)))))))

(defn -main [& args]
  (let [raw (if (seq args) (slurp (first args)) (slurp *in*))
        {:keys [output]} (compress-tool-output raw {})]
    (println output)))
