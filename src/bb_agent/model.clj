(ns bb-agent.model
  "Per-session model persistence and zero-friction inline model endpoint
   auto-switching (ADR 0135)."
  (:require [babashka.fs :as fs]
            [bb-agent.atomic-io :as aio]
            [bb-agent.config :as config]
            [bb-agent.session :as session]
            [clojure.string :as str]))

(defn model-file [session-id]
  (fs/path (config/home) "state" "session-models"
           (str (session/safe-session-id session-id) ".edn")))

(defn load-session-model [session-id]
  (let [path (model-file session-id)]
    (when (fs/regular-file? path)
      (aio/read-edn-safe path nil))))

(defn save-session-model! [session-id provider model]
  (let [path (model-file session-id)
        selection {:session/id session-id
                   :provider (keyword (or provider :infered-local))
                   :model model}]
    (fs/create-dirs (fs/parent path))
    (aio/write-private-file! path (pr-str selection))
    selection))

(defn effective-config [cfg]
  (let [session-id (:session/id cfg)]
    (merge cfg (load-session-model session-id))))

;; ── Inline Model Endpoint Detection & Auto-Switch (ADR 0135) ─────────────────

(def known-provider-prefixes
  "Recognized model-provider / router prefixes for inline model switching."
  #{"cx" "infered" "zai" "openai" "anthropic" "google" "gemini"
    "deepseek" "deepseek-ai" "xai" "qwen" "moonshot" "kimi" "minimax"
    "meta" "meta-llama" "mistral" "mistralai" "cohere" "openrouter"
    "ollama" "groq" "together" "fireworks" "bedrock" "vertex" "azure"
    "perplexity" "nous" "nvidia" "amazon" "cerebras" "sambanova"
    "claude" "gpt" "oai" "or" "ag" "gh" "copilot" "local" "lmstudio" "vllm"})

(def ^:private file-ext-re
  #"(?i)\.(?:clj|cljc|cljs|bb|edn|md|markdown|txt|json|jsonl|js|mjs|cjs|ts|tsx|css|html|htm|xml|sh|bash|zsh|py|rb|rs|go|java|c|h|cpp|hpp|yml|yaml|toml|ini|cfg|conf|log|csv|tsv|pdf|png|jpg|jpeg|gif|svg|webp|zip|tar|gz|epub|sql|db|sqlite|lock|bak)$")

(defn- strip-non-user-context [text]
  (-> (str (or text ""))
      ;; Strip Telegram group wrapper + recent group history block
      (str/replace #"(?s)\[Telegram group [^\]]*\]\s*" "")
      (str/replace #"(?s)\[Recent group history .*?--- end history ---\]\s*" "")
      ;; Strip fenced code blocks and URLs
      (str/replace #"(?s)```.*?```" " ")
      (str/replace #"(?i)(?:https?|file)://\S+" " ")))

(defn- catalog-models [cfg]
  (set (keep #(when (string? %) (str/trim %))
             (concat (:models cfg)
                     (map :model (:provider/fallbacks cfg))
                     (map :model (:vision-chain cfg))))))

(defn- valid-model-token? [tok catalog]
  (and (string? tok)
       (not (str/starts-with? tok "/"))
       (not (str/starts-with? tok "."))
       (not (str/starts-with? tok "~"))
       (not (re-find file-ext-re tok))
       (let [parts (str/split tok #"/")
             n (count parts)
             prefix (str/lower-case (first parts))
             tail (last parts)]
         (and (<= 2 n 3)
              (>= (count tail) 2)
              (boolean (re-matches #"[A-Za-z0-9][A-Za-z0-9._:-]*" tail))
              (or (contains? catalog tok)
                  (contains? known-provider-prefixes prefix))))))

(defn extract-inline-model
  "Extract the last valid model endpoint (e.g. `cx/gpt-6.2-sol`) from the user's
   prompt while ignoring URLs, fenced code blocks, file paths, English slash pairs,
   and Telegram group history wrappers. Returns the model string or nil."
  ([prompt] (extract-inline-model prompt {}))
  ([prompt cfg]
   (let [cleaned (strip-non-user-context prompt)
         catalog (catalog-models cfg)
         candidates (for [[_ tok] (re-seq #"(?:^|[\s`\"'(\[,;:])([A-Za-z][A-Za-z0-9._-]*(?:/[A-Za-z0-9][A-Za-z0-9._:-]*){1,2})(?=$|[\s`\"')\].,;:!?])"
                                          cleaned)
                          :when (valid-model-token? tok catalog)]
                      tok)]
     (last candidates))))

(defn model-switch-only?
  "True when the user message contains ONLY a model endpoint (plus optional
   trivial switch phrasing like 'use' / 'switch to'), with no other task."
  [prompt model-id]
  (when (and (string? model-id) (not (str/blank? model-id)))
    (let [cleaned (-> (strip-non-user-context prompt)
                      (str/replace model-id " ")
                      (str/replace #"(?i)\b(?:please|switch|change|set|use|model|to|now)\b" " ")
                      (str/replace #"[\s`\"'.,;:!?()\[\]-]+" ""))]
      (str/blank? cleaned))))

(defn maybe-auto-switch!
  "Detect an inline model endpoint in `prompt`; when found (and auto-switch is
   not explicitly disabled), persist it for `(:session/id cfg)` and return
   `{:cfg updated-cfg :switched? true :from old :to new :switch-only? bool}`."
  [cfg prompt]
  (if (false? (:model/auto-switch? cfg))
    {:cfg cfg :switched? false}
    (if-let [target (extract-inline-model prompt cfg)]
      (let [sid (:session/id cfg)
            old-model (:model cfg)
            prov (or (:provider cfg) :infered-local)]
        (when (and (string? sid) (not (str/blank? sid)))
          (save-session-model! sid prov target))
        {:cfg (assoc cfg :model target)
         :switched? true
         :from old-model
         :to target
         :switch-only? (boolean (model-switch-only? prompt target))})
      {:cfg cfg :switched? false})))
