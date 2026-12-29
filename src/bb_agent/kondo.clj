(ns bb-agent.kondo
  "One source of truth for locating the `clj-kondo` binary.

  Every gate that shells clj-kondo — the post-edit sensor loop, edit-time
  buffer lint, graph analysis, graph cache identity and both bb.edn tasks —
  used to carry its own copy of the same `../.tools/bin/clj-kondo` guess.
  That guess is only right when the cwd's parent is the repo root, so from a
  git worktree (`<repo>/.worktree/<name>`) it silently missed and the graph
  suites died with `IOException: Cannot run program \"clj-kondo\"`: twenty-one
  phantom reds whose cause was a path, not a bug.

  `locate` is the decision (pure, all IO injected), `bin` is the process-wide
  cached answer, and `bin!` refuses with an error that names the search rather
  than letting a bare program name reach the shell."
  (:require [babashka.fs :as fs]))

(def ^:private default-app-dirs
  ["/opt/homebrew/bin/clj-kondo" "/usr/local/bin/clj-kondo"])

(def ^:private max-ancestor-depth 12)

(def searched-description
  "KONDO_BIN, PATH, <ancestor>/.tools/bin/clj-kondo (walking up from the cwd), /opt/homebrew/bin, /usr/local/bin")

(defn- ancestor-dirs [cwd]
  (->> (iterate #(some-> ^java.nio.file.Path % fs/parent) cwd)
       (take-while some?)
       (take max-ancestor-depth)))

(defn- tools-candidates
  "Existing `<ancestor>/.tools/bin/clj-kondo[.exe]`, nearest ancestor first.
  The walk is the worktree fix: `.tools` lives at the repo root, never inside
  `.worktree/<name>`."
  [cwd exists?]
  (for [d (ancestor-dirs cwd)
        f ["clj-kondo" "clj-kondo.exe"]
        :let [p (str (fs/path d ".tools" "bin" f))]
        :when (exists? p)]
    p))

(defn locate
  "Pure: first usable clj-kondo path, or nil.

  Order: KONDO_BIN, PATH hit, `<ancestor>/.tools/bin`, package locations.
  `exists?` is injected so the decision is testable without touching PATH."
  [{:keys [kondo-bin path-bin cwd exists? app-dirs]}]
  (let [exists? (or exists? fs/executable?)
        app-dirs (or app-dirs default-app-dirs)
        cwd (or cwd (fs/cwd))]
    (->> (concat (when kondo-bin [kondo-bin])
                 (when path-bin [path-bin])
                 (tools-candidates cwd exists?)
                 app-dirs)
         (filter #(and % (exists? %)))
         first)))

(def ^:private cache (atom nil))

(defn bin
  "Process-cached clj-kondo path, or nil. Only a hit is cached: a miss stays
  re-probeable, so a binary installed mid-process is still found instead of
  pinning nil for the life of the JVM."
  []
  (or @cache
      (when-let [found (locate {:kondo-bin (System/getenv "KONDO_BIN")
                                :path-bin (some-> (fs/which "clj-kondo") str)
                                :cwd (fs/cwd)})]
        (reset! cache found))))

(defn reset-cache!
  "Drop the cached hit (tests, and any caller that has just installed one)."
  []
  (reset! cache nil))

(defn bin!
  "clj-kondo path, or a refusal that names the search. Use this instead of
  shelling the bare program name: a missing tool then reads as a missing tool."
  []
  (or (bin)
      (throw (ex-info (str "clj-kondo not found (searched " searched-description "). "
                           "Install it (`brew install borkdude/brew/clj-kondo`) "
                           "or point KONDO_BIN at the binary.")
                      {:searched searched-description :cwd (str (fs/cwd))}))))
