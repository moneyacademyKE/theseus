(ns bb-agent.redact
  "Unified secret redaction funnel: fixed secret-shape patterns plus
   runtime-registered literal secrets (API keys, bot tokens, HMAC secrets,
   A2A tokens) so custom credentials are scrubbed before reaching the LLM,
   session history, or error logs."
  (:require [bb-agent.blood-redact :as blood-redact]
            [clojure.string :as str]
            [clojure.walk :as walk]))

(def ^:private min-registered-secret-len 8)

(def ^:private registered-secrets
  "Atom holding {:set #{...} :sorted [...]} of runtime-registered literal secrets
   pre-sorted longest-first so hot-path redaction never re-sorts."
  (atom {:set #{} :sorted []}))

(defn register-secret!
  "Register a literal secret string for scrubbing (ignores nil/short values)."
  [value]
  (when (string? value)
    (let [trimmed (str/trim value)]
      (when (>= (count trimmed) min-registered-secret-len)
        (swap! registered-secrets
               (fn [{:keys [set] :as st}]
                 (if (contains? set trimmed)
                   st
                   (let [next-set (conj set trimmed)]
                     {:set next-set
                      :sorted (vec (sort-by (comp - count) next-set))})))))))
  nil)

(defn clear-registered-secrets!
  "Clear runtime-registered secrets (for deterministic tests)."
  []
  (reset! registered-secrets {:set #{} :sorted []})
  nil)

(defn register-config-secrets!
  "Extract and register literal credentials from a Theseus config map."
  [cfg]
  (when (map? cfg)
    (register-secret! (get-in cfg [:telegram :token]))
    (register-secret! (get-in cfg [:notify :hmac-secret]))
    (doseq [[_ pcfg] (:providers cfg)]
      (when (map? pcfg)
        (register-secret! (:api-key pcfg)))))
  nil)

(def ^:private private-key-re
  (re-pattern (str "-----" "BEGIN [A-Z ]*PRIVATE KEY" "-----")))

(def secret-patterns
  "Secret shapes scrubbed across tool outputs, provider errors, and sessions.
   Boundary checks tolerate pr-str escapes (\\n, \\t, \\r) ahead of tokens."
  [#"\d{8,}:AA[A-Za-z0-9_-]{20,}"
   #"(?:(?<![A-Za-z0-9_])|(?<=\\[ntr]))sk-[A-Za-z0-9][A-Za-z0-9_-]{7,}"
   #"ghp_[A-Za-z0-9]{20,}"
   #"github_pat_[A-Za-z0-9_]{20,}"
   #"xox[baprs]-[A-Za-z0-9-]{10,}"
   #"AKIA[0-9A-Z]{16}"
   #"AIza[0-9A-Za-z_-]{30,}"
   #"eyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}"
   private-key-re
   #"(?i)(?:(?<![A-Za-z0-9_])|(?<=\\[ntr]))Bearer\s+[A-Za-z0-9._-]{20,}"
   #"(?i)(?:(?<![A-Za-z0-9_])|(?<=\\[ntr]))Basic\s+[A-Za-z0-9+/=]{16,}"])

(def ^:private cs-prefilter-needles
  "Sound case-sensitive literal anchors covering all 9 case-sensitive secret-patterns."
  [":AA" "sk-" "ghp_" "github_pat_" "xox" "AKIA" "AIza" "eyJ" "PRIVATE KEY"])

(def ^:private ci-prefilter-needles
  "Sound lowercase literal anchors covering the 2 case-insensitive Bearer/Basic patterns."
  ["bearer" "basic"])

(defn- has-secret-anchor? [^String s]
  (or (boolean (some #(>= (.indexOf s ^String %) 0) cs-prefilter-needles))
      (let [^String lo (str/lower-case s)]
        (boolean (some #(>= (.indexOf lo ^String %) 0) ci-prefilter-needles)))))

(defn redact-patterns-clj
  "Pure-Clojure fallback scrubbing the 11 fixed `secret-patterns` with sound
   JVM String.indexOf prefilters (ADR 0105)."
  [^String text]
  (if (and (pos? (.length text)) (has-secret-anchor? text))
    (reduce (fn [acc pat] (str/replace acc pat "<REDACTED-SECRET>"))
            text
            secret-patterns)
    text))

(defn redact-secrets
  "Scrub both known secret regex patterns and runtime-registered literal
   secrets from string s. Uses native `libblood_redact.dylib` via FFI when
   available, falling back transparently to `redact-patterns-clj`."
  [s]
  (when (some? s)
    (let [^String text (if (string? s) s (str s))
          step1 (if (pos? (.length text))
                  (or (when (blood-redact/available?)
                        (try (blood-redact/redact-string text)
                             (catch Throwable _ nil)))
                      (redact-patterns-clj text))
                  text)
          literals (:sorted @registered-secrets)]
      (if (empty? literals)
        step1
        (reduce (fn [^String acc ^String lit]
                  (if (>= (.indexOf acc lit) 0)
                    (str/replace acc lit "<REDACTED-SECRET>")
                    acc))
                step1
                literals)))))

(defn redact-deep
  "Recursively scrub every string leaf inside nested EDN data structures."
  [x]
  (walk/postwalk (fn [node]
                   (if (string? node)
                     (redact-secrets node)
                     node))
                 x))
