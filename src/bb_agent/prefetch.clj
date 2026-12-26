(ns bb-agent.prefetch
  "Turn-0 deterministic context prefetcher (ADRs 0141, 0273, 0274).
   Before round 1 of a turn, extracts file paths, directory mentions (`src/`),
   qualified Clojure symbols (`ns/var`), namespaces (`foo.bar`), and uppercase
   code markers (`SEC-TODO`, `PERF-TODO`, `FIXME`) from `prompt`, then uses
   `bb-agent.code-graph` (impact/callers + transitive require BFS) and fast
   marker scans to pinpoint the exact relevant files even in 200+ file repos —
   with zero tool calls and zero overhead on ordinary chat."
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [bb-agent.tool.path :as tool-path]
            [clojure.string :as str]))

(def ^:private max-prefetch-files 14)
(def ^:private max-lines-per-file 180)
(def ^:private max-block-chars 24000)

(def ^:private path-token-re
  #"(?:^|[\s`\"'(\[,])([A-Za-z0-9_./-]+\.(?:clj|cljs|cljc|edn|md|rs|toml|sh|js|ts|css|html|json|txt|gleam|blood))(?=$|[\s`\"')\].,:;?!])")

(def ^:private dir-token-re
  #"(?:^|[\s`\"'(\[,])((?:src|test|scripts|docs|modules|web)(?:/[A-Za-z0-9_.-]+)*/)(?=$|[\s`\"')\].,:;?!])")

(def ^:private qualified-sym-re
  #"(?:^|[\s`\"'(\[,])([a-z][a-z0-9_-]*(?:\.[a-z][a-z0-9_-]*)+/[A-Za-z0-9_*!?<>+.-]+)(?=$|[\s`\"')\].,:;?!])")

(def ^:private ns-token-re
  #"(?:^|[\s`\"'(\[,])([a-z][a-z0-9_-]*(?:\.[a-z][a-z0-9_-]*)+)(?:/[A-Za-z0-9_*!?<>+.-]+)?(?=$|[\s`\"')\].,:;?!])")

(def ^:private marker-token-re
  #"\b((?:[A-Z]{2,8}-)?(?:TODO|FIXME|HACK|XXX))\b")

(def ^:private text-exts #{"clj" "cljs" "cljc" "edn" "md" "rs" "toml" "sh" "js" "ts" "json" "txt" "gleam" "blood"})

(defn- safe-readable-file? [p]
  (and (fs/regular-file? p)
       (not (tool-path/protected-secret-path? p))
       (not (tool-path/binary-file? p))))

(defn- rel-from-base [base p]
  (str (fs/relativize (fs/path base) p)))

(defn- collect-dir-files [base dir-rel]
  (let [d (fs/path base dir-rel)]
    (when (fs/directory? d)
      (->> (file-seq (java.io.File. (str d)))
           (map #(fs/path (.getPath ^java.io.File %)))
           (filter (fn [p]
                     (and (safe-readable-file? p)
                          (contains? text-exts (str/lower-case (str (or (fs/extension p) ""))))
                          (not (str/includes? (str p) "/.git/"))
                          (not (str/includes? (str p) "/node_modules/")))))
           (sort-by str)
           (map #(rel-from-base base %))
           vec))))

(defn- ns->candidate-paths [ns-str]
  (let [rel (str (str/replace (str/replace ns-str "." "/") "-" "_") ".clj")]
    [(str "src/" rel) (str "test/" rel)]))

(defn- extract-markers [prompt]
  (->> (re-seq marker-token-re (str (or prompt "")))
       (map second)
       distinct
       (take 4)
       vec))

(defn- find-marker-files [base markers]
  (when (seq markers)
    (let [files (collect-dir-files base "src")
          hits (->> files
                    (filter (fn [rel]
                              (let [s (try (slurp (str (fs/path base rel))) (catch Exception _e ""))]
                                (some #(str/includes? s %) markers))))
                    vec)]
      {:total-scanned (count files)
       :markers markers
       :paths (vec (take max-prefetch-files hits))
       :exhaustive? (<= (count hits) max-prefetch-files)})))

(defn- resolve-graph-impact [base qsyms]
  (when (seq qsyms)
    (try
      (when-let [q-fn (requiring-resolve 'bb-agent.code-graph/query)]
        (let [blocks (volatile! [])
              paths (volatile! [])]
          (doseq [sym (take 3 qsyms)]
            (let [r (q-fn base {:graph_op "impact" :query sym :budget_chars 2400})]
              (when (= :ok (:status r))
                (let [out (str (or (:output r) ""))]
                  (when-not (str/blank? out)
                    (vswap! blocks conj (str "### CodeGraph impact: `" sym "`\n" out))
                    (doseq [[_ fp] (re-seq #"\s((?:src|test)/[A-Za-z0-9_./-]+\.clj):\d+" out)]
                      (vswap! paths conj fp)))))))
          {:blocks @blocks :paths (vec (distinct @paths))}))
      (catch Exception e
        (binding [*out* *err*]
          (println "[prefetch] codegraph impact skipped:" (.getMessage e)))
        nil))))

(defn- extract-requires-from-file [base rel]
  (try
    (let [s (slurp (str (fs/path base rel)))]
      (->> (re-seq #"\[([a-z][a-z0-9_-]*(?:\.[a-z][a-z0-9_-]*)+)\b" s)
           (map second)
           distinct
           vec))
    (catch Exception _e [])))

(defn- transitive-local-deps
  "BFS up to 5 hops along Clojure `:require` edges starting from `seed-paths`
   to locate deep dependency chains in large repos without scanning decoys."
  [base seed-paths max-files]
  (loop [queue (vec (filter #(str/ends-with? % ".clj") seed-paths))
         seen (set queue)
         acc []]
    (if (or (empty? queue) (>= (count acc) max-files))
      acc
      (let [cur (first queue)
            reqs (extract-requires-from-file base cur)
            next-files (->> reqs
                            (mapcat ns->candidate-paths)
                            (filter #(and (not (contains? seen %))
                                          (safe-readable-file? (fs/path base %))))
                            distinct
                            vec)]
        (recur (into (subvec queue 1) next-files)
               (into seen next-files)
               (into acc next-files))))))

(defn extract-prompt-paths
  "Extract up to `max-prefetch-files` existing, non-secret file paths referenced
   directly, via qualified symbols (CodeGraph impact), via namespaces/dirs, via
   transitive `:require` deps, or via uppercase markers (`SEC-TODO`, `FIXME`)."
  [prompt cwd]
  (when (and (string? prompt) (not (str/blank? prompt)))
    (let [base (or (when (and (string? cwd) (not (str/blank? cwd))) cwd)
                   (System/getProperty "user.dir"))
          direct (->> (re-seq path-token-re prompt)
                      (map second)
                      (remove #(or (str/starts-with? % "http") (str/includes? % ".."))))
          qsyms (->> (re-seq qualified-sym-re prompt) (map second) distinct vec)
          from-ns (->> (re-seq ns-token-re prompt)
                       (map second)
                       (mapcat ns->candidate-paths))
          explicit (->> (concat direct from-ns)
                        distinct
                        (filter (fn [raw]
                                  (let [p (if (fs/absolute? raw) (fs/path raw) (fs/path base raw))]
                                    (safe-readable-file? p))))
                        vec)
          impact-paths (:paths (resolve-graph-impact base qsyms))
          marker-paths (:paths (find-marker-files base (extract-markers prompt)))
          dep-paths (when (seq explicit)
                      (transitive-local-deps base explicit 10))
          from-dirs (->> (re-seq dir-token-re prompt)
                         (map second)
                         distinct
                         (mapcat (fn [d]
                                   (let [fs* (collect-dir-files base d)]
                                     (when (<= (count fs*) 16) fs*)))))
          small-repo-files (when (and (or (seq explicit) (seq from-dirs))
                                      (fs/directory? (fs/path base "src")))
                             (let [src-fs (collect-dir-files base "src")
                                   test-fs (take 4 (collect-dir-files base "test"))]
                               (when (<= (count src-fs) 12)
                                 (concat src-fs test-fs))))
          blood-siblings (when (fs/regular-file? (fs/path base "package.blood"))
                           (->> (fs/list-dir base)
                                (filter #(and (fs/regular-file? %)
                                              (str/ends-with? (str %) ".blood")
                                              (not= "package.blood" (str (fs/file-name %)))))
                                (sort-by str)
                                (map #(str (fs/file-name %)))
                                (take 8)
                                vec))]
      (->> (concat explicit impact-paths marker-paths dep-paths from-dirs small-repo-files blood-siblings)
           distinct
           (take max-prefetch-files)
           vec))))

(defn- workspace-tree [base]
  (let [src-fs (collect-dir-files base "src")
        test-fs (collect-dir-files base "test")
        total (+ (count src-fs) (count test-fs))]
    (cond
      (zero? total) nil
      (<= total 36)
      (str "### Workspace files (" total ")\n"
           (str/join ", " (concat src-fs test-fs)))
      :else
      (str "### Workspace scale: " (count src-fs) " source files, " (count test-fs) " test files"))))

(defn- git-short-status [cwd]
  (when (and cwd (fs/exists? (fs/path cwd ".git")))
    (try
      (let [{:keys [exit out]}
            (proc/shell {:dir cwd :out :string :err :string :continue true}
                        "git" "status" "--short" "--branch")]
        (when (zero? (long (or exit 1)))
          (let [lines (take 15 (remove str/blank? (str/split-lines (str out))))]
            (when (seq lines)
              (str "### git status\n" (str/join "\n" lines))))))
      (catch Exception e
        (binding [*out* *err*]
          (println (str "prefetch git status skipped: " (.getMessage e))))
        nil))))

(defn- preview-file [cwd raw]
  (let [p (if (fs/absolute? raw) (fs/path raw) (fs/path cwd raw))]
    (try
      (let [lines (str/split-lines (slurp (str p)))
            total (count lines)
            shown (take max-lines-per-file lines)
            body (str/join "\n" shown)]
        (str "### " raw " (" (count shown) "/" total " lines)\n" body))
      (catch Exception e
        (binding [*out* *err*]
          (println (str "prefetch read skipped for " raw ": " (.getMessage e))))
        nil))))

(defn- codegraph-prefetch-hint [base paths]
  (let [clj-paths (filterv #(str/ends-with? (str %) ".clj") paths)]
    (when (seq clj-paths)
      (try
        (when-let [idx-fn (requiring-resolve 'bb-agent.code-graph/index)]
          (when-let [rec-fn (requiring-resolve 'bb-agent.code-graph/recommendations)]
            (let [g (idx-fn base)
                  ids (->> (:defs g)
                           (keep (fn [[id d]]
                                   (when (some #(str/ends-with? (str (:file d)) (str %)) clj-paths)
                                     id)))
                           (take 24)
                           vec)
                  tests (when (seq ids) (->> (rec-fn g ids) (map :file) distinct (take 5) vec))]
              (when (seq tests)
                (str "### CodeGraph affected tests (Turn-0)\n"
                     (str/join "\n" (map #(str "- " %) tests)))))))
        (catch Exception e
          (binding [*out* *err*]
            (println "[prefetch] codegraph hint skipped:" (.getMessage e)))
          nil)))))

(defn- bb-test-runner-hint [base]
  (cond
    (fs/regular-file? (fs/path base "package.blood"))
    (str "### Blood v0.0.23 Rules (AUTO-VERIFIED: `write_file` & `edit_file` on `.blood` files AUTOMATICALLY run `blood test` and return compiler diagnostics inline!)\n"
         "- **NEVER run `shell`** for `blood test`, `blood check`, `blood guide`, `ls`, or grepping `~/.blood` — just call `write_file` once (and `edit_file` only if `:verify` reports an error), then STOP when `:verify.ok?` is true!\n"
         "- Header: `namespace <pkg>` (matches `package.blood`). Sibling `.blood` files share the namespace — NO `import`/`use` needed for siblings.\n"
         "- Visibility: `pub` exported, `priv` hidden (never bare items). No trailing `;`. Comments: `//` only (NO `/* */`).\n"
         "- Locals: `let x: u64 = 0` (mutable by default! NEVER write `let mut`!). Loops: `while i < n { ... i += 1 }` or `for i in 0..n`.\n"
         "- Types: `@derive(Copy, Eq) pub struct S { pub x: i64 }` | `@derive(Eq) pub enum E { A(i64) B { k: str } }` (keywords `requires`/`region`/`recur` forbidden as field names!).\n"
         "- Methods: `pub fn Stack.push(mut s: Stack, move x: Item) { s.items.push(move x) }` (NO `impl` blocks, NO `&self`, NO capturing closures stored in structs — store data/tags instead!).\n"
         "- Ownership: params borrow by default; returning a borrowed field/param needs `.clone()` (or `move p: T`). Pass `mut x`/`move x` at call sites; dot-calls auto-mut (`v.push(move x)`).\n"
         "- Option/Errors: `.Some(v)` / `.None` (NEVER `Option::Some`), `if o is .Some(v)`, `fn f() -> T fails { Err }`, `fail Err { ... }`, `try { f()? } catch { Err { .. } => fb }`.\n"
         "- Bytes/Strings/Vecs: `s.len()`, `s.byte(i)` -> `u8` (`40u8`='(', `41u8`=')', `34u8`='\"', `59u8`=';', `92u8`='\\\\', `32u8`=' ', `10u8`='\\n', `13u8`='\\r', `9u8`='\\t', `39u8`='\\''), build strings with `let buf = std.bytes.Bytes.new(); buf.push_byte(b); buf.to_str() catch { std.Malformed { .. } => \"\" }` or `\"$a $b\"` (NEVER `+` on `str`), `Vec.new<T>()`, `v.len()`, `v[i]`, `v.pop() fails { NotFound }`.\n"
         "- Concrete working pattern:\n"
         "  ```blood\n"
         "  namespace bloodunison\n"
         "  @derive(Eq) pub enum MyErr { Bad(str) }\n"
         "  pub fn describe_err(e: MyErr) -> str {\n"
         "      match e { MyErr.Bad(m) => \"bad: $m\" }\n"
         "  }\n"
         "  test \"works\" { assert describe_err(MyErr.Bad(\"x\")) == \"bad: x\" }\n"
         "  ```")

    (fs/regular-file? (fs/path base "bb.edn"))
    "### Babashka test idiom (pass directly as `edit_file` `:verify_cmd` — zero extra `shell` calls):\n`bb -cp src:test -e '(require (quote [clojure.test :as t]) (quote [<test-ns>])) (let [r (t/run-tests (quote <test-ns>))] (when (or (pos? (:fail r)) (pos? (:error r))) (System/exit 1)))'`"))

(defn prefetch-block
  "Build a bounded Turn-0 prefetch block using CodeGraph impact, transitive
   require chains, marker scans, and explicit file mentions — or nil when
   nothing in the workspace is referenced (zero overhead on ordinary chat)."
  [prompt cwd]
  (let [base (or (when (and (string? cwd) (not (str/blank? cwd))) cwd)
                 (System/getProperty "user.dir"))
        qsyms (->> (re-seq qualified-sym-re (str (or prompt ""))) (map second) distinct vec)
        impact (resolve-graph-impact base qsyms)
        marker-res (find-marker-files base (extract-markers prompt))
        marker-note (when (and marker-res (:exhaustive? marker-res))
                      (str "### Exhaustive marker scan (" (str/join ", " (:markers marker-res))
                           "): scanned ALL " (:total-scanned marker-res)
                           " files in src/ and found EXACTLY " (count (:paths marker-res))
                           " matching file(s) shown below — NO other files match (do NOT run `search`)."))
        paths (extract-prompt-paths prompt base)]
    (when (or (seq paths) (seq (:blocks impact)))
      (let [parts (keep identity
                        (concat [(git-short-status base)
                                 (workspace-tree base)
                                 (bb-test-runner-hint base)
                                 marker-note]
                                (:blocks impact)
                                [(codegraph-prefetch-hint base paths)]
                                (map #(preview-file base %) paths)))
            raw (str "## TURN-0 PREFETCH (COMPLETE ground truth as of Turn 0 — do NOT run read_file/ls/shell to re-read files shown in full below)\n\n"
                     (str/join "\n\n" parts))]
        (if (> (count raw) max-block-chars)
          (str (subs raw 0 max-block-chars) "\n…[prefetch truncated]")
          raw)))))
