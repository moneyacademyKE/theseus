(ns bb-agent.canonical-roots
  "The three roots every path resolves against, stated once per turn.

   Session audit (2026-12-08) found ~34 wasted calls from path confusion:
   `~/theseus/src` instead of `~/theseus/theseus/src`, brain files read from
   the repo instead of the data home, and invented homes like `/home/oai`.
   The cause is structural — Theseus has a data home and a checkout that are
   siblings with similar names — so the fix is to say which is which in the
   prompt, and to answer a miss with the nearest real candidate instead of a
   bare 'not found'.

   This namespace owns both halves: `roots-block` renders the prompt section,
   `nearest-candidates` turns a miss into a suggestion."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [clojure.string :as str]))

(def ^:private noise-dirs
  "Directories whose contents never answer a path question and can be large
   enough to make a hint slow."
  #{"node_modules" ".git" "target" ".venv" "venv" "__pycache__" ".next"
    "dist" "build" ".cpcache" ".shadow-cljs" "vendor" "Pods" ".gradle"})

(def ^:private autofs-roots
  "Directory prefixes whose LISTING can block indefinitely on macOS autofs.

   Proven 2026-12-08: `(fs/list-dir \"/home\")` never returns — /home exists
   (autofs mount point) but has no readable contents, and the automounter
   waits instead of failing. A path hint runs on every file-not-found, so a
   listing there hung the whole tool call for the full bash ceiling. Hints
   may stat a path; they must never enumerate one of these."
  ["/home" "/net" "/Network" "/Volumes" "/automount"])

(defn- norm [p]
  (try (str (fs/canonicalize (fs/path (str p))))
       (catch Exception _ (str p))))

(defn roots
  "The three canonical roots for `cwd` (the session's working directory).

   When `cwd` is not inside a checkout, the checkout that sits beside the data
   home is named anyway: that is precisely the confusion this block exists to
   remove."
  [cwd]
  (let [home (str (config/home))
        start (or (not-empty (str cwd)) (System/getProperty "user.dir"))
        git-root (loop [p (fs/path (str start))]
                   (cond
                     (nil? p) nil
                     (fs/exists? (fs/path p ".git")) (str p)
                     :else (recur (fs/parent p))))
        sibling-checkout (let [alt (fs/path home (str (fs/file-name (fs/path home))))]
                           (when (fs/exists? (fs/path alt ".git")) (str alt)))]
    {:repo-root (or git-root sibling-checkout (str start))
     :data-home home
     :brain (str (fs/path home "brain"))}))

(defn roots-block
  "Prompt section naming the roots, or nil when they cannot be resolved.

   Silent when the data home and the repo root are the same directory: then
   there is nothing to confuse."
  [cwd]
  (let [{:keys [repo-root data-home brain]} (roots cwd)]
    (when (and repo-root data-home (not= (norm repo-root) (norm data-home)))
      (str "## CANONICAL ROOTS (harness)\n"
           "- repo root: " repo-root "  <- the checkout; source paths resolve here\n"
           "- data home: " data-home "  <- state, sessions, logs; NOT a checkout\n"
           "- brain: " brain "\n"
           "A path like `src/foo.clj` means " repo-root "/src/foo.clj. "
           "Never prepend the data home to a repo-relative path, and never assume "
           "a repo exists under the data home."))))

