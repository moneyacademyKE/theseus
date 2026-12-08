(ns bb-agent.brain-verify
  "Fail-closed anchor verification gate for writes to `<home>/brain/*.md`
   (ported from OpenCrabs `safety/brain_verify.toml`, ADR 0117).
   Prevents autonomous or RSI edits from stripping H1 titles or `Owns:`
   ownership headers from brain identity and knowledge pages."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [clojure.string :as str]))

(def ^:private exempt-names
  #{"improvements.md" "wins.md"})

(defn- norm-path [p]
  (try
    (str (fs/canonicalize (fs/absolutize p)))
    (catch Exception _
      (str (fs/absolutize p)))))

(defn brain-markdown-path?
  "True when `path` is a governed `.md` file under `<home>/brain/`
   (excluding append-only ledgers and generated `ai-stock-briefs/`)."
  [path]
  (let [p-str (str (or path ""))
        fname (str (fs/file-name p-str))]
    (when (and (str/ends-with? (str/lower-case fname) ".md")
               (not (contains? exempt-names fname)))
      (let [bdir (norm-path (fs/path (config/home) "brain"))
            target (norm-path p-str)
            prefix (str bdir java.io.File/separator)]
        (and (str/starts-with? target prefix)
             (not (str/includes? target (str java.io.File/separator "ai-stock-briefs" java.io.File/separator)))
             (not (str/includes? target (str java.io.File/separator "artifacts" java.io.File/separator))))))))

(defn- knowledge-page? [path]
  (let [kdir (norm-path (fs/path (config/home) "brain" "knowledge"))
        target (norm-path path)
        prefix (str kdir java.io.File/separator)]
    (str/starts-with? target prefix)))

(defn- has-h1? [content]
  (boolean (re-find #"(?m)^#\s+\S" (str (or content "")))))

(defn- has-owns? [content]
  (boolean (re-find #"(?i)\bOwns:" (str (or content "")))))

(defn check-brain-write
  "Validate `new-content` for a write/edit to `path`.
   Returns {:ok? true} for non-brain paths or valid brain writes, or
   {:ok? false :missing [...] :reason str} when required anchors were stripped."
  [path new-content]
  (if-not (brain-markdown-path? path)
    {:ok? true}
    (let [s (str (or new-content ""))
          existing (when (fs/regular-file? path)
                     (try (slurp (str path))
                          (catch Exception e
                            (binding [*out* *err*]
                              (println (str "[brain-verify] read failed for " path ": " (.getMessage e))))
                            nil)))
          need-owns? (or (knowledge-page? path)
                         (and existing (has-owns? existing)))
          missing (cond-> []
                    (not (has-h1? s)) (conj "H1 heading (# Title)")
                    (and need-owns? (not (has-owns? s))) (conj "Owns: ownership header"))]
      (if (empty? missing)
        {:ok? true}
        {:ok? false
         :missing missing
         :reason (str "Refused: brain file write stripped required anchor(s): "
                      (str/join ", " missing) " (" path ")")}))))
