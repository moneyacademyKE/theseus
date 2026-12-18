(ns bb-agent.rtk
  "RTK output filters, ported from OpenCrabs' Rust Token Killer — the rules,
   not the proxy. Shell and git_status output is compacted (ANSI stripped,
   noise lines dropped, long output capped) before it reaches the provider,
   so tokens buy answers instead of table formatting.

   Rules are data: built-in defaults plus optional user rules in
   <home>/rtk-filters.edn (EDN vector, same shape). Compaction is gated by
   config: {:rtk {:enabled true}} — default off, and results carry :rtk
   stats so the savings stay measurable."
  (:refer-clojure :exclude [apply])
  (:require [bb-agent.recovered-failure :as recovered]
            [babashka.fs :as fs]
            [bb-agent.aci :as aci]
            [bb-agent.config :as config]
            [clojure.string :as str]))

(def ^:private ansi-pattern #"\u001B\[[0-9;]*[A-Za-z]")

(def default-rules
  [{:name "ps" :cmd #"^\s*ps\b"
    :drop-lines [#"^\s*USER\s+PID\s+%CPU" #"^\s*PID\s+TTY" #"^$"]
    :max-lines 30}
   {:name "lsof" :cmd #"^\s*lsof\b"
    :drop-lines [#"^COMMAND\s+PID" #".*libgcc_s\.dylib.*" #".*usr/lib/system/.*" #"^$"]
    :max-lines 30}
   {:name "git-log" :cmd #"^\s*git log\b"
    :drop-lines [#"^$" #"(?i)^signed-off-by:" #"^Merge: "]
    :max-lines 40}
   {:name "dig" :cmd #"^\s*dig\b"
    :drop-lines [#"^;" #"^$" #"^\s*;;"]
    :max-lines 20}])

(defn strip-ansi
  "Remove ANSI escape sequences from terminal output."
  [s]
  (str/replace (or s "") ansi-pattern ""))

(defn compact-text
  "Apply one rule to a text block: strip ANSI, drop lines matching any
   :drop-lines regex, cap at :max-lines (head kept, tail marker appended).
   :on-empty replaces fully-dropped output so the provider never sees void."
  [text {:keys [drop-lines max-lines on-empty]}]
  (let [text (strip-ansi text)
        lines (str/split-lines text)
        kept (if (seq drop-lines)
               (remove (fn [line] (some #(re-find % line) drop-lines)) lines)
               lines)
        out-lines (if (and max-lines (> (count kept) max-lines))
                    (take max-lines kept)
                    kept)
        out (str/join "\n" out-lines)]
    (cond
      (and (seq drop-lines) on-empty (str/blank? out)) on-empty
      (and max-lines (> (count kept) max-lines))
      (str out "\n… [rtk: " (count kept) "\u2192" (count out-lines) " lines]")
      :else out)))

(defn select-rule
  "First rule whose :cmd regex matches the command text, else nil."
  [cmd rules]
  (some #(when (re-find (:cmd %) (or cmd "")) %) rules))

(defn- coerce-pattern [p]
  (cond
    (instance? java.util.regex.Pattern p) p
    (string? p) (re-pattern p)
    :else nil))

(defn- sanitize-rule [r]
  (when (map? r)
    (when-let [cmd-pat (coerce-pattern (:cmd r))]
      (let [drops (when (sequential? (:drop-lines r))
                    (vec (keep coerce-pattern (:drop-lines r))))]
        (cond-> (assoc r :cmd cmd-pat)
          (some? drops) (assoc :drop-lines drops))))))

(defn rules
  "Default rules plus user rules from <home>/rtk-filters.edn when present.
   Read with *read-eval* disabled and explicit #= rejection so a filter file
   can never execute arbitrary code. A malformed user file is ignored
   (defaults win) — filters must never become a new way to break the tool layer."
  []
  (let [f (fs/path (config/home) "rtk-filters.edn")]
    (if (fs/regular-file? f)
      (try
        (let [raw (slurp (str f))]
          (when (str/includes? raw "#=")
            (throw (ex-info "Disallowed read-eval form in rtk-filters.edn" {})))
          (let [parsed (binding [*read-eval* false]
                         (read-string raw))]
            (if (sequential? parsed)
              (into [] (concat default-rules (keep sanitize-rule parsed)))
              default-rules)))
        (catch Exception _ default-rules))
      default-rules)))

(def ^:private compacted-tools #{"shell" "git_status"})

(defn- cmd-text
  "Command text a rule can match on, for the tools we compact."
  [request]
  (case (:tool/name request)
    "shell" (str (get-in request [:tool/args :cmd]))
    "git_status" "git status"
    nil))

(defn apply
  "Compaction seam: when {:rtk {:enabled true}} and the request's tool is a
   compacted one, apply the first matching rule to :stdout and :stderr and
   attach :rtk stats. Everything else returns the result untouched — disabled,
   unmatched, or non-compacted tools pay zero cost."
  [request result cfg]
  (if (and (get-in cfg [:rtk :enabled])
           (contains? compacted-tools (:tool/name request))
           (:executed? result))
    (if-let [rule (select-rule (cmd-text request) (rules))]
      (let [raw (or (:stdout result) "")
            raw-err (or (:stderr result) "")
            out (compact-text raw rule)
            out-err (compact-text raw-err rule)
            out-lost? (and (seq raw) (not= out raw))
            err-lost? (and (seq raw-err) (not= out-err raw-err))
            out-path (when out-lost?
                       (try (aci/offload-output! (:session/id cfg) (str "rtk_" (:name rule)) raw)
                            (catch Exception e
                              (binding [*out* *err*]
                                (println (str "[rtk] stdout offload failed: " (.getMessage e))))
                              nil)))
            err-path (when err-lost?
                       (try (aci/offload-output! (:session/id cfg) (str "rtk_" (:name rule) "_stderr") raw-err)
                            (catch Exception e
                              (binding [*out* *err*]
                                (println (str "[rtk] stderr offload failed: " (.getMessage e))))
                              nil)))
            out* (if out-path
                   (str out "\n[rtk compacted — full output (" (count raw) " chars) saved: " out-path " (inspect with read_file)]")
                   out)
            out-err* (if err-path
                       (str out-err "\n[rtk compacted — full stderr (" (count raw-err) " chars) saved: " err-path " (inspect with read_file)]")
                       out-err)
            ;; A compaction that GROWS the payload is a loss with no gain: the
            ;; lossless notice carries a path, so on a small output it can cost
            ;; more than the dropped lines saved (measured 2026-12-11: 88 raw
            ;; chars became 261). Only a strict reduction on every stream in
            ;; play is worth replacing the raw bytes with a pointer.
            gained? (and (or (not out-lost?) (< (count out*) (count raw)))
                         (or (not err-lost?) (< (count out-err*) (count raw-err))))]
        (if-not gained?
          ;; Nothing was lost — the raw result goes back untouched, and the
          ;; spills just written are discarded rather than left as litter.
          (do (doseq [p (keep identity [out-path err-path])]
                (try (fs/delete (fs/path p)) (catch Exception e (recovered/report! :bb-agent.rtk/apply e))))
              result)
          (cond-> (-> result
                      (assoc :stdout out*)
                      (assoc :stderr out-err*)
                      (assoc :rtk {:rule (:name rule)
                                   :raw-chars (count raw)
                                   :out-chars (count out*)}))
            out-path (assoc :rtk/offload-path out-path)
            err-path (assoc :rtk/stderr-offload-path err-path))))
      result)
    result))
