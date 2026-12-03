(ns bb-agent.rules
  "Glob-scoped repo rules & architectural direction enforcer (v1.22.0).

   Parses YAML-frontmatter .mdc/.md rules (globs, alwaysApply, priority, forbid),
   discovers hierarchical AGENTS.md/CLAUDE.md/DESIGN.md from touched paths up to
   workspace root, compiles token-budgeted rule bundles, and checks diffs against
   declared forbid patterns."
  (:require [babashka.fs :as fs]
            [bb-agent.hooks :as hooks]
            [clojure.string :as str])
  (:import [java.nio.charset StandardCharsets]
           [java.security MessageDigest]))

(defn- sha256-short [s]
  (let [md (MessageDigest/getInstance "SHA-256")
        bs (.digest md (.getBytes (str (or s "")) StandardCharsets/UTF_8))]
    (apply str (map #(format "%02x" (bit-and 0xff (long %))) (take 12 bs)))))

(defn- unquote-val [v]
  (let [t (str/trim (str (or v "")))]
    (cond
      (and (str/starts-with? t "\"") (str/ends-with? t "\"") (>= (count t) 2))
      (subs t 1 (dec (count t)))
      (and (str/starts-with? t "'") (str/ends-with? t "'") (>= (count t) 2))
      (subs t 1 (dec (count t)))
      :else t)))

(defn- parse-scalar [v]
  (let [t (unquote-val v)]
    (cond
      (= "true" (str/lower-case t)) true
      (= "false" (str/lower-case t)) false
      (re-matches #"-?\d+" t) (Long/parseLong t)
      :else t)))

(defn- parse-frontmatter-lines [lines]
  (loop [rem lines cur-key nil acc {}]
    (if (empty? rem)
      acc
      (let [line (first rem)]
        (cond
          (str/blank? line)
          (recur (rest rem) cur-key acc)

          (and cur-key (re-matches #"\s*-\s+.+" line))
          (let [item (unquote-val (second (re-matches #"\s*-\s+(.+)" line)))
                existing (vec (let [v (get acc cur-key)] (if (sequential? v) v (when v [v]))))]
            (recur (rest rem) cur-key (assoc acc cur-key (conj existing item))))

          (re-matches #"([A-Za-z0-9_-]+)\s*:\s*(.*)" line)
          (let [[_ k raw-v] (re-matches #"([A-Za-z0-9_-]+)\s*:\s*(.*)" line)
                kw (keyword k)
                trimmed (str/trim raw-v)]
            (if (str/blank? trimmed)
              (recur (rest rem) kw (assoc acc kw []))
              (recur (rest rem) nil (assoc acc kw (parse-scalar trimmed)))))

          :else
          (recur (rest rem) nil acc))))))

(defn- normalize-list [v]
  (cond
    (nil? v) []
    (sequential? v) (vec (keep #(let [s (str/trim (str %))] (when-not (str/blank? s) s)) v))
    :else (vec (keep #(let [s (str/trim %)] (when-not (str/blank? s) s))
                     (str/split (str v) #",")))))

(defn parse-rule-file
  "Parse a `.mdc` or `.md` rule file with optional YAML frontmatter into normalized metadata."
  [id content]
  (let [text (str (or content ""))
        lines (str/split-lines text)
        has-fm? (and (= "---" (str/trim (or (first lines) "")))
                     (some #(= "---" (str/trim %)) (rest lines)))]
    (if-not has-fm?
      {:id (str id)
       :description nil
       :globs []
       :always-apply? false
       :priority 50
       :forbid []
       :body (str/trim text)}
      (let [rest-lines (rest lines)
            end-idx (first (keep-indexed (fn [idx l] (when (= "---" (str/trim l)) idx)) rest-lines))
            fm (parse-frontmatter-lines (take end-idx rest-lines))
            body (str/trim (str/join "\n" (drop (inc end-idx) rest-lines)))]
        {:id (str (or (:id fm) id))
         :description (:description fm)
         :globs (normalize-list (:globs fm))
         :always-apply? (boolean (:alwaysApply fm))
         :priority (long (or (:priority fm) 50))
         :mode (:mode fm)
         :forbid (normalize-list (:forbid fm))
         :body body}))))

(defn- rel-path-str [ws p]
  (let [rel (try (str (fs/relativize (fs/canonicalize ws) (fs/canonicalize p)))
                 (catch Exception _ (str p)))]
    (str/replace rel #"\\" "/")))

(defn- discover-dir-rules [ws rel-dir]
  (let [d (fs/path ws rel-dir)]
    (when (fs/directory? d)
      (->> (fs/list-dir d)
           (filter fs/regular-file?)
           (filter #(#{"md" "mdc"} (some-> (fs/extension %) str/lower-case)))
           (map (fn [f]
                  (-> (parse-rule-file (str (fs/file-name f)) (slurp (str f)))
                      (assoc :source (rel-path-str ws f)))))
           vec))))

(defn- ancestor-dirs [ws file-paths]
  (let [canon-ws (fs/canonicalize ws)]
    (->> (for [fp file-paths
               :let [p (fs/path canon-ws (str fp))
                     start (if (str/blank? (str fp)) canon-ws (or (fs/parent p) canon-ws))]]
           (loop [cur start acc []]
             (let [norm (.normalize cur)]
               (if (or (nil? norm) (not (fs/starts-with? norm canon-ws)))
                 acc
                 (recur (fs/parent norm) (conj acc norm))))))
         (apply concat)
         (cons canon-ws)
         distinct)))

(def ^:private doc-filenames ["DESIGN.md" "AGENTS.md" "CLAUDE.md"])

(defn discover-rules
  "Discover rule files from `.theseus/rules/`, `.cursor/rules/`, and hierarchical doc files."
  ([ws] (discover-rules ws [""]))
  ([ws file-paths]
   (let [dir-rules (concat (discover-dir-rules ws ".theseus/rules")
                           (discover-dir-rules ws ".cursor/rules"))
         dirs (ancestor-dirs ws (if (seq file-paths) file-paths [""]))
         doc-rules (for [d dirs
                         fname doc-filenames
                         :let [f (fs/path d fname)]
                         :when (fs/regular-file? f)
                         :let [rid (rel-path-str ws f)]]
                     {:id rid
                      :description (str "Workspace guidance (" fname ")")
                      :globs []
                      :always-apply? true
                      :priority (if (= "DESIGN.md" fname) 95 85)
                      :forbid []
                      :source rid
                      :body (str/trim (slurp (str f)))})]
     (->> (concat dir-rules doc-rules)
          (sort-by (comp - :priority))
          vec))))

(defn- rule-matches-files? [rule file-paths]
  (or (:always-apply? rule)
      (and (seq (:globs rule))
           (boolean (some (fn [fp]
                            (let [norm (str/replace (str fp) #"\\" "/")]
                              (some #(boolean (re-matches (hooks/glob->regex %) norm))
                                    (:globs rule))))
                          file-paths)))))

(defn rules-for-files
  "Filter discovered workspace rules applicable to `file-paths`, deduped and priority-sorted."
  [ws file-paths]
  (let [all (discover-rules ws file-paths)]
    (->> all
         (filter #(rule-matches-files? % file-paths))
         (reduce (fn [{:keys [seen out]} r]
                   (let [h (sha256-short (str (:id r) ":" (:body r)))]
                     (if (contains? seen h)
                       {:seen seen :out out}
                       {:seen (conj seen h) :out (conj out (assoc r :hash h))})))
                 {:seen #{} :out []})
         :out
         (sort-by (comp - :priority))
         vec)))

(defn estimate-tokens [s]
  (long (Math/ceil (/ (double (count (str (or s "")))) 4.0))))

(defn compile-rules-for-files
  "Compile highest-priority rules matching `file-paths` under a token budget."
  ([ws file-paths] (compile-rules-for-files ws file-paths {}))
  ([ws file-paths {:keys [max-tokens] :or {max-tokens 1500}}]
   (let [matched (rules-for-files ws file-paths)
         cap (long (max 1 max-tokens))]
     (loop [rem matched used 0 included [] skipped []]
       (if (empty? rem)
         (let [txt (str/join "\n\n" (map #(str "## [" (:id %) "]\n" (:body %)) included))]
           {:tokens (estimate-tokens txt)
            :budget cap
            :fingerprint (sha256-short txt)
            :included (mapv :id included)
            :skipped (mapv :id skipped)
            :text txt})
         (let [r (first rem)
               t (max 1 (estimate-tokens (:body r)))]
           (if (<= (+ used t) cap)
             (recur (rest rem) (+ used t) (conj included r) skipped)
             (recur (rest rem) used included (conj skipped r)))))))))

(defn check-direction-compliance
  "Validate `content` for `file-path` against all active rules' `:forbid` patterns."
  [ws file-path content]
  (let [active (rules-for-files ws [file-path])
        lines (str/split-lines (str (or content "")))
        violations (vec (for [r active
                              pat (:forbid r)
                              :let [re (re-pattern (java.util.regex.Pattern/quote pat))]
                              [idx line] (map-indexed vector lines)
                              :when (re-find re line)]
                          {:rule-id (:id r)
                           :pattern pat
                           :line (inc idx)}))]
    {:file (str file-path)
     :compliant? (empty? violations)
     :rules-checked (count active)
     :violations violations}))

(defn format-rules-report
  ([] (format-rules-report (System/getProperty "user.dir") []))
  ([ws file-paths]
   (let [all (discover-rules ws file-paths)]
     (str "📏 **Glob-Scoped Rules** (" (count all) " discovered)\n"
          (if (empty? all)
            "No repo rules found."
            (str/join "\n"
                      (map (fn [{:keys [id priority always-apply? globs forbid]}]
                             (str "• `" id "` [prio=" priority
                                  (if always-apply? " · alwaysApply" (str " · globs=" (pr-str globs)))
                                  (when (seq forbid) (str " · forbid=" (count forbid))) "]"))
                           all)))))))

(defn -main [& args]
  (let [ws (System/getProperty "user.dir")]
    (println (format-rules-report ws (vec args)))))
