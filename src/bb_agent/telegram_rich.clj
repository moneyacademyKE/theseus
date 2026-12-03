(ns bb-agent.telegram-rich
  "Convert lightweight markdown-ish text to Telegram HTML and split
   messages into Telegram-safe chunks. Pure functions only."
  (:require [clojure.string :as str]))

(def ^:private max-chunk 4096)

;; ---------- escaping ----------

(defn- escape-html* [s]
  (-> s
      (str/replace "&" "&amp;")
      (str/replace "<" "&lt;")
      (str/replace ">" "&gt;")))

;; ---------- markdown -> telegram html ----------

(defn- code-blocks
  "Fence ```lang\\ncode``` to <pre>. The newline after the opening fence
   is fence syntax, not content; trailing newlines inside the body are
   stripped so Telegram doesn't render a dangling blank line."
  [s]
  (str/replace s #"(?s)```[^\n]*\n?(.*?)```"
               (fn [[_ body]]
                 (str "<pre>" (str/trim-newline body) "</pre>"))))

(defn- inline-code [s]
  (str/replace s #"`([^`\n]+)`" "<code>$1</code>"))

(defn- bold [s]
  (str/replace s #"\*\*(.+?)\*\*" "<b>$1</b>"))

(defn- italic [s]
  (str/replace s #"\*([^*\n]+)\*" "<i>$1</i>"))

(defn- links [s]
  (str/replace s #"\[([^\]\n]+)\]\(([^)\s]+)\)" "<a href=\"$2\">$1</a>"))

(defn to-html
  "Escape HTML-special chars, then convert markdown-ish markup:
   ```code blocks``` to <pre>, `inline code` to <code>,
   **bold** to <b>, *italic* to <i>, and [text](url) to <a href>.
   Returns a Telegram-parse-mode-HTML string. Pure."
  [s]
  (when (some? s)
    (-> (escape-html* (str s))
        code-blocks
        inline-code
        bold
        italic
        links)))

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
