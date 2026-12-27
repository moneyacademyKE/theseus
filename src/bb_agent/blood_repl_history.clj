(ns bb-agent.blood-repl-history
  "Bounded persistent history and EDN session save/load for bb-agent.blood-repl.

   One concern: the Blood REPL's durable side.

   - history: the lines the operator typed, kept in a bounded, de-duplicated
     list (oldest first) and persisted one entry per line.
   - session: the accumulated Blood definitions plus the chosen engine,
     persisted as EDN so a restart resumes where the last REPL stopped.

   Reads are forgiving on purpose: a missing or corrupt history file reads as
   an empty history, and a missing or corrupt session file reads as nil. A REPL
   that cannot find its memory still starts. Writes go through
   bb-agent.atomic-io (temp file plus atomic rename) so a reader never
   observes a half-written file."
  (:require [babashka.fs :as fs]
            [bb-agent.atomic-io :as atomic]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def default-max-history
  "Number of history entries kept when the caller names no cap."
  200)

(defn- normalize-entry
  "Trim an entry and flatten embedded newlines to spaces, so one history entry
   is always one physical line."
  [line]
  (-> (str line) (str/replace #"[\r\n]+" " ") str/trim))

(defn push-history
  "Return history with line appended, oldest first.

   Pure. A blank line is dropped. A line equal to the previous entry is
   dropped — only consecutive duplicates go, a genuine revisit survives. The
   result is capped at max-n entries; the oldest fall off the front. A
   non-positive cap keeps nothing."
  ([history line]
   (push-history history line default-max-history))
  ([history line max-n]
   (let [hist (vec (or history []))
         cap (long (or max-n default-max-history))
         entry (normalize-entry line)]
     (cond
       (str/blank? entry) hist
       (= entry (peek hist)) hist
       (not (pos? cap)) []
       :else (vec (take-last cap (conj hist entry)))))))

(defn- read-text
  "Return the file's text, or nil when the file is missing, unreadable, or not
   valid UTF-8.

   Malformed bytes decode to the replacement character, so the decoded text is
   re-encoded and compared against the original bytes: identical bytes mean
   the file was valid UTF-8, anything else means corruption."
  [path]
  (try
    (when (fs/regular-file? path)
      (let [bytes (java.nio.file.Files/readAllBytes
                   (.toPath (java.io.File. (str path))))
            text (with-open [r (io/reader (io/input-stream bytes)
                                           :encoding "UTF-8")]
                   (slurp r))
            re-encoded (.getBytes text "UTF-8")]
        (when (= (vec bytes) (vec re-encoded))
          text)))
    (catch Exception _ nil)))

(defn load-history
  "Read the history file at path, oldest entry first.

   The file is capped at max-n entries, and blank lines and consecutive
   duplicates are dropped by the same rule push-history applies, so a file
   written by any producer reads back as a clean history. A missing or
   corrupt file reads as an empty history."
  ([path]
   (load-history path default-max-history))
  ([path max-n]
   (let [text (read-text path)]
     (if (nil? text)
       []
       (reduce (fn [hist line] (push-history hist line max-n))
               []
               (str/split-lines text))))))

(defn append-history!
  "Append line to the history file at path and return the resulting history.

   The write is atomic (temp file plus rename) and happens under a companion
   lock, so two REPLs sharing one history file cannot interleave a
   half-written file. Blank lines and consecutive duplicates are dropped, and
   the file stays capped at max-n entries."
  ([path line]
   (append-history! path line {}))
  ([path line {:keys [max-n] :or {max-n default-max-history}}]
   (atomic/with-file-lock (str path ".lock")
     (fn []
       (let [hist (load-history path max-n)
             grown (push-history hist line max-n)]
         (if (= hist grown)
           hist
           (do (atomic/write-private-file! path (str (str/join "\n" grown) "\n"))
               grown)))))))

(defn- normalize-defs
  "Return the session definitions as a vector of strings."
  [defs]
  (cond
    (nil? defs) []
    (string? defs) [defs]
    (coll? defs) (mapv str defs)
    :else []))

(defn- normalize-engine
  "Return the engine as a keyword, or nil when the value names no engine."
  [engine]
  (cond
    (keyword? engine) engine
    (string? engine) (when-not (str/blank? engine) (keyword engine))
    :else nil))

(defn- normalize-session
  "Return {:defs [...] :engine ...} for a session map, dropping every other
   key."
  [session]
  {:defs (normalize-defs (:defs session))
   :engine (normalize-engine (:engine session))})

(defn save-session!
  "Write session to path as EDN and return the normalized session.

   Only :defs and :engine are kept, so the file stays a clean record of REPL
   state rather than a dump of every receipt key. The write is atomic and
   owner-only (0600). A non-map session is an explicit failure: silently
   writing an empty session would destroy the caller's state."
  [path session]
  (when-not (map? session)
    (throw (ex-info "session must be a map" {:session session})))
  (let [clean (normalize-session session)]
    (atomic/write-private-file! path (str (pr-str clean) "\n"))
    clean))

(defn load-session
  "Read the EDN session at path.

   Returns {:defs [...] :engine ...}, or nil when the file is missing,
   unreadable, corrupt, or does not hold a map. A session file is the only
   place the REPL's accumulated definitions live, so a damaged file must
   degrade to no session rather than to a wrong one."
  [path]
  (let [text (read-text path)]
    (when (some? text)
      (try
        (let [parsed (edn/read-string text)]
          (when (map? parsed)
            (normalize-session parsed)))
        (catch Exception _ nil)))))
