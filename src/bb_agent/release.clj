(ns bb-agent.release
  "Changelog-driven release cutting (V6, bk-5e88). The contract: a clean
   tree and a `## Unreleased` section in CHANGELOG.md; `bb release vX.Y.Z`
   promotes Unreleased to a dated section, bumps version.clj, commits and
   tags. Pushing is a separate, explicit `git push` — cutting a release is
   reversible, publishing one isn't."
  (:refer-clojure :exclude [run!])
  (:require [babashka.process :as p]
            [bb-agent.commit-gate :as cg]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(defn git!
  "One git command; trimmed stdout. continue?=true tolerates failure."
  ([args] (git! true args))
  ([continue? args]
   (let [res (apply p/shell (cond-> {:out :string :err :string}
                              continue? (assoc :continue true))
                    "git" args)]
     (str/trim (str (:out res))))))

(defn clean-tree? []
  (str/blank? (git! true ["status" "--porcelain"])))

(def ^:private unreleased-heading
  ;; A real heading line: anchored at line start and running to end of line, so
  ;; prose or an inline code span that mentions it can never be promoted.
  ;; (Incident: the v2.130.0 release rewrote a backticked example at
  ;; CHANGELOG.md:4678 and left the changelog with no heading for its own version.)
  #"(?m)^## Unreleased *$")

(defn unreleased?
  "True when the changelog actually carries an Unreleased section heading."
  [changelog]
  (boolean (re-find unreleased-heading changelog)))

(defn promote-changelog
  "Unreleased → dated section. Returns the new changelog, or nil when
   there's no Unreleased section (a release without notes is a lie)."
  [changelog version today]
  (when (unreleased? changelog)
    (str/replace-first changelog unreleased-heading
                       (str "## " version " - " today))))

(defn current-version []
  (-> (slurp (io/file "src" "bb_agent" "version.clj"))
      (str/replace #"(?s).*\"([^\"]+)\".*" "$1")))

(defn bump-version-file! [version]
  (spit (io/file "src" "bb_agent" "version.clj")
        (str "(ns bb-agent.version\n"
             "  \"Single source of truth for the running Theseus release. Printed at\n"
             "  poller boot (bk-173e) so 'what version is running' is answered by the\n"
             "  log, not by ps and prayer. Bump together with the git tag.\")\n"
             "(def v \"" version "\")\n")))

(def ^:private usage-note
  "Usage: bb release vX.Y.Z (--bead <id> | --non-fix) [--dry-run]")

(defn parse-release-flags
  "The release flags: --bead <id>, --non-fix, --dry-run. Returns
   {:bead .. :non-fix? .. :dry-run? .. :error ..}. A malformed flag is an
   error, because a release that guesses at its own flags commits a message
   the hook then vetoes."
  [flags]
  (loop [xs (vec flags) acc {}]
    (if (empty? xs)
      acc
      (let [x (first xs) more (rest xs)]
        (cond
          (= x "--dry-run") (recur more (assoc acc :dry-run? true))
          (= x "--non-fix") (recur more (assoc acc :non-fix? true))
          (= x "--bead") (if (and (seq more) (not (str/starts-with? (first more) "--")))
                           (recur (rest more) (assoc acc :bead (first more)))
                           (assoc acc :error "--bead needs a bead id"))
          :else (recur more (assoc acc :error (str "unknown flag " x))))))))

(defn release-message
  "The exact commit message a release would carry. Pure."
  [version {:keys [bead non-fix?]}]
  (str "release " version
       (when bead (str " (" bead ")"))
       (when non-fix? "\n\nCommit-Gate-Opt-Out: non-fix")))

(defn tag-message
  "The exact annotated-tag message a release would carry. The opt-out
   trailer is a commit-message concern, so it stays out of the tag."
  [version {:keys [bead]}]
  (str "release " version (when bead (str " (" bead ")"))))

(defn known-bead?
  "True when the id names a bead in the ledger."
  [beads id]
  (contains? beads (str id)))

(defn resolve-release
  "Decide the release message from the flags and the ledger, touching no
   disk. Returns {:message .. :tag-message .. :error ..}: an unknown bead
   id, a malformed flag, or neither --bead nor --non-fix is an error, never
   a message the hook will veto."
  [version flags beads]
  (let [{:keys [bead non-fix? dry-run? error]} (parse-release-flags flags)]
    (cond
      error
      {:error error}

      (and bead (not (known-bead? beads bead)))
      {:error (str "unknown bead id " bead " — no such bead in " cg/ledger-path)}

      (and bead non-fix?)
      {:error (str usage-note " — --bead and --non-fix are mutually exclusive")}

      (and (not bead) (not non-fix?))
      {:error usage-note}

      :else
      {:message (release-message version {:bead bead :non-fix? non-fix?})
       :tag-message (tag-message version {:bead bead})
       :bead bead
       :non-fix? (boolean non-fix?)
       :dry-run? (boolean dry-run?)})))

(defn plan
  "The dry-run view: what WOULD happen, including the exact message the
   release would commit. Pure-ish (reads git, writes nothing)."
  ([version] (plan version nil))
  ([version resolved]
   [(str "version:      " (current-version) " → " version)
    (str "clean tree:   " (if (clean-tree?) "yes" "NO — commit or stash first"))
    (str "changelog:    " (if (unreleased? (slurp "CHANGELOG.md"))
                           "## Unreleased present — will be dated"
                           "NO ## Unreleased section — refusing"))
    (str "message:      " (or (:message resolved) "(none — refused)"))
    (str "tag message:  " (or (:tag-message resolved) "(none — refused)"))
    "git:          promote changelog + bump version → commit → tag"]))

(defn run! [args]
  (let [[version & flags] args
        today (str (java.time.LocalDate/now))
        beads (cg/beads-index (cg/read-ledger cg/ledger-path))
        resolved (resolve-release version flags beads)]
    (cond
      (or (str/blank? version) (str/starts-with? version "--"))
      (do (println usage-note) (System/exit 1))

      (not (str/starts-with? version "v"))
      (do (println "Version must start with 'v' (e.g. v1.0.0)") (System/exit 1))

      (:error resolved)
      (do (println (str "🚫 " (:error resolved))) (System/exit 1))

      (:dry-run? resolved)
      (do (println (str "🔎 dry run — release plan for " version))
          (doseq [line (plan version resolved)] (println "  " line)))

      :else
      (do
        (when-not (clean-tree?)
          (println "🚫 tree is dirty — commit or stash first")
          (System/exit 1))
        (let [changelog (slurp "CHANGELOG.md")]
          (if-let [promoted (promote-changelog changelog version today)]
            (do (spit "CHANGELOG.md" promoted)
                (bump-version-file! version)
                (git! false ["add" "CHANGELOG.md" "src/bb_agent/version.clj"])
                (git! false ["commit" "-q" "-m" (:message resolved)])
                (git! false ["tag" "-a" version "-m" (:tag-message resolved)])
                (println (str "🏷  " version " cut — changelog dated, version bumped, tag created."))
                (println "Push when ready: git push origin main --follow-tags"))
            (do (println "🚫 CHANGELOG.md has no ## Unreleased section — write the notes first.")
                (System/exit 1))))))))
