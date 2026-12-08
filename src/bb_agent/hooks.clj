(ns bb-agent.hooks
  "Deterministic lifecycle hooks engine (v1.20.0).

   Layered EDN hooks (.theseus/hooks.edn + ~/.theseus/hooks.edn + presets)
   enforcing Claude Code's Exit Code Contract outside the LLM context window:
   exit 0 = allow (with optional JSON updatedInput/additionalContext),
   exit 2 = hard block, other non-zero / timeout = warn or block per :on-error."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.atomic-io :as aio]
            [bb-agent.config :as config]
            [bb-agent.platform :as platform]
            [bb-agent.tool.process :as tproc]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(def default-timeout-ms 5000)

(defn glob->regex
  "Compile a minimal glob string (`**`, `*`, `?`, `{a,b}`) into a regex Pattern."
  [glob]
  (let [s (str (or glob "*"))]
    (loop [i 0 out (StringBuilder. "^")]
      (if (>= i (count s))
        (re-pattern (str (.toString out) "$"))
        (let [ch (.charAt s i)]
          (cond
            (and (= ch \*) (< (inc i) (count s)) (= (.charAt s (inc i)) \*))
            (do (.append out ".*")
                (recur (if (and (< (+ i 2) (count s)) (= (.charAt s (+ i 2)) \/))
                         (+ i 3)
                         (+ i 2))
                       out))

            (= ch \*) (do (.append out "[^/]*") (recur (inc i) out))
            (= ch \?) (do (.append out "[^/]") (recur (inc i) out))
            (= ch \{)
            (let [end (str/index-of s "}" i)]
              (if end
                (let [alts (str/split (subs s (inc i) end) #",")]
                  (.append out (str "(?:" (str/join "|" (map #(java.util.regex.Pattern/quote %) alts)) ")"))
                  (recur (inc end) out))
                (do (.append out "\\{") (recur (inc i) out))))
            (contains? #{\. \+ \( \) \[ \] \| \^ \$ \\} ch)
            (do (.append out (str "\\" ch)) (recur (inc i) out))
            :else
            (do (.append out ch) (recur (inc i) out))))))))

(defn- tool-matches? [matcher tool]
  (let [t (some-> tool str)]
    (cond
      (nil? matcher) true
      (= "*" matcher) true
      (set? matcher) (or (contains? matcher t) (contains? matcher (keyword t)))
      (fn? matcher) (boolean (matcher t))
      (string? matcher) (boolean (re-matches (glob->regex matcher) (or t "")))
      :else false)))

(defn- path-matches? [path-glob input]
  (if-not path-glob
    true
    (let [p (some-> (or (:path input) (:file input) (:target input)) str)]
      (and (some? p)
           (boolean (re-matches (glob->regex path-glob) (str/replace p #"\\" "/")))))))

(defn- cmd-matches? [command-re input]
  (if-not command-re
    true
    (let [cmd (some-> (or (:command input) (:cmd input)) str)]
      (and (some? cmd)
           (boolean (re-find (if (instance? java.util.regex.Pattern command-re)
                               command-re
                               (re-pattern (str command-re)))
                             cmd))))))

(defn- mode-matches? [hook-mode ctx-mode]
  (if-not hook-mode
    true
    (= (keyword hook-mode) (some-> ctx-mode keyword))))

(defn matching-hooks
  "Filter enabled hooks matching event, tool, path-glob, command-re, and mode."
  [hooks {:keys [event tool input mode]}]
  (->> hooks
       (filter #(not= false (:enabled? %)))
       (filter #(= (keyword event) (:event %)))
       (filter #(tool-matches? (:tool %) tool))
       (filter #(path-matches? (:path-glob %) input))
       (filter #(cmd-matches? (:command-re %) input))
       (filter #(mode-matches? (:mode %) mode))
       vec))

(defn preset-hooks
  "Built-in safety & hygiene hooks available cleanly out of the box."
  []
  [{:id "protect-env"
    :event :pre-tool-use
    :tool #{"write_file" "edit_file"}
    :path-glob "**/.env*"
    :enabled? true
    :scope :preset
    :on-error :fail-closed
    :description "Block unguarded writes to .env credential files"
    :command ["sh" "-c" "echo 'Blocked write to .env credential file' >&2; exit 2"]}
   {:id "block-force-push"
    :event :pre-tool-use
    :tool "shell"
    :command-re "git\\s+push\\s+.*(?:--force|-f)\\b"
    :enabled? true
    :scope :preset
    :on-error :fail-closed
    :description "Block destructive git push --force commands"
    :command ["sh" "-c" "echo 'Blocked destructive git push --force' >&2; exit 2"]}
   {:id "block-root-rm"
    :event :pre-tool-use
    :tool "shell"
    :command-re "rm\\s+-[rf]+\\s+/(?:\\s|$)"
    :enabled? true
    :scope :preset
    :on-error :fail-closed
    :description "Block catastrophic rm -rf / shell invocations"
    :command ["sh" "-c" "echo 'Blocked catastrophic rm -rf /' >&2; exit 2"]}])

(defn- read-hooks-file [path scope]
  (let [f (str path)]
    (when (fs/regular-file? f)
      (try
        (let [data (edn/read-string (slurp f))]
          (when (sequential? data)
            (mapv #(assoc % :scope scope :source f) data)))
        (catch Exception e
          (binding [*out* *err*]
            (println (str "[hooks] malformed " f ": " (.getMessage e))))
          nil)))))

(defn load-hooks
  "Load hooks layered by priority: project -> global -> presets (deduped by :id)."
  ([] (load-hooks {}))
  ([{:keys [project-dir home-dir include-presets?]
     :or {project-dir (System/getProperty "user.dir")
          home-dir (str (config/home))
          include-presets? true}}]
   (let [proj-path (fs/path project-dir ".theseus" "hooks.edn")
         glob-path (fs/path home-dir "hooks.edn")
         all (concat (read-hooks-file proj-path :project)
                     (read-hooks-file glob-path :global)
                     (when include-presets? (preset-hooks)))]
     (loop [remaining all seen #{} out []]
       (if (empty? remaining)
         out
         (let [h (first remaining)
               hid (or (:id h) (str (hash h)))]
           (if (contains? seen hid)
             (recur (rest remaining) seen out)
             (recur (rest remaining) (conj seen hid) (conj out h)))))))))

(defn save-project-hooks!
  "Persist project hooks atomically under `<project-dir>/.theseus/hooks.edn`."
  [project-dir hooks]
  (let [dir (fs/path project-dir ".theseus")
        path (str (fs/path dir "hooks.edn"))]
    (fs/create-dirs dir)
    (aio/write-private-file! path (pr-str (vec (map #(dissoc % :source) hooks))))
    {:ok? true :path path :count (count hooks)}))

(defn toggle-hook!
  "Enable or disable a hook by :id in project hooks (cloning preset if needed)."
  [project-dir hook-id enabled?]
  (let [proj-only (or (read-hooks-file (fs/path project-dir ".theseus" "hooks.edn") :project)
                      [])
        presets (preset-hooks)
        target (or (first (filter #(= hook-id (:id %)) proj-only))
                   (first (filter #(= hook-id (:id %)) presets)))]
    (if-not target
      {:ok? false :error :unknown-hook :id hook-id}
      (let [updated (assoc (dissoc target :source) :enabled? (boolean enabled?))
            others (remove #(= hook-id (:id %)) proj-only)
            next-list (conj (vec others) updated)]
        (save-project-hooks! project-dir next-list)
        {:ok? true :id hook-id :enabled? (boolean enabled?)}))))

(defn- parse-json-safe [s]
  (let [trimmed (str/trim (str (or s "")))]
    (when (and (str/starts-with? trimmed "{") (str/ends-with? trimmed "}"))
      (try
        (json/parse-string trimmed true)
        (catch Exception e
          (binding [*out* *err*]
            (println (str "[hooks] invalid JSON stdout: " (.getMessage e))))
          nil)))))

(defn- eval-hook-process [{:keys [id command timeout-ms on-error]} payload-json cwd]
  (let [t0 (System/nanoTime)
        ms (long (or timeout-ms default-timeout-ms))
        cmd (platform/resolve-cmd-vec
             (if (string? command) ["sh" "-c" command] (vec command)))
        proc (apply p/process {:in payload-json
                               :dir cwd
                               :out :string
                               :err :string
                               :env (platform/ensure-bb-exe-on-path (tproc/sanitized-shell-env (System/getenv)))}
                    cmd)
        res (deref proc ms ::timeout)
        dur (quot (- (System/nanoTime) t0) 1000000)]
    (if (= res ::timeout)
      (do (try (p/destroy-tree proc) (catch Exception e
                                       (binding [*out* *err*]
                                         (println (str "[hooks] destroy error: " (.getMessage e))))))
          {:hook-id id
           :decision (if (= :fail-closed on-error) :block :timeout)
           :exit -1
           :reason (str "Hook `" id "` timed out after " ms "ms")
           :duration-ms dur})
      (let [{:keys [exit out err]} res
            err-msg (not-empty (str/trim (str (or err ""))))
            parsed (when (zero? (long exit)) (parse-json-safe out))]
        {:hook-id id
         :exit (long exit)
         :decision (cond
                     (zero? (long exit)) :allow
                     (= 2 (long exit)) :block
                     (= :fail-closed on-error) :block
                     :else :warn)
         :reason (or err-msg (when (not (zero? (long exit))) (str "Hook exited " exit)))
         :parsed parsed
         :duration-ms dur}))))

(defn run-hooks!
  "Execute matching lifecycle hooks sequentially. Short-circuits on :block (exit 2 or fail-closed)."
  [hooks {:keys [event tool input mode session-id cwd]
          :or {cwd (System/getProperty "user.dir")}}]
  (let [matched (matching-hooks hooks {:event event :tool tool :input input :mode mode})]
    (loop [remaining matched
           cur-input input
           notes []
           receipts []]
      (if (empty? remaining)
        {:allowed? true
         :event event
         :tool tool
         :input cur-input
         :additional-context notes
         :receipts receipts}
        (let [h (first remaining)
              payload (json/generate-string {:event (name (or event :unknown))
                                             :tool tool
                                             :mode (some-> mode name)
                                             :sessionId session-id
                                             :cwd cwd
                                             :input cur-input})
              rec (eval-hook-process h payload cwd)
              next-rec (conj receipts rec)]
          (if (= :block (:decision rec))
            {:allowed? false
             :event event
             :tool tool
             :blocked-by (:hook-id rec)
             :reason (:reason rec)
             :input cur-input
             :additional-context notes
             :receipts next-rec}
            (let [parsed (:parsed rec)
                  next-input (or (:updatedInput parsed) cur-input)
                  next-notes (if-let [ac (:additionalContext parsed)]
                               (conj notes (str ac))
                               notes)]
              (recur (rest remaining) next-input next-notes next-rec))))))))

(defn explain-hooks
  "Dry-run selector showing which hooks would match `ctx` without running subprocesses."
  [ctx opts]
  (let [all (load-hooks opts)
        matched (matching-hooks all ctx)]
    {:total (count all)
     :matched-count (count matched)
     :matched (mapv #(select-keys % [:id :event :tool :scope :on-error :description]) matched)}))

(defn format-hooks-report
  ([] (format-hooks-report {}))
  ([opts]
   (let [all (load-hooks opts)]
     (str "🪝 **Lifecycle Hooks** (" (count all) " active rules)\n"
          (if (empty? all)
            "No hooks configured."
            (str/join "\n"
                      (map (fn [{:keys [id event tool scope enabled? on-error]}]
                             (str "• `" id "` [" (name event) " · tool=" (pr-str tool)
                                  " · scope=" (name (or scope :custom))
                                  (when (= false enabled?) " · DISABLED")
                                  (when (= :fail-closed on-error) " · fail-closed") "]"))
                           all)))))))

(defn -main [& args]
  (let [sub (first args)]
    (case sub
      "presets" (doseq [h (preset-hooks)] (println (:id h) "-" (:description h)))
      (println (format-hooks-report {})))))
