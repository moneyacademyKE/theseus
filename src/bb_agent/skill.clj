(ns bb-agent.skill
  (:require [babashka.fs :as fs]
            [bb-agent.blood-skill-parse :as blood-skill]
            [bb-agent.config :as config]
            [clojure.string :as str]))

(def ^:private slug-pattern #"^[a-z0-9][a-z0-9_-]*$")

(defn- parse-globs [raw]
  (when-not (str/blank? (str (or raw "")))
    (->> (str/split (str raw) #",")
         (map str/trim)
         (remove str/blank?)
         (mapcat (fn [g]
                   (if (str/includes? g "/")
                     [g]
                     [g (str "**/" g)])))
         distinct
         vec)))

(defn- requirement-names [fields field pattern]
  (when-let [raw (get fields field)]
    (let [names (mapv str/trim (str/split raw #"," -1))]
      (when-not (every? #(re-matches pattern %) names)
        (throw (ex-info (str (name field) " must be a comma-separated list of names") {:field field})))
      (vec (distinct names)))))

(defn parse-skill-clj [raw]
  (let [match (re-find #"(?sm)\A---\r?\n(.*?)^---\r?(?:\n|\z)(.*)\z" raw)]
    (when-not match
      (throw (ex-info "SKILL.md must have opening and closing --- fences" {})))
    (let [frontmatter (second match)
          body (nth match 2)
          fields (reduce
                  (fn [result line]
                    ;; Tolerate YAML list items, nested keys, and continuations:
                    ;; only flat `key: value` lines at column 0 become fields.
                    (if-let [[_ k v] (re-matches #"([A-Za-z0-9_-]+)\s*:\s*(.*)" line)]
                      (assoc result (keyword (str/trim k)) (str/trim v))
                      result))
                  {}
                  (str/split-lines frontmatter))
          name (:name fields)
          description (:description fields)
          globs (parse-globs (:globs fields))
          bins (requirement-names fields :requires-bins #"[A-Za-z0-9][A-Za-z0-9_.+-]*")
          env (requirement-names fields :requires-env #"[A-Za-z_][A-Za-z0-9_]*")
          trust (when-let [t (some-> (:trust fields) str/trim str/lower-case not-empty)]
                  (keyword t))]
      (when (or (str/blank? name) (str/blank? description))
        (throw (ex-info "Skill name and description are required" {})))
      (when-not (re-matches slug-pattern name)
        (throw (ex-info "Invalid skill name" {:name name})))
      (cond-> {:name name :description description :body body}
        (seq globs) (assoc :globs globs)
        (or (seq bins) (seq env)) (assoc :requires (cond-> {}
                                                   (seq bins) (assoc :bins bins)
                                                   (seq env) (assoc :env env)))
        trust (assoc :trust trust)))))

(defn parse-skill [raw]
  (if (blood-skill/ffi-available?)
    (let [res (blood-skill/parse-skill raw)]
      (if (some? res) res (parse-skill-clj raw)))
    (parse-skill-clj raw)))

(defn- glob->regex [glob]
  (let [escaped (-> (str glob)
                    (str/replace "\\" "/")
                    (str/replace #"([.+^$(){}|\[\]])" "\\\\$1")
                    (str/replace "**/" "\u0001")
                    (str/replace "**" "\u0002")
                    (str/replace "*" "[^/]*")
                    (str/replace "?" "[^/]")
                    (str/replace "\u0001" "(?:.*/)?")
                    (str/replace "\u0002" ".*"))]
    (re-pattern (str "^" escaped "$"))))

(defn path-matches-glob-clj?
  "Pure-Clojure fallback: true when `path` matches `glob` (normalized with forward slashes)."
  [path glob]
  (let [norm (-> (str (or path ""))
                 (str/replace "\\" "/")
                 (str/replace #"^\./" ""))]
    (boolean (re-matches (glob->regex glob) norm))))

(defn path-matches-glob?
  "True when `path` matches `glob` (normalized with forward slashes)."
  [path glob]
  (if (blood-skill/ffi-available?)
    (let [res (blood-skill/path-matches-glob? path glob)]
      (if (some? res) res (path-matches-glob-clj? path glob)))
    (path-matches-glob-clj? path glob)))

(defn matching-skills-for-path
  "Return skills whose :globs match `path`."
  [skills path]
  (if (str/blank? (str (or path "")))
    []
    (filterv (fn [sk]
               (and (seq (:globs sk))
                    (some #(path-matches-glob? path %) (:globs sk))))
             skills)))

(defn check-skill-gate
  "Glob-triggered just-in-time skill gate: if `tool-name` mutates a file path
   matching a skill not yet in `@seen-atom`, marks the first matching skill seen
   and returns `{:skill/name ... :skill/body ...}` so the caller blocks once,
   injects the skill body, and allows the immediate retry."
  [skills seen-atom tool-name path]
  (when (and (contains? #{"write_file" "edit_file"} tool-name)
             (seq skills)
             (some? seen-atom)
             (not (str/blank? (str (or path "")))))
    (let [seen @seen-atom
          unseen (->> (matching-skills-for-path skills path)
                      (remove #(contains? seen (:name %))))]
      (when-let [sk (first unseen)]
        (swap! seen-atom conj (:name sk))
        {:skill/name (:name sk)
         :skill/body (:body sk)}))))

(def ^:private skill-file-cache
  "Bounded per-file (mtime, size) cache for parsed SKILL.md maps (ADR 0116).
   Keyed by absolute path string so multi-home tests stay 100% isolated."
  (atom {}))

(def ^:private max-skill-cache-entries 512)

(defn- read-cached-skill [^java.io.File skill-f]
  (let [p (.getPath skill-f)
        mtime (.lastModified skill-f)
        sz (.length skill-f)
        cached (get @skill-file-cache p)]
    (if (and cached (= mtime (:mtime cached)) (= sz (:size cached)))
      (let [v (:skill cached)]
        (when-not (= ::invalid v) v))
      (let [parsed (try
                     (parse-skill (slurp p))
                     (catch Exception _ ::invalid))]
        (swap! skill-file-cache
               (fn [m]
                 (let [m* (if (>= (count m) max-skill-cache-entries) {} m)]
                   (assoc m* p {:mtime mtime :size sz :skill parsed}))))
        (when-not (= ::invalid parsed) parsed)))))

(defn discover-skills [skills-dir]
  (let [root (java.io.File. (str skills-dir))]
    (if-not (.isDirectory root)
      []
      (let [children (.listFiles root)
            skills (if children
                     (into []
                           (keep (fn [^java.io.File dir]
                                   (when (.isDirectory dir)
                                     (let [sf (java.io.File. dir "SKILL.md")]
                                       (when (.isFile sf)
                                         (read-cached-skill sf))))))
                           children)
                     [])
            names (map :name skills)]
        (when-not (= (count names) (count (set names)))
          (throw (ex-info "Duplicate skill name" {:names names})))
        (vec (sort-by :name skills))))))

(defn find-skills-dirs []
  (let [h (config/home)]
    (filterv fs/directory?
             [(fs/path h "skills")
              (fs/path h "theseus" "skills")])))

(defn discover-all-skills
  ([] (discover-all-skills (find-skills-dirs)))
  ([dirs]
   (let [dirs (if (coll? dirs) dirs [dirs])
         all (mapcat (fn [d] (try (discover-skills d) (catch Exception _ []))) dirs)]
     (->> (group-by :name all)
          (map (fn [[_ sks]] (first sks)))
          (sort-by :name)
          vec))))

(defn skills-summary
  ([] (skills-summary (find-skills-dirs)))
  ([dirs]
   (let [skills (discover-all-skills dirs)]
     (when (seq skills)
       (str "\n--- Available Skills ---\n"
            "Skills — saved workflows triggered by /<name>:\n"
            (str/join "\n" (map #(str "- /" (:name %) ": " (:description %)) skills)))))))

(defn match-skills-for-context
  "Return installed skills relevant to `prompt` and `paths` (for Turn-0 auto-activation).
   Matches when either:
   - a skill's :globs matches any path in `paths`, OR
   - a skill's :name (length >= 4) appears as a file extension (.<name>) in `paths`
     or as a whole word in `prompt`."
  ([prompt paths] (match-skills-for-context (discover-all-skills) prompt paths))
  ([skills prompt paths]
   (let [p-str (str/lower-case (str (or prompt "")))
         path-strs (mapv #(str/lower-case (str %)) (or paths []))]
     (->> skills
          (filter (fn [sk]
                    (let [nm (str/lower-case (str (:name sk)))
                          ext (str "." nm)]
                      (or (and (seq (:globs sk))
                               (some (fn [p] (some #(path-matches-glob? p %) (:globs sk))) path-strs))
                          (and (>= (count nm) 4)
                               (or (some #(str/ends-with? % ext) path-strs)
                                   (boolean (re-find (re-pattern (str "(?i)(?:^|[^a-z0-9_-])"
                                                                      (java.util.regex.Pattern/quote nm)
                                                                      "(?:$|[^a-z0-9_-])"))
                                                     p-str))))))))
          (take 2)
          vec))))

(defn executable? [name] (boolean (fs/which name)))

(defn env-value [name] (System/getenv name))

(defn missing-prerequisites [{:keys [requires]}]
  (let [bins (filterv (complement executable?) (:bins requires))
        env (filterv #(str/blank? (env-value %)) (:env requires))]
    (cond-> {}
      (seq bins) (assoc :bins bins)
      (seq env) (assoc :env env))))

(defn not-ready? [e] (= :skill/not-ready (:type (ex-data e))))

(defn- assert-ready! [skill]
  (let [{:keys [bins env] :as missing} (missing-prerequisites skill)]
    (when (seq missing)
      (throw (ex-info (str "Skill /" (:name skill) " is not ready."
                           (when (seq bins)
                             (str " Missing executables on PATH: " (str/join ", " bins) "."))
                           (when (seq env)
                             (str " Unset or blank environment variables: " (str/join ", " env) ".")))
                      {:type :skill/not-ready :missing missing})))))

(defn compose-prompt [skill-or-body input]
  (when (map? skill-or-body) (assert-ready! skill-or-body))
  (let [body (if (map? skill-or-body) (:body skill-or-body) skill-or-body)]
    (if (str/blank? input)
      body
      (str body "\n\nUser input:\n" input))))

(def parse parse-skill)
(def discover discover-skills)
(def compose compose-prompt)
