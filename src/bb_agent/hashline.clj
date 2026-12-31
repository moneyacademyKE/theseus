(ns bb-agent.hashline
  "Content-addressable line-anchor reading & editing (v1.34.0, ADR 0050).

   Annotates lines as `<line>:<4-hex>| <raw>` using a whitespace-normalized
   SHA-256 prefix. Edits target `start_anchor` / `end_anchor` (e.g. `14:a3f9`),
   disambiguating duplicate blocks in O(1) and failing closed if file lines
   drifted since the last read."
  (:require [bb-agent.blood-hashline :as blood-hashline]
            [clojure.string :as str])
  (:import (java.nio.charset StandardCharsets)
           (java.security MessageDigest)))

(defn line-hash
  "Deterministic 4-hex whitespace-normalized content hash for one line."
  [line]
  (let [norm (str/trim (str (or line "")))
        md (MessageDigest/getInstance "SHA-256")
        bs (.digest md (.getBytes norm StandardCharsets/UTF_8))]
    (format "%02x%02x"
            (bit-and 0xff (long (aget bs 0)))
            (bit-and 0xff (long (aget bs 1))))))

(defn annotate-lines-clj
  "Pure-Clojure reference implementation of `annotate-lines`."
  ([text] (annotate-lines-clj text 1))
  ([text start-line]
   (let [s (str (or text ""))]
     (if (empty? s)
       ""
       (let [lines (str/split-lines s)
             base (max 1 (long (or start-line 1)))]
         (->> lines
              (map-indexed (fn [idx line]
                             (let [n (+ base idx)]
                               (str n ":" (line-hash line) "| " line))))
              (str/join "\n")))))))

(defn annotate-lines
  "Format lines of `text` starting at 1-based `start-line` as `<n>:<hash>| <line>`.
   Uses native `libblood_hashline.dylib` via `babashka.ffi` when available,
   falling back cleanly to `annotate-lines-clj`."
  ([text] (annotate-lines text 1))
  ([text start-line]
   (or (when (blood-hashline/ffi-available?)
         (blood-hashline/annotate-lines text start-line))
       (annotate-lines-clj text start-line))))

(defn parse-anchor
  "Parse `<line>:<4-hex>` into {:line long :hash str}, or nil when invalid."
  [anchor]
  (when-let [[_ line-s h] (re-matches #"^\s*(\d+):([0-9a-fA-F]{4})\s*$" (str (or anchor "")))]
    {:line (parse-long line-s)
     :hash (str/lower-case h)}))

(defn- context-snippet [lines center-line]
  (let [total (count lines)
        lo (max 1 (- center-line 2))
        hi (min total (+ center-line 2))]
    (->> (range lo (inc hi))
         (map (fn [n]
                (let [line (nth lines (dec n))]
                  (str n ":" (line-hash line) "| " line))))
         (str/join "\n"))))

(defn apply-hashline-edit
  "Pure hashline range replacement returning {:ok true :content :mode :hashline :replacements 1}
   or {:error \"...\"} with fresh hashlined context on drift."
  [original {:keys [start_anchor end_anchor new_text]}]
  (let [sa (parse-anchor start_anchor)
        ea (if (some? end_anchor) (parse-anchor end_anchor) sa)
        new-s (str (or new_text ""))]
    (cond
      (nil? sa)
      {:error (str "Invalid start_anchor `" start_anchor "` — expected `<line>:<4-hex>` (e.g. `14:a3f9`).")}

      (nil? ea)
      {:error (str "Invalid end_anchor `" end_anchor "` — expected `<line>:<4-hex>`.")}

      :else
      (let [trailing-nl? (str/ends-with? original "\n")
            lines (vec (str/split-lines original))
            total (count lines)
            s-line (:line sa)
            e-line (:line ea)]
        (cond
          (or (< s-line 1) (< e-line s-line) (> e-line total))
          {:error (str "Hashline range " s-line ".." e-line " out of bounds for " total " line(s).")}

          (not= (:hash sa) (line-hash (nth lines (dec s-line))))
          {:error (str "Stale start_anchor " start_anchor " (hash mismatch on line " s-line "). Current lines:\n"
                       (context-snippet lines s-line))}

          (not= (:hash ea) (line-hash (nth lines (dec e-line))))
          {:error (str "Stale end_anchor " end_anchor " (hash mismatch on line " e-line "). Current lines:\n"
                       (context-snippet lines e-line))}

          :else
          (let [before (subvec lines 0 (dec s-line))
                after (subvec lines e-line)
                repl (if (empty? new-s) [] (str/split-lines new-s))
                joined (str/join "\n" (concat before repl after))
                final-s (if (and trailing-nl? (not (str/ends-with? joined "\n")))
                          (str joined "\n")
                          joined)]
            {:ok true :content final-s :mode :hashline :replacements 1}))))))
