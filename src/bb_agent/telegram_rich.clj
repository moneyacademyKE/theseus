(ns bb-agent.telegram-rich
  "Convert lightweight markdown-ish text to Telegram HTML and split
   messages into Telegram-safe chunks. Pure functions only."
  (:require [bb-agent.blood-tg-html :as blood-tg-html]
            [clojure.string :as str]))

(def ^:private max-chunk 4096)

;; ---------- escaping ----------

(defn- escape-html* [s]
  (-> s
      (str/replace "&" "&amp;")
      (str/replace "<" "&lt;")
      (str/replace ">" "&gt;")))

;; ---------- markdown -> telegram html ----------

(defn- split-table-row [line]
  (let [t (str/trim line)
        t (cond-> t
            (str/starts-with? t "|") (subs 1)
            (str/ends-with? t "|") (subs 0 (dec (count t))))]
    (mapv str/trim (str/split t #"\|" -1))))

(defn- table-sep-row? [line]
  (boolean (re-matches #"^\s*\|?(?:\s*:?-{2,}:?\s*\|)+\s*:?-{2,}:?\s*\|?\s*$" line)))

(defn- table-row? [line]
  (and (str/includes? line "|")
       (not (str/blank? line))))

(defn- format-gfm-table [lines]
  (let [header (split-table-row (first lines))
        body (mapv split-table-row (drop 2 lines))
        all-rows (into [header] body)
        ncols (apply max (map count all-rows))
        padded (mapv #(vec (take ncols (concat % (repeat "")))) all-rows)
        widths (mapv (fn [c] (apply max 1 (map #(count (nth % c)) padded))) (range ncols))
        fmt-row (fn [row]
                  (str/join " | "
                            (map-indexed (fn [i cell]
                                           (let [w (nth widths i)
                                                 pad (- w (count cell))]
                                             (str cell (apply str (repeat (max 0 pad) " ")))))
                                         row)))
        sep (str/join "-+-" (map #(apply str (repeat % "-")) widths))]
    (str "<pre>"
         (str/join "\n" (concat [(fmt-row (first padded)) sep]
                                (map fmt-row (rest padded))))
         "</pre>")))

(defn- stash-placeholder! [stash html]
  (let [idx (count @stash)]
    (swap! stash conj html)
    (str "\u0000TGHTML" idx "\u0000")))

(defn- protect-code-and-tables [s stash]
  (let [s1 (str/replace s #"(?s)```[^\n]*\n?(.*?)```"
                        (fn [[_ body]]
                          (stash-placeholder! stash (str "<pre>" (str/trim-newline body) "</pre>"))))
        lines (str/split-lines s1)
        s2 (loop [rem lines out []]
             (if-not (seq rem)
               (str/join "\n" out)
               (if (and (>= (count rem) 2)
                        (table-row? (first rem))
                        (table-sep-row? (second rem)))
                 (let [body (take-while table-row? (drop 2 rem))
                       tbl-lines (into [(first rem) (second rem)] body)
                       rest-lines (drop (+ 2 (count body)) rem)]
                   (recur rest-lines
                          (conj out (stash-placeholder! stash (format-gfm-table tbl-lines)))))
                 (recur (rest rem) (conj out (first rem))))))
        s3 (str/replace s2 #"`([^`\n]+)`"
                        (fn [[_ body]]
                          (stash-placeholder! stash (str "<code>" body "</code>"))))]
    s3))

(defn- restore-placeholders [s stash]
  (reduce-kv (fn [acc idx html]
               (str/replace acc (str "\u0000TGHTML" idx "\u0000") html))
             s
             @stash))

(defn- headings [s]
  (str/replace s #"(?m)^#{1,6}\s+(.+?)\s*#*\s*$" "<b>$1</b>"))

(defn- blockquotes [s]
  (let [lines (str/split-lines s)]
    (loop [rem lines out []]
      (if-not (seq rem)
        (str/join "\n" out)
        (if (re-find #"^&gt;\s?" (first rem))
          (let [q-lines (take-while #(re-find #"^&gt;\s?" %) rem)
                body (str/join "\n" (map #(str/replace % #"^&gt;\s?" "") q-lines))]
            (recur (drop (count q-lines) rem)
                   (conj out (str "<blockquote>" body "</blockquote>"))))
          (recur (rest rem) (conj out (first rem))))))))

(defn- bold [s]
  (str/replace s #"\*\*(.+?)\*\*" "<b>$1</b>"))

(defn- italic [s]
  (str/replace s #"\*([^*\n]+)\*" "<i>$1</i>"))

(defn- strikethrough [s]
  (str/replace s #"~~(.+?)~~" "<s>$1</s>"))

(defn- links [s]
  (str/replace s #"\[([^\]\n]+)\]\(([^)\s]+)\)" "<a href=\"$2\">$1</a>"))

(defn to-html-clj
  "Pure-Clojure Markdown -> Telegram HTML renderer (fallback & reference)."
  [s]
  (when (some? s)
    (let [stash (atom [])]
      (-> (escape-html* (str s))
          (protect-code-and-tables stash)
          headings
          blockquotes
          bold
          italic
          strikethrough
          links
          (restore-placeholders stash)))))

(defn to-html
  "Escape HTML-special chars, then convert Markdown to Telegram HTML:
   fenced code blocks (`<pre>`), GFM tables (aligned `<pre>`), inline code
   (`<code>`), headings (`<b>`), blockquotes (`<blockquote>`), **bold** (`<b>`),
   *italic* (`<i>`), ~~strike~~ (`<s>`), and [text](url) (`<a href>`).
   Code and table blocks are protected from inline formatting.
   Uses native Blood FFI (`libblood_tg_html.dylib`) when available, falling back
   transparently to pure Clojure `to-html-clj`."
  [s]
  (when (some? s)
    (or (when (blood-tg-html/ffi-available?)
          (blood-tg-html/to-html s))
        (to-html-clj s))))

;; ---------- message splitting ----------

(defn- hard-split
  "Split s into pieces of at most n UTF-16 units (no preferred break
   available). Never cut inside a surrogate pair: a boundary that would
   separate a high surrogate from its low surrogate backs off one unit,
   leaving the pair whole at the start of the next chunk."
  [^String s n]
  (loop [acc [] i 0]
    (if (>= i (.length s))
      acc
      (let [raw-end (min (.length s) (+ i n))
            end (if (and (< raw-end (.length s))
                         (Character/isHighSurrogate (.charAt s (dec raw-end)))
                         (Character/isLowSurrogate (.charAt s raw-end)))
                  (dec raw-end)
                  raw-end)]
        (recur (conj acc (subs s i end)) end)))))

(defn- flush-chunk
  "Close a chunk. The break lands where the original text had a newline,
   so the separator travels with the chunk: concat of all chunks restores
   the input exactly. Only skipped at an oversized hard boundary, where
   adding the newline would push the chunk over max-chunk."
  [chunk]
  (cond
    (nil? chunk) nil
    (< (count chunk) max-chunk) (str chunk "\n")
    :else chunk))

(defn- pack-lines
  "Greedily pack lines into chunks no longer than max-chunk,
   separating lines by newlines."
  [lines]
  (loop [lines lines
         chunks []
         current nil]
    (if-let [line (first lines)]
      (let [candidate (if (nil? current) line (str current "\n" line))]
        (if (<= (count candidate) max-chunk)
          (recur (rest lines) chunks candidate)
          ;; line doesn't fit current chunk
          (if (nil? current)
            ;; oversized single line: hard-split it, keep last piece open
            (let [pieces (hard-split line max-chunk)]
              (recur (rest lines)
                     (into chunks (pop pieces))
                     (peek pieces)))
            (recur lines (conj chunks (flush-chunk current)) nil))))
      (if (nil? current)
        chunks
        (conj chunks current)))))

(defn split-message
  "Split s into a vector of chunks, each at most 4096 characters,
   preferring to break at newlines. Chunks concatenate back to the
   original text. Empty input yields [\"\"]. Pure."
  [s]
  (let [s (str (or s ""))]
    (if (<= (count s) max-chunk)
      [s]
      (vec (pack-lines (str/split-lines s))))))

;; ── Balanced HTML Chunk Splitting & Mobile Renderers (v1.18.0) ───────────────

(def ^:private html-tags #{"pre" "code" "b" "i" "s" "u" "blockquote"})

(defn- track-open-tags
  "Scan HTML string sequentially and return remaining unclosed tag stack."
  [init-stack ^String s]
  (loop [stack (vec init-stack)
         idx 0]
    (let [matches (re-find #"<(/?)([a-zA-Z0-9]+)(?:\s[^>]*)?>" (subs s idx))]
      (if-not matches
        stack
        (let [[full slash tag] matches
              pos (.indexOf s ^String full (int idx))
              t (str/lower-case tag)
              nxt-idx (+ pos (count full))
              nxt-stack (cond
                          (not (contains? html-tags t)) stack
                          (empty? slash) (conj stack t)
                          (= (peek stack) t) (pop stack)
                          :else stack)]
          (recur nxt-stack nxt-idx))))))

(defn split-message-html-safe
  "Split HTML message within `chunk-cap` (default 4096) while closing any open
   Telegram HTML tags at the end of a chunk and re-opening them at the start
   of the next chunk so Telegram never throws 400 entity parse errors."
  ([s] (split-message-html-safe s max-chunk))
  ([s chunk-cap]
   (let [txt (str (or s ""))
         cap (max 64 (long (or chunk-cap max-chunk)))]
     (if (<= (count txt) cap)
       [txt]
       (let [safe-inner (max 32 (- cap 48))
             raw-pieces (loop [lines (str/split-lines txt) chunks [] cur nil]
                          (if-let [line (first lines)]
                            (let [cand (if (nil? cur) line (str cur "\n" line))]
                              (if (<= (count cand) safe-inner)
                                (recur (rest lines) chunks cand)
                                (if (nil? cur)
                                  (let [ps (hard-split line safe-inner)]
                                    (recur (rest lines) (into chunks (pop ps)) (peek ps)))
                                  (recur lines (conj chunks cur) nil))))
                            (if (nil? cur) chunks (conj chunks cur))))]
         (loop [rem raw-pieces stack [] out []]
           (if-let [chunk (first rem)]
             (let [reopen (apply str (map #(str "<" % ">") stack))
                   new-stack (track-open-tags stack chunk)
                   close (apply str (map #(str "</" % ">") (reverse new-stack)))
                   balanced (str reopen chunk close)]
               (recur (rest rem) new-stack (conj out balanced)))
             out)))))))

(defn progress-bar
  "Render a crisp monospace progress bar e.g. `▓▓▓▓▓░░░░░ 50%`."
  ([done total] (progress-bar done total 10))
  ([done total width]
   (let [tot (max 1 (long total))
         d (min tot (max 0 (long done)))
         w (max 4 (long width))
         filled (Math/round (* (double w) (/ (double d) (double tot))))
         pct (quot (* 100 d) tot)]
     (str (apply str (repeat filled "▓"))
          (apply str (repeat (- w filled) "░"))
          " " pct "%"))))

(defn sparkline
  "Render numeric series as compact Unicode sparkline bars."
  [nums]
  (let [bars ["▁" "▂" "▃" "▄" "▅" "▆" "▇" "█"]
        xs (mapv double (remove nil? nums))]
    (if (empty? xs)
      ""
      (let [lo (apply min xs)
            hi (apply max xs)
            span (max 1e-9 (- hi lo))]
        (apply str
               (map (fn [x]
                      (let [idx (min 7 (max 0 (int (Math/round (* 7.0 (/ (- x lo) span))))))]
                        (nth bars idx)))
                    xs))))))
