(ns bb-agent.anti-slop
  "Anti-slop mechanical quality gates for autonomous agent runs (v1.10.0).

   Detects 15 per-file AI-slop patterns, 7 diff/claim verification hazards,
   computes weighted slop scores, builds targeted self-heal remediation prompts,
   and integrates with bb orchestrate, /antislop, and CLI `bb anti-slop`."
  (:require [babashka.fs :as fs]
            [bb-agent.blood-anti-slop :as blood-anti-slop]
            [clojure.string :as str]))

(def severity-weights
  {:critical 40
   :high 20
   :medium 8
   :low 2})

(def ^:private ignored-dir-names
  #{".git" "node_modules" "target" "build" ".cpcache" ".clj-kondo"})

(def ^:private code-extensions
  #{"clj" "cljc" "cljs" "bb" "js" "mjs" "ts" "tsx" "css" "sh"})

(defn- ext-of [path]
  (some-> (fs/extension path) str/lower-case))

(defn- line-allowed? [line rule]
  (when-let [[_ rules-str] (re-find #"anti-slop:allow\s+([A-Za-z0-9_,-]+)" (str line))]
    (contains? (set (str/split rules-str #",")) (name rule))))

(defn- finding [file line rule severity message]
  {:file (str file)
   :line line
   :rule rule
   :severity severity
   :message message})

;; ── 15 Pure Line & Structural Detectors ──────────────────────────────────────

(def ^:private line-rules
  [{:rule :merge-conflict :severity :critical
    :re #"(?:<<<<<<<\s|=======\s*$|>>>>>>>\s)"
    :msg "Unresolved git merge-conflict marker"}
   {:rule :hardcoded-secret :severity :critical
    :re #"(?:sk-[A-Za-z0-9_-]{16,}|ghp_[A-Za-z0-9]{20,}|AIza[0-9A-Za-z_-]{20,})"
    :msg "Possible hardcoded secret / API key literal"}
   {:rule :stub-body :severity :high
    :re #"(?:NotImplemented|;;\s*stub\b|#\s*TODO:\s*implement|\bpass\s*#\s*stub)"
    :msg "Stub / unimplemented placeholder body"}
   {:rule :ellipsis-leak :severity :high
    :re #"(?://|;;|#)\s*\.\.\.\s*(?:rest of|existing|remaining|unchanged|more)\b"
    :msg "Truncated code ellipsis leak"}
   {:rule :empty-catch :severity :high
    :re #"(?:\(catch\s+(?:Exception|Throwable)\s+_\s+nil\s*\)|catch\s*\([^)]*\)\s*\{\s*\})"
    :msg "Empty/swallowed exception catch block"}
   {:rule :todo-placeholder :severity :medium
    :re #"(?://|;;|#)\s*(?:TODO|FIXME|XXX|HACK)\b"
    :msg "Unresolved placeholder comment"}
   {:rule :debug-print :severity :medium
    :re #"(?:\bconsole\.log\s*\(|\(prn\s+|\bdbg!\s*\()"
    :msg "Leftover debug print call"}
   {:rule :hardcoded-user-path :severity :medium
    :re #"(?:\"/Users/|'/Users/)"
    :test-exempt? true
    :src-only? true
    :msg "Hardcoded machine-specific /Users/ path in src/"}])

(defn- balanced-clj-delimiters? [content]
  (let [opens {\( \) \[ \] \{ \}}
        closes (into {} (map (fn [[k v]] [v k]) opens))
        n (count content)]
    (loop [i 0 stack [] in-str? false escape? false in-comment? false regex? false]
      (if (>= i n)
        (empty? stack)
        (let [ch (.charAt ^String content i)]
          (cond
            in-comment?
            (recur (inc i) stack false false (not= ch \newline) false)

            in-str?
            (cond
              escape? (recur (inc i) stack true false false regex?)
              (= ch \\) (recur (inc i) stack true true false regex?)
              (= ch \") (recur (inc i) stack false false false false)
              :else (recur (inc i) stack true false false regex?))

            (= ch \;) (recur (inc i) stack false false true false)
            ;; Skip character literals like \( \[ \{ \"
            (and (= ch \\) (< (inc i) n))
            (recur (+ i 2) stack false false false false)

            (= ch \#)
            (if (and (< (inc i) n) (= (.charAt ^String content (inc i)) \"))
              (recur (+ i 2) stack true false false true)
              (recur (inc i) stack false false false false))

            (= ch \") (recur (inc i) stack true false false false)
            (contains? opens ch) (recur (inc i) (conj stack ch) false false false false)
            (contains? closes ch)
            (if (= (peek stack) (get closes ch))
              (recur (inc i) (pop stack) false false false false)
              false)
            :else (recur (inc i) stack false false false false)))))))

(defn- detect-dead-comment-blocks [path lines]
  (loop [idx 0 run 0 acc []]
    (if (>= idx (count lines))
      acc
      (let [line (nth lines idx)
            commented-code? (boolean (re-find #"^\s*(?:;;|//)\s*(?:\(|defn|const|let|return|if\s*\()" line))
            next-run (if commented-code? (inc run) 0)]
        (recur (inc idx)
               next-run
               (if (= next-run 4)
                 (conj acc (finding path (inc idx) :dead-comment-block :low
                                    "4+ consecutive lines of commented-out code"))
                 acc))))))

(defn- detect-duplicate-lines [path lines]
  (->> (map-indexed vector lines)
       (partition 2 1)
       (keep (fn [[[i a] [_ b]]]
               (let [ta (str/trim a)
                     tb (str/trim b)]
                 (when (and (= ta tb)
                            (>= (count ta) 6)
                            (not (re-find #"^[)}\]\s]+$" ta))
                            (not (line-allowed? a :duplicate-line)))
                   (finding path (+ i 2) :duplicate-line :low
                            "Duplicate consecutive non-trivial line")))))))

(defn- detect-overlong-fns [path lines]
  (loop [idx 0 fn-start nil fn-name nil acc []]
    (if (>= idx (count lines))
      acc
      (let [line (nth lines idx)
            starts-fn? (re-find #"^\s*\(defn-?\s+([^\s\[]+)" line)]
        (cond
          starts-fn?
          (let [acc* (if (and fn-start (> (- idx fn-start) 120))
                       (conj acc (finding path (inc fn-start) :overlong-function :medium
                                          (str "Function " fn-name " exceeds 120 lines")))
                       acc)]
            (recur (inc idx) idx (second starts-fn?) acc*))
          :else
          (recur (inc idx) fn-start fn-name acc))))))

(defn detect-file-slop-clj
  "Pure-Clojure implementation of the 15 static anti-slop detectors against `path` + `content`."
  [path content]
  (let [p (str path)
        ext (ext-of p)
        lines (str/split-lines (str (or content "")))
        src? (str/starts-with? p "src/")
        test? (or (str/includes? p "test/") (str/ends-with? p "_test.clj"))
        token-css? (str/ends-with? p "tokens.css")
        anti-slop-self? (str/ends-with? p "anti_slop.clj")
        line-hits
        (for [[idx line] (map-indexed vector lines)
              {:keys [rule severity re msg src-only? test-exempt?]} line-rules
              :when (and (not anti-slop-self?)
                         (or (not src-only?) src?)
                         (or (not test-exempt?) (not test?))
                         (re-find re line)
                         (not (line-allowed? line rule)))]
          (finding p (inc idx) rule severity msg))
        js-hits
        (when (and (#{"js" "mjs" "ts" "tsx"} ext) (not test?))
          (for [[idx line] (map-indexed vector lines)
                :when (and (re-find #"(?:\beval\s*\(|\bdocument\.write\s*\(|\.innerHTML\s*=)" line)
                           (not (line-allowed? line :unsafe-js-sink)))]
            (finding p (inc idx) :unsafe-js-sink :high "Unsafe JS sink (eval/document.write/innerHTML)")))
        css-hits
        (when (and (= "css" ext) (not token-css?))
          (concat
           (for [[idx line] (map-indexed vector lines)
                 :when (and (str/includes? line "!important")
                            (not (line-allowed? line :css-important)))]
             (finding p (inc idx) :css-important :medium "!important specificity override in CSS"))
           (for [[idx line] (map-indexed vector lines)
                 :when (and (re-find #"#[0-9a-fA-F]{3,8}\b" line)
                            (not (line-allowed? line :css-magic-hex)))]
             (finding p (inc idx) :css-magic-hex :low "Magic hex color outside tokens.css"))))
        trailing-hits
        (keep-indexed (fn [idx line]
                        (when (and (re-find #"[ \t]+$" line)
                                   (not (line-allowed? line :trailing-whitespace)))
                          (finding p (inc idx) :trailing-whitespace :low "Trailing whitespace")))
                      lines)
        loc-hit
        (when (and (not test?) (> (count lines) 500))
          [(finding p (count lines) :file-loc-ceiling :medium
                    (str "File has " (count lines) " lines (> 500 LOC ceiling)"))])
        bal-hit
        (when (and (#{"clj" "cljc" "cljs" "bb"} ext)
                   (not (balanced-clj-delimiters? content)))
          [(finding p 1 :unbalanced-delimiters :critical "Unbalanced Clojure delimiters")])]
    (->> (concat line-hits
                 js-hits
                 css-hits
                 (when-not anti-slop-self? (detect-dead-comment-blocks p lines))
                 (detect-duplicate-lines p lines)
                 (detect-overlong-fns p lines)
                 trailing-hits
                 loc-hit
                 bal-hit)
         vec)))

(defn detect-file-slop
  "Run 15 pure static anti-slop detectors against `path` + `content`.
   Uses native Blood FFI (`bb-agent.blood-anti-slop`) when available, falling
   back to pure-Clojure `detect-file-slop-clj`."
  [path content]
  (or (when (blood-anti-slop/ffi-available?)
        (blood-anti-slop/detect-file-slop path content))
      (detect-file-slop-clj path content)))

;; ── 7 Diff & Claim Verification Checks ───────────────────────────────────────

(defn score-findings
  "Weighted slop score (0 = spotless, capped at 100)."
  [findings]
  (min 100 (reduce + 0 (map #(get severity-weights (:severity %) 2) findings))))

(defn audit-diff
  "Analyze a unified diff + changed file list for test co-change, assertion
   weakening, refactor bloat, suppressions, and staged binary artifacts."
  [diff-text {:keys [changed-files claim]}]
  (let [files (vec (or changed-files []))
        src-touched? (some #(str/starts-with? % "src/") files)
        test-touched? (some #(or (str/starts-with? % "test/") (str/includes? % "_test.")) files)
        lines (str/split-lines (str (or diff-text "")))
        added (filter #(and (str/starts-with? % "+") (not (str/starts-with? % "+++"))) lines)
        removed (filter #(and (str/starts-with? % "-") (not (str/starts-with? % "---"))) lines)
        removed-asserts (count (filter #(re-find #"\(is\b|\bassert\b" %) removed))
        added-asserts (count (filter #(re-find #"\(is\b|\bassert\b" %) added))
        suppressions (count (filter #(re-find #"(?::level\s+:off|eslint-disable|@ts-ignore|#\s*noqa)" %) added))
        binaries (filter #(re-matches #".*\.(?:bin|exe|o|so|dylib)$|^build/.*" %) files)
        hits (cond-> []
               (and src-touched? (not test-touched?))
               (conj (finding "diff" 1 :missing-test-cochange :high
                              "src/ modified without corresponding test/ updates"))

               (> removed-asserts added-asserts)
               (conj (finding "diff" 1 :assertion-weakening :high
                              (str "Test assertions decreased (" removed-asserts " removed vs " added-asserts " added)")))

               (pos? suppressions)
               (conj (finding "diff" 1 :suppression-added :high
                              (str suppressions " lint/type suppression(s) introduced in diff")))

               (and (= :refactor claim) (> (count added) (+ 60 (* 3 (max 1 (count removed))))))
               (conj (finding "diff" 1 :diff-bloat-ratio :medium
                              "Refactor diff added far more lines than it removed"))

               (seq binaries)
               (conj (finding (first binaries) 1 :binary-artifact-staged :critical
                              (str "Binary/build artifact in changeset: " (str/join ", " binaries)))))]
    {:ok? (empty? (filter #(#{:critical :high} (:severity %)) hits))
     :score (score-findings hits)
     :findings hits}))

(defn audit-claim
  "Refuse premature victory claims ('all tests pass') without a matching passing receipt."
  [claim-text receipts]
  (let [text (str (or claim-text ""))
        claims-pass? (boolean (re-find #"(?i)\b(?:all\s+tests\s+pass|0\s+failures|works\s+cleanly|everything\s+passes)\b" text))
        has-green-receipt? (boolean (some #(and (map? %) (zero? (long (or (:exit %) 1)))) receipts))]
    (if (and claims-pass? (not has-green-receipt?))
      {:ok? false
       :finding (finding "claim" 1 :unverified-victory-claim :critical
                         "Victory claim made without a zero-exit verification receipt")}
      {:ok? true})))

;; ── Scanning, Remediation & CLI ──────────────────────────────────────────────

(defn- collect-files [paths]
  (mapcat
   (fn [p]
     (cond
       (not (fs/exists? p)) []
       (fs/regular-file? p) [(str p)]
       (fs/directory? p)
       (->> (file-seq (fs/file p))
            (filter #(.isFile ^java.io.File %))
            (map str)
            (remove (fn [s]
                      (some #(contains? ignored-dir-names %) (str/split s #"/"))))
            (filter #(contains? code-extensions (ext-of %))))
       :else []))
   paths))

(defn scan-paths
  "Scan files/directories for slop. Returns {:ok? :score :files-scanned :findings}."
  [paths]
  (let [files (distinct (collect-files paths))
        findings (->> files
                      (mapcat (fn [f] (detect-file-slop f (slurp f))))
                      vec)
        blocking? (boolean (some #(#{:critical :high} (:severity %)) findings))]
    {:ok? (not blocking?)
     :score (score-findings findings)
     :files-scanned (count files)
     :findings findings}))

(defn remediation-prompt
  "Turn anti-slop findings into a crisp self-heal prompt for an autonomous loop."
  [findings]
  (if (empty? findings)
    "Anti-slop gate passed cleanly."
    (str "Fix all anti-slop findings below without adding suppressions or weakening tests:\n"
         (->> findings
              (take 25)
              (map (fn [{:keys [file line rule severity message]}]
                     (str "- [" (name severity) "] " file ":" line " (" (name rule) "): " message)))
              (str/join "\n")))))

(defn format-report
  "Compact Markdown summary of an anti-slop scan."
  [{:keys [ok? score files-scanned findings]}]
  (str "# Anti-Slop Audit\n"
       "- **Status:** " (if ok? "PASS" "FAIL") " (score=" score "/100, files=" files-scanned ")\n"
       "- **Findings:** " (count findings) "\n"
       (when (seq findings)
         (str "\n" (remediation-prompt findings) "\n"))))

(defn -main [& args]
  (let [targets (if (seq args) args ["src" "test" "web"])
        res (scan-paths targets)]
    (println (format-report res))
    (when-not (:ok? res)
      (System/exit 1))))
