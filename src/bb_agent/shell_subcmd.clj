(ns bb-agent.shell-subcmd
  "Quote-aware sub-command and substitution extractor for bb-agent.shell-lexer
   (ADR 0113): extracts unquoted/double-quoted $(...), backticks, process
   substitutions <(...), and inline sh -c / eval payloads in O(N) time with an
   O(1) indexOf fast path and zero false positives on single-quoted literals."
  (:require [clojure.string :as str]))

(defn- scan-balanced-paren
  "Starting at `start` (right after `$(` or `<(`), return [inner next-idx] or nil."
  [^String s start]
  (let [n (.length s)]
    (loop [i (int start) depth 1 mode :normal]
      (when (< i n)
        (let [ch (.charAt s i)]
          (case mode
            :single (recur (inc i) depth (if (= ch \') :normal :single))
            :double (cond
                      (= ch \\) (recur (+ i 2) depth :double)
                      (= ch \") (recur (inc i) depth :normal)
                      :else (recur (inc i) depth :double))
            :normal (cond
                      (= ch \\) (recur (+ i 2) depth :normal)
                      (= ch \') (recur (inc i) depth :single)
                      (= ch \") (recur (inc i) depth :double)
                      (= ch \() (recur (inc i) (inc depth) :normal)
                      (= ch \)) (if (= depth 1)
                                  [(.substring s start i) (inc i)]
                                  (recur (inc i) (dec depth) :normal))
                      :else (recur (inc i) depth :normal))))))))

(defn- scan-backtick
  "Starting at `start` (right after opening backtick), return [inner next-idx] or nil."
  [^String s start]
  (let [n (.length s)]
    (loop [i (int start)]
      (when (< i n)
        (let [ch (.charAt s i)]
          (cond
            (= ch \\) (recur (+ i 2))
            (= ch \`) [(.substring s start i) (inc i)]
            :else (recur (inc i))))))))

(defn extract-substitutions
  "Linear-time quote-aware extraction of {:cmd-subs [...] :proc-subs [...]}.
   Returns nil via O(1) indexOf fast path when no substitution delimiters exist.
   Single-quoted literals ('...') are skipped completely (matching POSIX sh)."
  [^String s]
  (when (and (string? s)
             (or (not (neg? (.indexOf s "$(")))
                 (not (neg? (.indexOf s "`")))
                 (not (neg? (.indexOf s "<(")))))
    (let [n (.length s)]
      (loop [i 0 mode :normal cmd-subs [] proc-subs []]
        (if (>= i n)
          (when (or (seq cmd-subs) (seq proc-subs))
            {:cmd-subs cmd-subs :proc-subs proc-subs})
          (let [ch (.charAt s i)
                nxt (when (< (inc i) n) (.charAt s (inc i)))]
            (case mode
              :single
              (recur (inc i) (if (= ch \') :normal :single) cmd-subs proc-subs)

              :double
              (cond
                (= ch \\) (recur (+ i 2) :double cmd-subs proc-subs)
                (= ch \") (recur (inc i) :normal cmd-subs proc-subs)
                (and (= ch \$) (= nxt \())
                (if-let [[inner nxt-i] (scan-balanced-paren s (+ i 2))]
                  (recur nxt-i :double (conj cmd-subs inner) proc-subs)
                  (recur (+ i 2) :double cmd-subs proc-subs))
                (= ch \`)
                (if-let [[inner nxt-i] (scan-backtick s (inc i))]
                  (recur nxt-i :double (conj cmd-subs inner) proc-subs)
                  (recur (inc i) :double cmd-subs proc-subs))
                :else (recur (inc i) :double cmd-subs proc-subs))

              :normal
              (cond
                (= ch \\) (recur (+ i 2) :normal cmd-subs proc-subs)
                (= ch \') (recur (inc i) :single cmd-subs proc-subs)
                (= ch \") (recur (inc i) :double cmd-subs proc-subs)
                (and (= ch \$) (= nxt \())
                (if-let [[inner nxt-i] (scan-balanced-paren s (+ i 2))]
                  (recur nxt-i :normal (conj cmd-subs inner) proc-subs)
                  (recur (+ i 2) :normal cmd-subs proc-subs))
                (and (= ch \<) (= nxt \())
                (if-let [[inner nxt-i] (scan-balanced-paren s (+ i 2))]
                  (recur nxt-i :normal cmd-subs (conj proc-subs inner))
                  (recur (+ i 2) :normal cmd-subs proc-subs))
                (= ch \`)
                (if-let [[inner nxt-i] (scan-backtick s (inc i))]
                  (recur nxt-i :normal (conj cmd-subs inner) proc-subs)
                  (recur (inc i) :normal cmd-subs proc-subs))
                :else (recur (inc i) :normal cmd-subs proc-subs)))))))))

(def ^:private inline-shell-cmds #{"sh" "bash" "zsh" "dash" "ksh" "fish"})

(defn inline-shell-payloads
  "Given unwrapped command vectors [[cmd arg1 ...] ...], extract inline
   command strings passed to `sh/bash/zsh/dash/ksh/fish -c <payload>` or `eval`."
  [unwrapped-cmds]
  (keep (fn [texts]
          (let [cmd (first texts)
                args (rest texts)]
            (cond
              (= "eval" cmd)
              (when (seq args) (str/join " " args))

              (contains? inline-shell-cmds cmd)
              (loop [xs args]
                (when-let [a (first xs)]
                  (if (re-matches #"^-[a-zA-Z]*c[a-zA-Z]*$" a)
                    (second xs)
                    (recur (next xs)))))

              :else nil)))
        unwrapped-cmds))

(def ^:private copy-value-flags #{"-m" "-o" "-g" "-S" "--suffix" "--mode" "--owner" "--group"})

(defn copy-cmd-dests
  "Extract destination path(s) from cp/mv/install args, honoring -t/--target-directory
   and never treating source paths as destinations."
  [args]
  (loop [xs args explicit [] pos []]
    (if-let [a (first xs)]
      (cond
        (or (= a "-t") (= a "--target-directory"))
        (recur (nnext xs) (if-let [d (second xs)] (conj explicit d) explicit) pos)

        (str/starts-with? a "--target-directory=")
        (recur (next xs) (conj explicit (subs a (count "--target-directory="))) pos)

        (contains? copy-value-flags a) (recur (nnext xs) explicit pos)
        (= a "--") (recur nil explicit (into pos (next xs)))
        (str/starts-with? a "-") (recur (next xs) explicit pos)
        :else (recur (next xs) explicit (conj pos a)))
      (if (seq explicit)
        explicit
        (when (>= (count pos) 2) [(peek pos)])))))

(def irreversible-prefilter-needles
  ["rm" "trash" "push" "deploy" "publish" "release" "merge"
   "delete" "apply" "destroy" "drop" "\"" "'" "`" "<<"])

(def ^:private sql-cli-cmds #{"psql" "sqlite3" "mysql" "duckdb"})

(defn- dry-run-flag? [args]
  (boolean (some #(or (= % "--dry-run") (= % "-n") (str/starts-with? % "--dry-run=")) args)))

(defn irreversible-cmd-texts?
  "Classify a single unwrapped command vector + optional [git-sub git-args] as irreversible (ADR 0120)."
  [texts git-sub-and-args]
  (let [cmd0 (some-> (first texts) str/lower-case)
        args (vec (rest texts))
        non-flags (vec (remove #(str/starts-with? % "-") args))]
    (case cmd0
      ("rm" "trash") (boolean (seq args))
      "git" (when-let [[sub sub-args] git-sub-and-args]
              (and (= "push" (str/lower-case sub)) (not (dry-run-flag? sub-args))))
      "gh" (let [[a b] (map str/lower-case (take 2 non-flags))]
             (or (and (= "release" a) (= "create" b)) (and (= "pr" a) (= "merge" b))))
      "kubectl" (and (= "delete" (some-> (first non-flags) str/lower-case))
                     (not (dry-run-flag? args)))
      ("terraform" "tofu") (contains? #{"apply" "destroy"} (some-> (first non-flags) str/lower-case))
      "deploy" true
      "wrangler" (contains? #{"deploy" "publish"} (some-> (first non-flags) str/lower-case))
      (boolean (and (contains? sql-cli-cmds cmd0)
                    (some #(re-find #"(?i)\bdrop\s+table\b" %) args))))))