(defn- has-glob-chars? [s]
  (boolean (re-find #"[*?\[\]{}]" (str s))))

(defn- strip-data-volume
  "macOS firmlinks: `/home` canonicalizes to `/System/Volumes/Data/home`, so a
   prefix test against the literal root silently fails. Strip the volume prefix
   before comparing."
  [s]
  (str/replace (str s) #"^/System/Volumes/Data" ""))

(defn- autofs-path?
  "True when `p` is (or is under) a directory whose LISTING blocks.

   Checked on both the raw path and its canonical form: the first version of
   this guard compared only the raw string, and because `norm` had already
   rewritten `/home` to `/System/Volumes/Data/home` the test never matched —
   the guard was present and did nothing."
  [p]
  (let [candidates [(str p) (strip-data-volume (norm p))]]
    (boolean
     (some (fn [c]
             (some #(or (= c %) (str/starts-with? c (str % "/")))
                   autofs-roots))
           candidates))))

(defn- listable-dir?
  "True when `dir` is a directory safe to enumerate: not under an autofs
   root, and not a mount point whose listing blocks (see autofs-roots)."
  [dir]
  (and (not (autofs-path? dir))
       (fs/directory? dir)))

(defn- fold-sep [s]
  (-> (str (or s ""))
      str/lower-case
      (str/replace #"[_-]+" "-")))

(defn- stem-of [fname]
  (str/replace (str/lower-case (str (or fname ""))) #"\.[^.]+$" ""))

(defn edit-distance
  "Pure Levenshtein edit distance between two short strings."
  [a b]
  (let [a (str a) b (str b)
        la (count a) lb (count b)]
    (cond
      (zero? la) lb
      (zero? lb) la
      (= a b) 0
      :else
      (loop [i 1
             prev (vec (range (inc lb)))]
        (if (> i la)
          (peek prev)
          (let [ca (.charAt a (dec i))
                cur (loop [j 1 acc [i]]
                      (if (> j lb)
                        acc
                        (let [cost (if (= ca (.charAt b (dec j))) 0 1)
                              d (min (inc (nth prev j))
                                     (inc (peek acc))
                                     (+ (nth prev (dec j)) cost))]
                          (recur (inc j) (conj acc d)))))]
            (recur (inc i) cur)))))))

(defn- match-score
  "Lower is better; nil means not a plausible match for `target-base`."
  [target-base cand-name]
  (let [tb (str/lower-case (str target-base))
        cn (str/lower-case (str cand-name))
        ts (fold-sep (stem-of tb))
        cs (fold-sep (stem-of cn))
        max-d (if (>= (count ts) 4) (min 2 (quot (count ts) 3)) 0)]
    (cond
      (= tb cn) [0 0 cn]
      (= (fold-sep tb) (fold-sep cn)) [0 1 cn]
      (= ts cs) [0 2 cn]
      (and (pos? max-d) (<= (Math/abs (- (count ts) (count cs))) max-d))
      (let [d (edit-distance ts cs)]
        (when (<= d max-d)
          [d (if (= (fs/extension tb) (fs/extension cn)) 0 1) cn]))
      :else nil)))

(defn- sibling-candidates
  "Names in `dir` that plausibly mean the same file as `base`: exact/case-folded,
   Clojure hyphen↔underscore folded, different extension, or bounded Levenshtein typo."
  [dir base limit]
  (when (listable-dir? dir)
    (->> (fs/list-dir dir)
         (remove #(contains? noise-dirs (str (fs/file-name %))))
         (keep (fn [p]
                 (when-let [sc (match-score base (str (fs/file-name p)))]
                   [sc (str p)])))
         (sort-by first)
         (take limit)
         (mapv second))))

(defn- repo-fallback-candidates
  "Bounded BFS under `root` (`max-depth 5`, `max-entries 2000`) used ONLY when
   direct/swap/sibling lookups find nothing — catches wrong-subdirectory misses
   like `src/bb_agent/file_io.clj` -> `src/bb_agent/tool/file_io.clj`."
  [root base limit]
  (when (and root base (not (has-glob-chars? base)) (listable-dir? root))
    (let [root-path (fs/path (str root))]
      (loop [queue (conj clojure.lang.PersistentQueue/EMPTY [root-path 0])
             visited 0
             matches []]
        (if (or (empty? queue) (>= visited 2000))
          (->> matches
               (sort-by first)
               (take limit)
               (mapv second))
          (let [[dir depth] (peek queue)
                q1 (pop queue)]
            (if (> depth 5)
              (recur q1 visited matches)
              (let [entries (try (vec (fs/list-dir dir)) (catch Exception _ []))
                    next-visited (+ visited (count entries))
                    [q2 matches2]
                    (reduce (fn [[q m] p]
                              (let [nm (str (fs/file-name p))]
                                (cond
                                  (contains? noise-dirs nm) [q m]
                                  (fs/directory? p)
                                  [(if (and (< depth 5) (not (autofs-path? p)))
                                     (conj q [p (inc depth)])
                                     q)
                                   m]
                                  :else
                                  (if-let [sc (match-score base nm)]
                                    [q (conj m [sc (str p)])]
                                    [q m]))))
                            [q1 matches]
                            entries)]
                (recur q2 next-visited matches2)))))))))

(defn- data-home-swap
  "Theseus' own trap: `~/theseus/src/x` when the file is at
   `~/theseus/theseus/src/x`. The checkout is a same-named child of the data
   home, so re-rooting the relative path there is the correction."
  [p]
  (let [home (norm (config/home))
        full (norm p)
        prefix (str home "/")]
    (when (str/starts-with? full prefix)
      (let [rel (subs full (count prefix))
            alt (fs/path home (str (fs/file-name (fs/path home))) rel)]
        (when (fs/exists? alt)
          [(str alt)])))))

(defn- invented-home-swap
  "A home root that never existed, with a real relative path under it.

   Session audit (2026-12-08): the model invented four different usernames
   (`/Users/design`, `/Users/moyi`, `/Users/mohammed`, `/home/oai`). None is a
   typo the sibling scan can repair, because the ancestor that exists is the
   home root itself, whose listing is either enormous or an autofs hang. The
   correction is structural: drop the invented root, keep the remainder, and
   re-root it on the real home.

   No stat is taken on the invented root itself — for `/home/*` that is an
   autofs mount point and statting a child of it is the exact call that hung
   the hint (see `autofs-roots`)."
  [p]
  (let [home (str (config/home))
        user-home (System/getProperty "user.home")
        parts (mapv str (fs/components (str p)))]
    (when (>= (count parts) 3)
      (let [root* (str/lower-case (first parts))
            name* (second parts)
            real-user (str (fs/file-name (fs/path user-home)))
            invented-user? (and (= "users" root*) (not= name* real-user))
            autofs-home? (= "home" root*)]
        (when (or invented-user? autofs-home?)
          (let [rel (str/join "/" (drop 2 parts))
                alt (fs/path home rel)]
            (when (fs/exists? alt)
              [(str alt)])))))))

(defn nearest-candidates
  "Up to `limit` existing paths that `p` most likely meant.

   Cheap by construction: prefix correction, then a listing of the nearest
   existing ancestor. No recursive walk, so a miss never costs a scan."
  ([p] (nearest-candidates p 5))
  ([p limit]
   (let [p (str p)
         full (fs/path p)]
     (when-not (fs/exists? full)
       (let [base (fs/file-name full)
             anc (loop [a (fs/parent full)]
                   (cond (nil? a) nil
                         (fs/exists? a) a
                         :else (recur (fs/parent a))))
             from-swap (data-home-swap p)
             from-home (invented-home-swap p)
             from-siblings (when (and anc base (not (has-glob-chars? base)))
                             (sibling-candidates anc base limit))
             from-ancestor (when (and anc (fs/directory? anc))
                             (let [direct (fs/path anc base)]
                               (when (fs/exists? direct) [(str direct)])))
             direct-hits (->> (concat from-swap from-home from-ancestor from-siblings)
                              (remove nil?)
                              (remove str/blank?)
                              (distinct)
                              (take limit)
                              (vec))
             from-repo (when (and (empty? direct-hits) base (not (has-glob-chars? base))
                                  (not (autofs-path? p)))
                         (repo-fallback-candidates (:repo-root (roots (str (or anc (System/getProperty "user.dir")))))
                                                   base limit))]
         (not-empty (if (seq direct-hits) direct-hits (vec (take limit from-repo)))))))))
