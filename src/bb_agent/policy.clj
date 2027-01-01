(ns bb-agent.policy
  "Declarative permission policy engine & outbound secret leak firewall (v1.21.0).

   Evaluates strict :deny > :ask > :allow precedence over tool/path/command/domain
   matchers, confines file writes inside canonical workspace roots, persists per-session
   sandbox profiles atomically, and redacts/blocks leaked credentials."
  (:require [babashka.fs :as fs]
            [bb-agent.atomic-io :as aio]
            [bb-agent.blood-policy-secrets :as blood-policy-secrets]
            [bb-agent.config :as config]
            [bb-agent.hooks :as hooks]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(def sandbox-profiles
  {:strict-readonly
   {:id :strict-readonly
    :label "Strict Read-Only"
    :rules [{:id "ro-deny-writes" :decision :deny
             :tool #{"write_file" "edit_file" "clj_edit" "shell" "bb_eval" "launch_goal"}}
            {:id "ro-allow-reads" :decision :allow :tool "*"}]}

   :workspace-write
   {:id :workspace-write
    :label "Workspace Write"
    :require-jail? true
    :rules [{:id "ww-deny-env" :decision :deny :tool "*" :path-glob "**/.env*"}
            {:id "ww-ask-shell" :decision :ask :tool #{"shell" "bb_eval"}}
            {:id "ww-allow-all" :decision :allow :tool "*"}]}

   :autonomous-safe
   {:id :autonomous-safe
    :label "Autonomous Safe"
    :require-jail? true
    :rules [{:id "as-deny-env" :decision :deny :tool "*" :path-glob "**/.env*"}
            {:id "as-deny-force-push" :decision :deny :tool "shell"
             :command-re "git\\s+push\\s+.*(?:--force|-f)\\b"}
            {:id "as-deny-root-rm" :decision :deny :tool "shell"
             :command-re "rm\\s+-[rf]+\\s+/(?:\\s|$)"}
            {:id "as-allow-all" :decision :allow :tool "*"}]}

   :unrestricted
   {:id :unrestricted
    :label "Unrestricted"
    :require-jail? false
    :rules [{:id "unrestricted-allow" :decision :allow :tool "*"}]}})

(defn- normalize-path-str [p]
  (when p (str/replace (str p) #"\\" "/")))

(defn- resolve-tail [base tail]
  (reduce (fn [^java.nio.file.Path acc seg]
            (.resolve acc (str seg)))
          base
          (reverse tail)))

(defn- canonicalize-nonexistent
  "Resolve canonical path even when leaf or intermediate dirs don't exist yet,
   following dangling symlinks up to 16 hops so dangling symlink escapes cannot
   bypass `check-workspace-jail`. Returns `:symlink-loop` on cycles (fail-closed)."
  ([p] (canonicalize-nonexistent p 0))
  ([p depth]
   (if (>= depth 16)
     :symlink-loop
     (let [p-obj (.toAbsolutePath (fs/path p))]
       (if (fs/exists? p-obj {:nofollow-links false})
         (fs/canonicalize p-obj)
         (loop [cur p-obj tail []]
           (cond
             (nil? cur)
             (.normalize p-obj)

             (fs/sym-link? cur)
             (let [link-target (fs/read-link cur)
                   parent (or (fs/parent cur) (fs/path "/"))
                   resolved-link (if (.isAbsolute link-target)
                                   (.normalize link-target)
                                   (.normalize (.resolve parent link-target)))
                   next-path (resolve-tail resolved-link tail)]
               (canonicalize-nonexistent next-path (inc depth)))

             (fs/exists? cur)
             (resolve-tail (fs/canonicalize cur) tail)

             :else
             (recur (fs/parent cur) (conj tail (fs/file-name cur))))))))))

(defn check-workspace-jail
  "Verify `target-path` resolves canonically inside `workspace` without .. or symlink escape."
  [workspace target-path]
  (let [ws-canon (fs/canonicalize workspace)
        raw (fs/path (str target-path))
        joined (if (.isAbsolute raw) raw (.normalize (.resolve ws-canon raw)))
        resolved (canonicalize-nonexistent joined)]
    (if (= :symlink-loop resolved)
      {:confined? false
       :reason :symlink-loop
       :workspace (str ws-canon)
       :resolved (str joined)}
      {:confined? (boolean (fs/starts-with? resolved ws-canon))
       :workspace (str ws-canon)
       :resolved (str resolved)})))

(defn- rule-matches? [rule {:keys [tool path command domain]}]
  (let [t-pat (:tool rule)
        tool-ok? (cond
                   (or (nil? t-pat) (= "*" t-pat)) true
                   (set? t-pat) (or (contains? t-pat (str tool)) (contains? t-pat (keyword (str tool))))
                   :else (boolean (re-matches (hooks/glob->regex (str t-pat)) (str (or tool "")))))
        path-ok? (if-let [pg (:path-glob rule)]
                   (and path (boolean (re-matches (hooks/glob->regex pg) (normalize-path-str path))))
                   true)
        cmd-ok? (if-let [cr (:command-re rule)]
                  (and command (boolean (re-find (if (instance? java.util.regex.Pattern cr) cr (re-pattern (str cr)))
                                                 (str command))))
                  true)
        dom-ok? (if-let [dg (:domain rule)]
                  (and domain (boolean (re-matches (hooks/glob->regex dg) (str/lower-case (str domain)))))
                  true)]
    (and tool-ok? path-ok? cmd-ok? dom-ok?)))

(defn evaluate-action
  "Evaluate `action` against `rules` with strict precedence :deny > :ask > :allow."
  [rules action]
  (let [matched (filter #(rule-matches? % action) rules)
        by-dec (group-by :decision matched)
        winner (or (first (:deny by-dec))
                   (first (:ask by-dec))
                   (first (:allow by-dec)))]
    (if winner
      {:decision (:decision winner)
       :matched-rule (:id winner)
       :matched-count (count matched)}
      {:decision :ask
       :matched-rule nil
       :matched-count 0
       :reason "No matching permission rule — defaulting to :ask"})))

(defn evaluate-profile
  "Evaluate `action` against a named sandbox profile plus optional workspace jail."
  [profile-id {:keys [workspace path] :as action}]
  (let [prof (get sandbox-profiles (keyword profile-id) (:workspace-write sandbox-profiles))
        jail-ok? (if (and (:require-jail? prof) workspace path)
                   (:confined? (check-workspace-jail workspace path))
                   true)]
    (if-not jail-ok?
      {:decision :deny
       :profile (:id prof)
       :matched-rule "workspace-jail"
       :reason (str "Path escapes workspace jail: " path)}
      (let [norm-action (if (and workspace path (fs/exists? workspace))
                          (let [ws-canon (fs/canonicalize workspace)
                                j (check-workspace-jail workspace path)
                                rel (if (:confined? j)
                                      (str (fs/relativize ws-canon (:resolved j)))
                                      (str path))]
                            (assoc action :path rel))
                          action)]
        (assoc (evaluate-action (:rules prof) norm-action)
               :profile (:id prof))))))

(def ^:private secret-detectors
  [{:kind :openai-or-anthropic-key
    :re #"(?<![A-Za-z0-9_-])sk-(?:ant-[A-Za-z0-9_-]{8,}|[A-Za-z0-9_-]{20,})"}
   {:kind :github-token
    :re #"(?<![A-Za-z0-9_])gh[pousr]_[A-Za-z0-9]{20,}"}
   {:kind :aws-access-key
    :re #"(?<![A-Z0-9])AKIA[0-9A-Z]{16}(?![A-Z0-9])"}
   {:kind :stripe-secret
    :re #"(?<![A-Za-z0-9_])[sr]k_(?:live|test)_[A-Za-z0-9]{16,}"}
   {:kind :slack-token
    :re #"(?<![A-Za-z0-9-])xox[baprs]-[A-Za-z0-9-]{12,}"}
   {:kind :pem-private-key
    :re #"-----BEGIN\s+[A-Z0-9 ]*PRIVATE\s+KEY-----"}
   {:kind :jwt-token
    :re #"\beyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\b"}
   {:kind :google-api-key
    :re #"(?<![A-Za-z0-9_-])AIza[0-9A-Za-z_-]{35}(?![A-Za-z0-9_-])"}
   {:kind :telegram-bot-token
    :re #"(?<![0-9])\d{8,11}:AA[A-Za-z0-9_-]{33}(?![A-Za-z0-9_-])"}
   {:kind :database-url-credential
    :re #"(?i)\b(?:postgres(?:ql)?|mysql|mongodb(?:\+srv)?|redis|rediss|amqp)://[^:\s/@]{1,64}:(?!password@|changeme@|example@|secret@|your[-_])[^@\s/]{8,}@(?!localhost\b|127\.0\.0\.1\b|\[::1\])[^\s/\"'<>]+"}])

(def ^:private secret-prefilter-needles
  "Sound single-pass String.indexOf prefilter covering a required literal
   substring from every detector in `secret-detectors` (ADR 0097)."
  ["sk-" "ghp_" "gho_" "ghu_" "ghs_" "ghr_" "AKIA"
   "sk_live_" "sk_test_" "rk_live_" "rk_test_"
   "xoxb-" "xoxa-" "xoxp-" "xoxr-" "xoxs-"
   "-----BEGIN" "eyJ" "AIza" ":AA" "://"])

(defn- has-any-needle? [^String s needles]
  (boolean (some #(>= (.indexOf s ^String %) 0) needles)))

(defn- scan-secrets-with
  "Findings + allowlist + redaction over `detectors`, a subset of `secret-detectors`."
  [s detectors allowlist]
  (let [allowed-set (set (map str allowlist))
        findings (vec
                  (for [{:keys [kind re]} detectors
                        m (re-seq re s)
                        :let [hit (if (vector? m) (first m) m)]
                        :when (and (string? hit) (not (contains? allowed-set hit)))]
                    {:kind kind :length (count hit)}))
        redacted (if (seq findings)
                   (reduce (fn [acc {:keys [re kind]}]
                             (str/replace acc re
                                          (fn [match]
                                            (let [tok (if (vector? match) (first match) match)]
                                              (if (contains? allowed-set tok)
                                                tok
                                                (str "[REDACTED:" (name kind) "]"))))))
                           s
                           detectors)
                   s)]
    {:blocked? (boolean (seq findings))
     :findings findings
     :redacted redacted}))

(defn scan-secrets-clj
  "Pure Clojure reference scanner: the needle prefilter plus all 10 regex
   detectors. Retained verbatim as the parity oracle for `scan-secrets`."
  ([text] (scan-secrets-clj text {}))
  ([text {:keys [allowlist]}]
   (let [s (str (or text ""))]
     (if-not (has-any-needle? s secret-prefilter-needles)
       {:blocked? false :findings [] :redacted s}
       (scan-secrets-with s secret-detectors allowlist)))))

(defn- active-detectors
  "The `secret-detectors` whose bit is set in the native `mask`."
  [mask]
  (vec (keep-indexed (fn [idx d]
                       (when-not (zero? (bit-and mask (bit-shift-left 1 idx)))
                         d))
                     secret-detectors)))

(defn scan-secrets
  "Scan outbound text for credentials/keys; returns {:blocked? :findings :redacted}.

   Native-first: `bb-agent.blood-policy-secrets/secret-mask-native` resolves which
   detectors match in one zero-heap ASCII pass. A zero mask returns immediately
   (zero regexes, `:redacted` identical to the input). A non-zero mask narrows the
   findings/allowlist/redaction pass to the matching detectors only. Abstain
   (non-ASCII input) and unavailable (missing library, trap) fall back to the
   pure Clojure reference `scan-secrets-clj`."
  ([text] (scan-secrets text {}))
  ([text {:keys [allowlist]}]
   (let [s (str (or text ""))
         mask (blood-policy-secrets/secret-mask-native s)]
     (cond
       (and (integer? mask) (zero? mask))
       {:blocked? false :findings [] :redacted s}

       (integer? mask)
       (scan-secrets-with s (active-detectors mask) allowlist)

       :else
       (scan-secrets-clj s {:allowlist allowlist})))))

(defn- profiles-path []
  (str (fs/path (config/home) "state" "policy-profiles.edn")))

(defn- audit-path []
  (str (fs/path (config/home) "state" "policy-audit.edn")))

(defn- read-edn-safe [path fallback]
  (or (when (fs/regular-file? path)
        (try (edn/read-string (slurp path))
             (catch Exception e
               (binding [*out* *err*]
                 (println (str "[policy] malformed " path ": " (.getMessage e))))
               nil)))
      fallback))

(defn get-profile [session-id]
  (let [m (read-edn-safe (profiles-path) {})]
    (keyword (get m (str session-id) :workspace-write))))

(defn set-profile! [session-id profile-id]
  (let [p (keyword profile-id)]
    (when-not (contains? sandbox-profiles p)
      (throw (ex-info (str "Unknown sandbox profile: " profile-id) {:profile profile-id})))
    (fs/create-dirs (fs/path (config/home) "state"))
    (aio/with-file-lock (str (profiles-path) ".lock")
      (fn []
        (let [cur (read-edn-safe (profiles-path) {})
              nxt (assoc cur (str session-id) p)]
          (aio/write-private-file! (profiles-path) (pr-str nxt))
          {:session (str session-id) :profile p})))))

(defn record-audit!
  "Append an audit event receipt (capped to most recent 500 entries)."
  [entry]
  (fs/create-dirs (fs/path (config/home) "state"))
  (aio/with-file-lock (str (audit-path) ".lock")
    (fn []
      (let [cur (vec (read-edn-safe (audit-path) []))
            stamped (assoc entry :ts (str (java.time.Instant/now)))
            nxt (vec (take-last 500 (conj cur stamped)))]
        (aio/write-private-file! (audit-path) (pr-str nxt))
        stamped))))

(defn read-audit
  ([] (read-audit 50))
  ([n]
   (vec (take-last (max 1 (long n)) (read-edn-safe (audit-path) [])))))

(defn audit-rules
  "Detect allow rules shadowed on identical tool/path signatures by broader/competing deny rules."
  [rules]
  (let [allows (filter #(= :allow (:decision %)) rules)
        denies (filter #(= :deny (:decision %)) rules)
        conflicts (vec (for [a allows
                             d denies
                             :when (or (= (:tool a) (:tool d)) (= "*" (:tool d)))
                             :when (= (:path-glob a) (:path-glob d))]
                         {:allow-id (:id a) :deny-id (:id d) :tool (:tool a)}))]
    {:rule-count (count rules)
     :shadowed-count (count conflicts)
     :conflicts conflicts}))

(defn format-policy-report
  ([] (format-policy-report "default"))
  ([session-id]
   (let [prof-id (get-profile session-id)
         prof (get sandbox-profiles prof-id)
         aud (read-audit 5)]
     (str "🛡️ **Permission Policy & Secret Firewall**\n"
          "• Active Profile (`" session-id "`): `" (name (:id prof)) "` (" (:label prof) ")\n"
          "• Workspace Jail: " (if (:require-jail? prof) "ON" "OFF") "\n"
          "• Secret Detectors: " (count secret-detectors) " classes (keys, JWT, PEM)\n"
          "• Recent Audit Events: " (count aud)))))

(defn -main [& args]
  (let [sub (first args)]
    (case sub
      "check" (println (format-policy-report (or (second args) "cli")))
      (println (format-policy-report (or (first args) "cli"))))))
