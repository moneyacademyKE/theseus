(ns bb-agent.tool.subprocess
  "Noninteractive child-process environment and bounded output capture."
  (:require [babashka.process :as p]
            [bb-agent.aci :as aci]
            [bb-agent.platform :as platform]
            [bb-agent.tool.common :as common]
            [clojure.string :as str]))

(def ^:private stripped-secret-env-keys
  #{"OPENAI_API_KEY" "ANTHROPIC_API_KEY" "GEMINI_API_KEY" "GOOGLE_API_KEY"
    "OPENROUTER_API_KEY" "DEEPSEEK_API_KEY" "TELEGRAM_BOT_TOKEN"
    "AWS_SECRET_ACCESS_KEY" "AWS_SESSION_TOKEN"
    "THESEUS_WEB_PASSWORD" "THESEUS_AUTH_TOKEN"})

(def ^:private stripped-injection-env-keys
  "Dynamic-linker, shell-startup, and git-exec variables stripped per ADR 0092."
  #{"LD_PRELOAD" "LD_LIBRARY_PATH"
    "DYLD_INSERT_LIBRARIES" "DYLD_LIBRARY_PATH" "DYLD_FRAMEWORK_PATH" "DYLD_FORCE_FLAT_NAMESPACE"
    "BASH_ENV" "ENV" "CDPATH" "IFS" "PROMPT_COMMAND" "ZDOTDIR"
    "GIT_SSH_COMMAND" "GIT_PROXY_COMMAND" "GIT_ASKPASS" "SSH_ASKPASS"})

(defn- stripped-env-key? [k]
  (let [s (str (or k ""))
        u (str/upper-case s)]
    (or (contains? stripped-secret-env-keys u)
        (contains? stripped-injection-env-keys u)
        (= "DATABASE_URL" u)
        (boolean (re-find #"(?i)(?:_SECRET|_API_KEY|_TOKEN|_PASSWORD|_PRIVATE_KEY)$" s)))))

(def ^:private non-interactive-shell-env
  {"CI" "true"
   "GIT_TERMINAL_PROMPT" "0"
   "GIT_PAGER" "cat"
   "PAGER" "cat"
   "DEBIAN_FRONTEND" "noninteractive"
   "PIP_DISABLE_PIP_VERSION_CHECK" "1"})

(defn sanitized-env
  "Scrub child-process secrets and startup injection variables; disable prompts."
  [env-map]
  (merge (into {} (remove (fn [[k _]] (stripped-env-key? k))) env-map)
         non-interactive-shell-env))

(def ^:private max-timeout-partial-chars 16384)

(defn- bounded-writer-str [^java.io.StringWriter sw]
  (:text (aci/bounded-with-offload!
          (.toString sw)
          max-timeout-partial-chars
          {:tag "shell_timeout"
           :label "[truncated partial output]"})))

(defn run-bounded!
  "Keep partial output and stop the child tree when its time budget expires."
  [cmd-vec {:keys [dir timeout-ms]}]
  (let [timeout (common/safe-timeout-ms timeout-ms)
        out-sw (java.io.StringWriter.)
        err-sw (java.io.StringWriter.)
        opts (cond-> {:in "" :out out-sw :err err-sw :continue true
                      :env (platform/ensure-bb-exe-on-path (sanitized-env (System/getenv)))}
               dir (assoc :dir (str dir)))
        proc (p/process cmd-vec opts)
        res (deref proc timeout ::timeout)]
    (if (= ::timeout res)
      (do
        (p/destroy-tree proc)
        (deref proc 200 nil)
        {:timed-out? true :exit/code 124 :stdout (bounded-writer-str out-sw)
         :stderr (bounded-writer-str err-sw) :timeout-ms timeout})
      {:timed-out? false :exit/code (:exit res) :stdout (.toString out-sw)
       :stderr (.toString err-sw) :timeout-ms timeout})))
