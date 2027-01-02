(ns bb-agent.clj-delims
  "Lexical Clojure delimiter diagnostics & numbered caret context (v2.8.0, ADR 0209).

   Runs purely on-demand when `edamame/parse-string-all` throws, pinpointing exact
   line/column locations for `:extra-close`, `:mismatch`, `:unclosed`, and
   `:unclosed-string` while respecting strings, `;` line comments, and `\\` char
   literals."
  (:require [bb-agent.blood-clj-delims :as blood-clj-delims]
            [clojure.string :as str]))

(def ^:private open->close {\( \) \[ \] \{ \}})
(def ^:private close-chars #{\) \] \}})
(def fast-path-min-chars 20000)

(defn caret-snippet
  "Render a bounded 3-line numbered source window around 1-based `line` with a
   `^` column caret at 1-based `col`."
  [source line col]
  (when (and (string? source) (pos? (long (or line 0))))
    (let [lines (str/split-lines source)
          n (count lines)
          ln (min n (max 1 (long line)))
          lo (max 1 (dec ln))
          hi (min n (inc ln))
          w (count (str hi))
          fmt (str "%" w "d: %s")]
      (->> (range lo (inc hi))
           (mapcat (fn [i]
                     (let [txt (nth lines (dec i) "")
                           clipped (if (> (count txt) 140) (str (subs txt 0 140) "…") txt)
                           row (format fmt i clipped)]
                       (if (and (= i ln) (pos? (long (or col 0))))
                         [row (str (apply str (repeat (+ w 2 (dec (min 141 (long col)))) " ")) "^")]
                         [row]))))
           (str/join "\n")))))

(defn diagnose-delimiters-bb
  "Pure Babashka O(N) lexical delimiter stack scanner over Clojure `source`.
   Returns `{:ok? true}` or `{:ok? false :kind kw :line L :col C :faults [...]}`.
   bd-de03: every imbalance found in the pass is reported in `:faults`
   (source order); the first fault is also spliced at the top level so
   existing callers reading :kind/:line/:col are unaffected."
  [source]
  (let [s (str (or source ""))
        len (count s)
        faults (volatile! [])]
    (loop [i 0, line 1, col 1, in-str? nil, in-comment? false, stack []]
      (if (>= i len)
        (let [tail (cond
                     in-str?
                     [{:ok? false :kind :unclosed-string :line (:line in-str?) :col (:col in-str?)
                       :detail (str "Unclosed string literal opened at line " (:line in-str?) ", col " (:col in-str?))}]

                     (seq stack)
                     (let [top (peek stack)]
                       [{:ok? false :kind :unclosed :delim (:delim top) :expected (open->close (:delim top))
                         :line (:line top) :col (:col top)
                         :detail (str "Unclosed '" (:delim top) "' opened at line " (:line top) ", col " (:col top)
                                      " (expected '" (open->close (:delim top)) "')")}])

                     :else [])
              all (into [] (concat @faults tail))]
          (if (empty? all)
            {:ok? true}
            (if (> (count all) 1)
              (assoc (first all) :faults all)
              (first all))))
        (let [ch (.charAt s i)]
          (cond
            in-comment?
            (if (= ch \newline)
              (recur (inc i) (inc line) 1 in-str? false stack)
              (recur (inc i) line (inc col) in-str? true stack))

            in-str?
            (cond
              (= ch \\) (let [nxt (when (< (inc i) len) (.charAt s (inc i)))]
                          (if (= nxt \newline)
                            (recur (+ i 2) (inc line) 1 in-str? false stack)
                            (recur (+ i 2) line (+ col 2) in-str? false stack)))
              (= ch \") (recur (inc i) line (inc col) nil false stack)
              (= ch \newline) (recur (inc i) (inc line) 1 in-str? false stack)
              :else (recur (inc i) line (inc col) in-str? false stack))

            (= ch \;) (recur (inc i) line (inc col) nil true stack)
            (= ch \") (recur (inc i) line (inc col) {:line line :col col} false stack)

            (= ch \\)
            (let [nxt (when (< (inc i) len) (.charAt s (inc i)))]
              (if (= nxt \newline)
                (recur (+ i 2) (inc line) 1 nil false stack)
                (recur (+ i 2) line (+ col 2) nil false stack)))

            (= ch \newline) (recur (inc i) (inc line) 1 nil false stack)

            (contains? open->close ch)
            (recur (inc i) line (inc col) nil false (conj stack {:delim ch :line line :col col}))

            (contains? close-chars ch)
            ;; bd-de03: record the fault and keep scanning, so a script with two
            ;; extra closers is fixed in ONE round instead of one per refusal.
            (if (empty? stack)
              (do
                (vswap! faults conj {:ok? false :kind :extra-close :delim ch :line line :col col
                                     :detail (str "Extra closing '" ch "' at line " line ", col " col)})
                (recur (inc i) line (inc col) nil false stack))
              (let [top (peek stack)
                    exp (open->close (:delim top))]
                (if (= ch exp)
                  (recur (inc i) line (inc col) nil false (pop stack))
                  (do
                    (vswap! faults conj {:ok? false :kind :mismatch :delim ch :expected exp
                                         :line line :col col :opened-at top
                                         :detail (str "Mismatched '" ch "' at line " line ", col " col
                                                      " (expected '" exp "' to match '" (:delim top)
                                                      "' opened at line " (:line top) ", col " (:col top) ")")})
                    (recur (inc i) line (inc col) nil false (pop stack))))))

            :else (recur (inc i) line (inc col) nil false stack)))))))

(defn diagnose-delimiters
  "Pure O(N) lexical delimiter stack scanner over Clojure `source`.
   Returns `{:ok? true}` or `{:ok? false :kind kw :line L :col C ...}`.
   When the native Blood FFI library is available (`blood-clj-delims/ffi-available?`),
   delegates all non-empty inputs directly in-process. Otherwise delegates to the
   CLI binary for large sources `(>= (count s) 20000)` when available, falling back
   cleanly to `diagnose-delimiters-bb`."
  [source]
  (let [s (str (or source ""))]
    (cond
      (and (pos? (count s)) (blood-clj-delims/ffi-available?))
      (or (blood-clj-delims/diagnose-delimiters s)
          (diagnose-delimiters-bb s))

      (and (>= (count s) fast-path-min-chars) (blood-clj-delims/available?))
      (or (blood-clj-delims/diagnose-delimiters s)
          (diagnose-delimiters-bb s))

      :else
      (diagnose-delimiters-bb s))))

(defn enrich-parse-error
  "Enrich an `edamame` parse exception with exact `:line`, `:col`, `:kind`,
   numbered `:context` caret snippet, and a human-readable `:error`."
  [source ex]
  (let [raw-msg (or (ex-message ex) (.getName (class ex)))
        data (ex-data ex)
        diag (diagnose-delimiters source)
        line (or (when-not (:ok? diag) (:line diag)) (:row data))
        col (or (when-not (:ok? diag) (:col diag)) (:col data))
        ctx (caret-snippet source line col)
        lead (if (and (false? (:ok? diag)) (:detail diag))
               (:detail diag)
               (if line (str raw-msg " (line " line (when col (str ", col " col)) ")") raw-msg))
        full-msg (if ctx (str lead "\n" ctx) lead)]
    (cond-> {:ok? false :error full-msg}
      line (assoc :line line)
      col (assoc :col col)
      (false? (:ok? diag)) (assoc :kind (:kind diag))
      (:opened-at diag) (assoc :opened-at (:opened-at diag))
      ctx (assoc :context ctx))))
